package xyz.mdhv.asom.mesh.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.StateBuilder

class LendAndSituationTest {
    private val ok = LendInputs(charging = true, confirmedNetwork = true, networkNeedsReconfirm = false, pairingWindowOpen = false, meshEnabled = true)

    private fun code(d: LendDecision) = (d as LendDecision.Closed).code

    @Test fun `every default is off and the listener is closed`() {
        assertEquals(LendSettings(), LendSettings(false, false, false, false))
        assertEquals("NOT_LENDING", code(LendGate.decide(LendSettings(), ok)))
    }

    @Test fun `the mesh switch, a confirmed network and an unchanged Network gate everything`() {
        val s = LendSettings(lending = true)
        assertEquals("MESH_OFF", code(LendGate.decide(s, ok.copy(meshEnabled = false))))
        assertEquals("NO_CONFIRMED_NETWORK", code(LendGate.decide(s, ok.copy(confirmedNetwork = false))))
        assertEquals("RECONFIRM_NETWORK", code(LendGate.decide(s, ok.copy(networkNeedsReconfirm = true))))
        assertEquals("RECONFIRM_NETWORK", code(LendGate.decide(s, ok.copy(networkNeedsReconfirm = true, pairingWindowOpen = true))), "a pairing window does not bypass the reconfirm")
        assertIs<LendDecision.Open>(LendGate.decide(s, ok))
    }

    @Test fun `a pairing window opens the listener without lending`() {
        val d = LendGate.decide(LendSettings(), ok.copy(pairingWindowOpen = true))
        assertEquals("pairing-window", (d as LendDecision.Open).why)
    }

    @Test fun `lend while charging needs serve while locked, its accepted warning, and a charger`() {
        val w = LendSettings(whileCharging = true)
        assertEquals("T9_NOT_ACCEPTED", code(LendGate.decide(w, ok)))
        assertEquals("T9_NOT_ACCEPTED", code(LendGate.decide(w.copy(serveWhileLocked = true), ok)))
        assertEquals("T9_NOT_ACCEPTED", code(LendGate.decide(w.copy(acknowledgedT9 = true), ok)))
        val full = w.copy(serveWhileLocked = true, acknowledgedT9 = true)
        assertEquals("NOT_CHARGING", code(LendGate.decide(full, ok.copy(charging = false))))
        assertEquals("lending-while-charging", (LendGate.decide(full, ok) as LendDecision.Open).why)
        assertTrue(LendGate.T9_TEXT.contains("locked"))
    }

    private fun r(pct: Int? = 90, charging: Boolean = true, thermal: Int = 0, save: Boolean = false) =
        AndroidReadings(pct, charging, thermal, save, screenInteractive = false, keyguardLocked = true, availMemBytes = 2_000_000_000)

    @Test fun `battery bands and thermal bands are the wire bands`() {
        assertEquals(BatteryBand.GE80, AndroidSituationProbe.band(80))
        assertEquals(BatteryBand.B50_79, AndroidSituationProbe.band(79))
        assertEquals(BatteryBand.B20_49, AndroidSituationProbe.band(20))
        assertEquals(BatteryBand.LT20, AndroidSituationProbe.band(19))
        assertNull(AndroidSituationProbe.band(null))
        assertEquals(listOf(0, 0, 0, 1, 2, 2, 2, 2), listOf(-1, 0, 1, 2, 3, 4, 5, 6).map { AndroidSituationProbe.thermalBand(it) })
        assertEquals(Governor.HOLD, AndroidSituationProbe.governor(r(thermal = 4)))
        assertEquals(Governor.QUEUE, AndroidSituationProbe.governor(r(thermal = 3)))
        assertEquals(Governor.QUEUE, AndroidSituationProbe.governor(r(save = true)))
        assertEquals(Governor.RUN, AndroidSituationProbe.governor(r()))
    }

    @Test fun `the view is OFF unless lending, and its wire document is valid`() {
        val off = AndroidSituationProbe.map(r(), lending = false, EngineFacts())
        assertEquals(Fsm.OFF, off.fsm)
        val on = AndroidSituationProbe.map(r(pct = 55, charging = false), lending = true, EngineFacts(commit = "abcdef1", backend = "cpu"))
        assertEquals(Fsm.SERVING, on.fsm)
        assertEquals("battery", on.powerSource)
        assertEquals(BatteryBand.B50_79, on.batteryBand)
        // the producer-strict document builds (a bad band, commit or source would throw)
        val doc = StateBuilder.jcs(StateBuilder.build(on, 1, 0))
        assertTrue(doc.contains("\"fsm\":\"SERVING\""))
        assertTrue(!doc.contains("55"), "the exact battery percentage never reaches the wire (LP-1)")
    }
}
