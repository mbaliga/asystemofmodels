package xyz.mdhv.asom.desktop.control

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class TrustGateTest {
    private class Recorder : ControlHandler {
        var calls = 0
        override fun handle(request: ControlRequest, caller: CallerIdentity): ControlResponse {
            calls++
            return ControlResponse(request.id, true)
        }
    }

    private val noTty = CallerIdentity("local-uid:test")
    private val tty = CallerIdentity("local-uid:test", object : VerifiedTty {
        override fun confirm(prompt: String) = true
        override fun readSecret(prompt: String): CharArray? = null
    })
    private fun args(mode: String) = JsonObject(mapOf("mode" to JsonPrimitive(mode)))

    @Test
    fun `every trust-raising verb is FORBIDDEN from a caller with no verified tty and never reaches the handler`() {
        val rec = Recorder()
        val gate = TrustGate(SocketKind.UNIX_TTY_HANDOFF, rec)
        val raising = ControlCommand.entries.filter { it.requiresTtyConfirmation }
        assertEquals(13, raising.size)
        for (cmd in raising) {
            val r = gate.handle(ControlRequest(1, cmd, args("on")), noTty)
            assertFalse(r.ok, cmd.wire)
            assertEquals(ControlCode.FORBIDDEN, r.code, cmd.wire)
        }
        assertEquals(0, rec.calls)
    }

    @Test
    fun `lenient or odd mode values do not slip past the gate without a tty`() {
        val rec = Recorder()
        val gate = TrustGate(SocketKind.UNIX_TTY_HANDOFF, rec)
        for (odd in listOf(JsonPrimitive("ON"), JsonPrimitive("enable"), JsonPrimitive(true))) {
            for (cmd in listOf(ControlCommand.LEND, ControlCommand.ADVISOR)) {
                val r = gate.handle(ControlRequest(1, cmd, JsonObject(mapOf("mode" to odd))), noTty)
                assertEquals(ControlCode.FORBIDDEN, r.code, "$cmd $odd")
            }
        }
        assertEquals(0, rec.calls)
    }

    @Test
    fun `a verified tty lets them through, and lend off and advisor off never need one`() {
        val rec = Recorder()
        val gate = TrustGate(SocketKind.UNIX_TTY_HANDOFF, rec)
        assertTrue(gate.handle(ControlRequest(1, ControlCommand.PAIR_SHOW), tty).ok)
        assertTrue(gate.handle(ControlRequest(2, ControlCommand.LEND, args("off")), noTty).ok)
        assertTrue(gate.handle(ControlRequest(3, ControlCommand.ADVISOR, args("off")), noTty).ok)
        assertEquals(ControlCode.FORBIDDEN, gate.handle(ControlRequest(4, ControlCommand.LEND, args("on")), noTty).code)
        assertTrue(gate.handle(ControlRequest(5, ControlCommand.STATUS), noTty).ok)
        assertEquals(4, rec.calls)
    }

    @Test
    fun `on Windows the socket refuses trust-raising verbs even with a tty, and passes the rest`() {
        val rec = Recorder()
        val gate = TrustGate(SocketKind.WINDOWS_ACL_ONLY, rec)
        val r = gate.handle(ControlRequest(1, ControlCommand.KEYS_ADD), tty)
        assertEquals(ControlCode.FORBIDDEN, r.code)
        assertTrue(r.message!!.contains("desktop app"))
        assertTrue(gate.handle(ControlRequest(2, ControlCommand.MESH_STATUS), noTty).ok)
        assertEquals(1, rec.calls)
    }

    @Test
    fun `the tty rule needs a character device that is the callers controlling terminal`() {
        val ok = TtyCheck.Facts(callerUidAllowed = true, fdIsCharDevice = true, fdTtyNr = 34817, callerTtyNr = 34817)
        assertNull(TtyCheck.refusal(ok))
        fun refused(f: TtyCheck.Facts) = TtyCheck.refusal(f) != null
        assertTrue(refused(TtyCheck.Facts(true, false, 34817, 34817)), "a pipe or file")
        assertTrue(refused(TtyCheck.Facts(true, true, 34817, 0)), "setsid caller: no controlling tty")
        assertTrue(refused(TtyCheck.Facts(true, true, 34817, null)), "unreadable")
        assertTrue(refused(TtyCheck.Facts(true, true, 34818, 34817)), "a different tty")
        assertTrue(refused(TtyCheck.Facts(false, true, 34817, 34817)), "wrong uid")
    }

    @Test
    fun `tty_nr parses past a hostile comm and rdev re-encodes like the kernel`() {
        assertEquals(34817L, TtyCheck.ttyNrFromProcStat("1234 (a) b) c) S 1 1234 1234 34817 1234 4194560"))
        assertNull(TtyCheck.ttyNrFromProcStat("garbage"))
        // /dev/pts/1 is major 136 minor 1: st_rdev 0x8801, tty_nr 136<<8|1 = 34817
        assertEquals(34817L, TtyCheck.rdevToTtyNr(0x8801L))
        assertEquals(34817L, TtyCheck.encodeTtyNr(136, 1))
    }
}
