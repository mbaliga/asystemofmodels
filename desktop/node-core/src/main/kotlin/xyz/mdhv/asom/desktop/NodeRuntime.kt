package xyz.mdhv.asom.desktop

import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.governor.BlindGpuCounterIsBounded
import xyz.mdhv.asom.desktop.governor.DesktopRules
import xyz.mdhv.asom.desktop.governor.FsmConfig
import xyz.mdhv.asom.desktop.governor.FsmEffect
import xyz.mdhv.asom.desktop.governor.FsmEvent
import xyz.mdhv.asom.desktop.governor.FsmStep
import xyz.mdhv.asom.desktop.governor.Governor
import xyz.mdhv.asom.desktop.governor.HostRules
import xyz.mdhv.asom.desktop.governor.HostRulesProvider
import xyz.mdhv.asom.desktop.governor.HostSignals
import xyz.mdhv.asom.desktop.governor.HostSignalsProvider
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.desktop.governor.ProviderFsm
import xyz.mdhv.asom.desktop.governor.Readings

/**
 * Wires the host's ports to the governor and the provider FSM. The FSM's effects are handed to [onEffect]; nothing in
 * this wave acts on them (no listener, no lock, no engine), so a running node is OFF and inert until the owner enables
 * lending, and even then only records what it would do.
 */
class NodeRuntime(
    val platform: DesktopPlatform,
    val mode: HostMode,
    val config: NodeConfig = NodeConfig(),
    private val clock: MonotonicClock = SystemMonotonicClock,
    val engine: EngineWiring = EngineWiring(),
    private val onEffect: (FsmEffect) -> Unit = {},
) {
    val rules: HostRules = (platform as? HostRulesProvider)?.hostRules(config, mode) ?: DesktopRules(config)
    val fsm: ProviderFsm = ProviderFsm(FsmConfig(graceMs = rules.graceMs, presenceFirst = mode == HostMode.FOREGROUND, holdDownMs = config.presenceHoldDownMs))
    private val governor = Governor(config, rules, blindGraceMs = if (platform is BlindGpuCounterIsBounded) config.blindInputGraceMs else Long.MAX_VALUE)

    @Volatile private var lastEval: xyz.mdhv.asom.desktop.governor.Evaluation? = null

    private fun apply(event: FsmEvent): FsmStep {
        val step = fsm.apply(event, clock.nowMs())
        step.effects.forEach(onEffect)
        return step
    }

    /** The owner's explicit "start lending". Only ever called from an owner action. */
    fun enableLending(): FsmStep {
        if (fsm.state == LenderState.OFF) governor.resettle()
        return apply(FsmEvent.USER_ENABLE)
    }

    fun disableLending(): FsmStep = apply(FsmEvent.USER_DISABLE)

    /**
     * A drain ends when the host says nothing is in flight (INFLIGHT_DONE) or the grace deadline passed (GRACE_EXPIRED, which aborts what is left). The FSM is pure and
     * emits no timer, so the host calls this on its own tick with the number of lender attempts still running. Null when not draining or still inside the grace.
     */
    fun drainTick(inflight: Int): FsmStep? {
        if (fsm.state != LenderState.DRAINING) return null
        if (inflight <= 0) return apply(FsmEvent.INFLIGHT_DONE)
        val deadline = fsm.snapshot().drainDeadlineMs
        return if (deadline != null && clock.nowMs() >= deadline) apply(FsmEvent.GRACE_EXPIRED) else null
    }

    /** One governor evaluation: read the ports, derive events, apply them in order. Reading a port never throws out of here. */
    fun tick(): List<FsmStep> {
        val now = clock.nowMs()
        val power = platform.power().read()
        val thermal = platform.thermal().read()
        val cpu = runCatching { platform.presence().sample().cpuOtherPermille }.getOrNull()
        val gpuPort = platform.gpuContention()
        val gpu = runCatching { gpuPort?.sample()?.otherBusyPermille }.getOrNull()
        val signals = (platform as? HostSignalsProvider)?.hostSignals() ?: HostSignals()
        val eval = governor.evaluate(now, Readings(power, thermal, signals, cpu, gpu, gpuCounterPresent = gpuPort != null))
        lastEval = eval
        return eval.events.map { apply(it) }
    }

    /**
     * Why an ARMED lender is not serving, for the LOCAL owner (`asom mesh status`, `status --json`): the governor's blocking inputs of the last tick plus the
     * LP-2 hold-down still running. Empty when the lender is not ARMED. LOCAL ONLY: it can derive from presence-classified inputs, so it never enters
     * `asom.state` or any mesh frame (LP-0, LP-1); nothing outside the control-socket status result reads it.
     */
    fun waitingFor(): List<String> {
        if (fsm.state != LenderState.ARMED) return emptyList()
        val snap = fsm.snapshot()
        val now = clock.nowMs()
        val out = ArrayList<String>()
        val eval = lastEval
        if (eval == null) out += "no governor sample yet" else out += eval.waitingFor
        if (snap.asleep) out += "asleep"
        if (snap.needsExplicitStart) out += "explicit-start"
        snap.lastPresenceMs?.let { last ->
            val left = last + fsm.config.holdDownMs - now
            if (left > 0) out += "hold-down ${(left + 999) / 1000} s"
        }
        return out
    }

    /** Informational governor notes of the last tick (a rule taken off because its counter is unreadable). Local only, like [waitingFor]. */
    fun governorNotes(): List<String> = lastEval?.notes ?: emptyList()

    /** Resources the node opened (control socket, mesh service, ledger); closed in reverse order at shutdown, after lending is drained. */
    val closers = java.util.concurrent.CopyOnWriteArrayList<AutoCloseable>()

    /** Drain and stop: a user disable, then the grace of a user drain is zero, so it ends at OFF at once. Then everything the node opened is closed. */
    fun shutdown(): List<FsmStep> {
        val steps = ArrayList<FsmStep>(2)
        steps += apply(FsmEvent.USER_DISABLE)
        if (fsm.state == LenderState.DRAINING) steps += apply(FsmEvent.GRACE_EXPIRED)
        for (c in closers.reversed()) runCatching { c.close() }
        closers.clear()
        return steps
    }
}
