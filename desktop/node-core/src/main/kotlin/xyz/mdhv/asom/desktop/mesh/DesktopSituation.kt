package xyz.mdhv.asom.desktop.mesh

import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.engine.DesktopMemoryProbe
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.node.SituationProbe
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.policy.StateSchema
import xyz.mdhv.asom.mesh.session.LenderPolicyPort
import xyz.mdhv.asom.mesh.session.ServingView

/** The mesh view of the desktop lender's own provider FSM: OFF, ARMED, SERVING, DRAINING (the same four states, by name). */
fun LenderState.toMesh(): Fsm = when (this) {
    LenderState.OFF -> Fsm.OFF
    LenderState.ARMED -> Fsm.ARMED
    LenderState.SERVING -> Fsm.SERVING
    LenderState.DRAINING -> Fsm.DRAINING
}

/**
 * Samples this machine for the lender's banded `asom.state/1`: the provider FSM, power, thermal band, queue and the models held. It reads local ports only and
 * sends nothing. [held] is the list of catalogue file hashes of the installed models (what a requester maps to a model id through its own catalogue).
 */
class DesktopSituationProbe(
    private val rt: NodeRuntime,
    private val platform: DesktopPlatform,
    private val engine: LocalEngine,
    private val shaOf: (String) -> String,
    private val heldOverride: (() -> List<String>)? = null,
) : SituationProbe {
    override fun view(): LenderLocalView {
        val power = runCatching { platform.power().read() }.getOrNull()
        val thermal = runCatching { platform.thermal().read() }.getOrNull()
        val models = runCatching { engine.installedModels() }.getOrDefault(emptyList())
        val info = engine.describe()
        val backend = info.backend.lowercase().takeIf { it in StateSchema.BACKENDS } ?: "cpu"
        val commit = info.engineCommit.takeIf { c -> c.length in 7..40 && c.all { it in '0'..'9' || it in 'a'..'f' } }?.take(7) ?: "0000000"
        val occ = engine.occupancy()
        return LenderLocalView(
            fsm = rt.fsm.state.toMesh(),
            powerSource = power?.source?.wire ?: "unknown",
            charging = power?.charging ?: false,
            batteryBand = power?.batteryBand?.let { b -> BatteryBand.entries.firstOrNull { it.wire == b.wire } },
            batteryPercentExact = power?.batteryPercent,
            thermalBand = thermal?.band ?: 0,
            governor = when (thermal?.band ?: 0) { 0 -> Governor.RUN; 1 -> Governor.QUEUE; else -> Governor.HOLD },
            backend = backend,
            commit = commit,
            confVersion = "0.2.0",
            held = heldOverride?.invoke() ?: models.map { shaOf(it.id) },
            localQueued = occ.queued,
            peerQueued = 0,
            loadedModels = models.filter { it.loaded }.map { it.id },
            freeMemoryBytes = runCatching { DesktopMemoryProbe.availableBytes() }.getOrDefault(0L),
            manifestSeq = null,
            manifestDigest = null,
            presence = xyz.mdhv.asom.mesh.policy.PresenceSignals(false, 3_600_000, true, null, false, null, null, 0),
        )
    }
}

/** The lender policy is the provider FSM: peers are served only in SERVING (the governor decides the rest; presence drains it). */
class FsmLenderPolicy(private val rt: NodeRuntime, private val engine: LocalEngine) : LenderPolicyPort {
    override fun view(): ServingView {
        val est = engine.occupancy().estQueueMs ?: 0L
        return ServingView(servingConditionsOk = rt.fsm.state == LenderState.SERVING, presenceActive = false, estStartMs = est)
    }
}
