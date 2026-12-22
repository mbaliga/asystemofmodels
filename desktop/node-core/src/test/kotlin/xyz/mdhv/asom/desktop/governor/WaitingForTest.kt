package xyz.mdhv.asom.desktop.governor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.FakeClock
import xyz.mdhv.asom.desktop.FakePlatform
import xyz.mdhv.asom.desktop.FakePower
import xyz.mdhv.asom.desktop.GpuContentionPort
import xyz.mdhv.asom.desktop.GpuSample
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.ThermalReading
import xyz.mdhv.asom.desktop.mesh.DesktopSituationProbe
import xyz.mdhv.asom.desktop.mesh.MeshKit
import xyz.mdhv.asom.mesh.policy.StateBuilder

/**
 * The hosted-Windows case (2026-12): a GPU counter that EXISTS but returns no sample held a strict lender ARMED forever with nothing said.
 * Now the blind counter is bounded (the rule is off after blindInputGraceMs, as for a host with no counter) and the node says what it waits for.
 */
class WaitingForTest {
    private class Gpu(var sample: GpuSample?) : GpuContentionPort { override fun sample() = sample }

    private class Host(val d: FakePlatform, val gpu: GpuContentionPort?) : DesktopPlatform by d, SettlesBeforeServing, BlindGpuCounterIsBounded {
        override fun gpuContention(): GpuContentionPort? = gpu
    }

    private fun rig(cfg: NodeConfig, gpu: GpuContentionPort?, platform: FakePlatform = FakePlatform(cpuOther = 0)): Triple<NodeRuntime, FakeClock, FakePlatform> {
        val clock = FakeClock()
        val rt = NodeRuntime(Host(platform, gpu), HostMode.USER, cfg, clock)
        rt.enableLending()
        return Triple(rt, clock, platform)
    }

    private fun run(rt: NodeRuntime, clock: FakeClock, seconds: Int) = repeat(seconds / 2) { rt.tick(); clock.now += 2_000 }

    private val quick = NodeConfig(eligibleHoldMs = 10_000, blindInputGraceMs = 30_000)

    @Test
    fun `a present GPU counter that never yields a sample no longer holds the lender ARMED forever`() {
        val (rt, clock, _) = rig(quick, Gpu(null))
        run(rt, clock, 20)
        assertEquals(LenderState.ARMED, rt.fsm.state, "inside the blind grace the lender waits")
        val w = rt.waitingFor()
        assertTrue(w.any { it.startsWith("gpu-counter-unreadable (rule off in ") }, "says why: $w")
        run(rt, clock, 30)
        assertEquals(LenderState.SERVING, rt.fsm.state, "after the grace the unreadable GPU rule is off and the lender serves")
        assertTrue(rt.governorNotes().any { it.startsWith("gpu rule off: counter unreadable") }, rt.governorNotes().toString())
    }

    @Test
    fun `the pre-fix behaviour (no bound on a blind counter) stays ARMED and the node says so`() {
        val (rt, clock, _) = rig(quick.copy(blindInputGraceMs = 3_600_000), Gpu(null))
        run(rt, clock, 600)
        assertEquals(LenderState.ARMED, rt.fsm.state)
        assertTrue(rt.waitingFor().any { it.startsWith("gpu-counter-unreadable") }, rt.waitingFor().toString())
    }

    @Test
    fun `a counter that comes back after the rule went off must settle again before it counts`() {
        val gpu = Gpu(null)
        val (rt, clock, _) = rig(quick, gpu)
        run(rt, clock, 50)
        assertEquals(LenderState.SERVING, rt.fsm.state)
        gpu.sample = GpuSample(900, 0, 900)
        run(rt, clock, 30)
        // the gate saw 900 permille for 30 s against a 400 permille drain with a 10 s hold: contention drains the lender
        assertTrue(rt.fsm.state != LenderState.SERVING, "a live, busy GPU counter drains again: ${rt.fsm.state}")
    }

    private class Unbounded(val d: FakePlatform, val gpu: GpuContentionPort?) : DesktopPlatform by d, SettlesBeforeServing {
        override fun gpuContention(): GpuContentionPort? = gpu
    }

    @Test
    fun `a host that does not declare the bound (macOS, lost helper) never serves on a blind GPU counter`() {
        val clock = FakeClock()
        val rt = NodeRuntime(Unbounded(FakePlatform(cpuOther = 0), Gpu(null)), HostMode.USER, quick, clock)
        rt.enableLending()
        run(rt, clock, 600)
        assertEquals(LenderState.ARMED, rt.fsm.state)
        assertEquals(listOf("gpu-counter-unreadable"), rt.waitingFor())
    }

    @Test
    fun `a blind CPU counter keeps blocking, by name`() {
        val (rt, clock, _) = rig(quick, null, FakePlatform(cpuOther = null))
        run(rt, clock, 120)
        assertEquals(LenderState.ARMED, rt.fsm.state)
        assertEquals(listOf("cpu-counter-unreadable"), rt.waitingFor())
    }

    @Test
    fun `settling progress, a busy machine, contention and the hold-down are named`() {
        val platform = FakePlatform(cpuOther = 0)
        val (rt, clock, _) = rig(NodeConfig(), null, platform)
        run(rt, clock, 14)
        assertTrue(rt.waitingFor().any { Regex("settling cpu \\d+ s of 60 s").matches(it) }, rt.waitingFor().toString())
        platform.cpuOther = 300
        run(rt, clock, 4)
        assertTrue(rt.waitingFor().any { it.startsWith("cpu-not-quiet (300 permille, needs below 200)") }, rt.waitingFor().toString())
        platform.cpuOther = 900
        run(rt, clock, 14)
        val w = rt.waitingFor()
        assertTrue("cpu-contention" in w, w.toString())
        assertTrue(w.any { Regex("hold-down \\d+ s").matches(it) }, w.toString())
        // the hold-down counts down
        val before = w.first { it.startsWith("hold-down") }.removePrefix("hold-down ").removeSuffix(" s").toInt()
        clock.now += 100_000   // no tick: the countdown follows the clock
        val after = rt.waitingFor().first { it.startsWith("hold-down") }.removePrefix("hold-down ").removeSuffix(" s").toInt()
        assertTrue(after < before, "$after < $before")
    }

    @Test
    fun `power and thermal conditions are named`() {
        val platform = FakePlatform(cpuOther = 0, power = FakePower(FakePower.battery(40)))
        val (rt, clock, _) = rig(quick, null, platform)
        run(rt, clock, 6)
        assertTrue("on-battery" in rt.waitingFor(), rt.waitingFor().toString())
        platform.power.reading = FakePower.ac()
        platform.thermal = ThermalReading(2, 95_000, 80_000, listOf("s"))
        run(rt, clock, 4)
        assertTrue("thermal-hold" in rt.waitingFor(), rt.waitingFor().toString())
    }

    @Test
    fun `nothing is waited for when the lender is not ARMED`() {
        val clock = FakeClock()
        val rt = NodeRuntime(Host(FakePlatform(cpuOther = 0), null), HostMode.USER, quick, clock)
        rt.tick()
        assertEquals(emptyList(), rt.waitingFor(), "OFF")
    }

    @Test
    fun `the waiting-for text is local only - status carries it, asom state and the wire projection never do`() {
        val m = MeshKit.machine("waiting", null)
        try {
            m.rt.enableLending()
            m.platform.cpuOther = null   // a blind CPU: the reason text is "cpu-counter-unreadable"
            repeat(3) { m.rt.tick() }
            val reasons = m.rt.waitingFor()
            assertTrue(reasons.isNotEmpty(), "armed and waiting: $reasons")
            val status = m.svc.status().toString()
            assertTrue("waitingFor" in status && "cpu-counter-unreadable" in status, "the owner's local status says why: $status")
            val view = DesktopSituationProbe(m.rt, m.platform, xyz.mdhv.asom.inference.NoopEngine, { it }).view()
            val state = StateBuilder.jcs(StateBuilder.build(view, 1L, 0L))
            val wire = xyz.mdhv.asom.desktop.governor.wireOf(m.rt.fsm.state).toString()
            for (text in listOf(state, wire, view.toString())) {
                assertFalse("cpu-counter-unreadable" in text || "waitingFor" in text || "hold-down" in text || "settling" in text || "unreadable" in text, text)
            }
        } finally { m.close() }
    }
}
