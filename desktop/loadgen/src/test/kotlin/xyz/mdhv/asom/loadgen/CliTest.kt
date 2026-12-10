package xyz.mdhv.asom.loadgen

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostLookup

class CliTest {
    private val ledgerText = Files.readString(TWO_PROCESS.resolve("nodes/borrower/ledger.jsonl"))
    private val traceText = Files.readString(TWO_PROCESS.resolve("nodes/borrower/trace.jsonl"))

    private fun cli(s: Streams, node: NodeLink?, vars: Map<String, String> = emptyMap()) =
        Cli(s.env(vars = vars)) { if (node == null) HostLink.Opened(null, ExitCodes.NO_HOST, "no host") else HostLink.Opened(node, 0, null) }

    @Test fun dryRunPrintsTheScheduleAndTouchesNoNode() {
        val s = Streams()
        assertEquals(0, cli(s, null).run(listOf("run", "--profile", "builtin:sustained", "--seed", "11", "--dry-run", "--out", "unused")))
        val again = Streams()
        cli(again, null).run(listOf("run", "--profile", "builtin:sustained", "--seed", "11", "--dry-run", "--out", "unused"))
        assertEquals(s.outText, again.outText)
        assertTrue(Regex("schedule sha256 [0-9a-f]{64}").containsMatchIn(s.outText), s.outText)
    }

    @Test fun runWritesResultsAndTheFiveExportsWithOwnerOnlyModesAndNeverOverwrites() {
        val node = FakeNode({ FakeNode.ok() }, ledger = ledgerText, trace = traceText)
        val dir = Files.createTempDirectory("lg").resolve("nodes/A")
        val s = Streams()
        val rc = cli(s, node).run(listOf("run", "--profile", "builtin:burst", "--duration", "6", "--seed", "2", "--node-name", "A", "--out", dir.toString()))
        assertEquals(0, rc, s.errText)
        for (f in listOf("loadgen.jsonl", "run.json", "status.json", "identity.json", "ledger.jsonl", "trace.jsonl", "route-log.jsonl")) {
            assertTrue(Files.isRegularFile(dir.resolve(f)), "missing $f")
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(f))), f)
        }
        assertEquals(ledgerText, Files.readString(dir.resolve("ledger.jsonl")))
        assertTrue(Files.readAllLines(dir.resolve("loadgen.jsonl")).size > 5)
        assertTrue(Files.readString(dir.resolve("identity.json")).contains("faketag00000000x"))
        assertTrue(node.seen.toSet().containsAll(setOf(xyz.mdhv.asom.desktop.control.ControlCommand.INFER, xyz.mdhv.asom.desktop.control.ControlCommand.LEDGER_EXPORT, xyz.mdhv.asom.desktop.control.ControlCommand.TRACE_EXPORT, xyz.mdhv.asom.desktop.control.ControlCommand.ROUTE_LOG, xyz.mdhv.asom.desktop.control.ControlCommand.MESH_STATUS)))
        assertTrue(node.seen.all { it in NodeLink.ALLOWED })
        // a second run into the same directory is refused, never merged or overwritten
        val s2 = Streams()
        assertEquals(ExitCodes.REFUSED, cli(s2, node).run(listOf("run", "--profile", "builtin:burst", "--duration", "2", "--out", dir.toString())), s2.errText)
        Report0.line("loadgen run: results and five exports written 0600 into one directory; a second run into it is refused; the node was sent only ${node.seen.toSet().map { it.wire }.sorted()}")
    }

    @Test fun anAbsentHostOrTransportIsAnExitCodeNotAStackTrace() {
        val s = Streams()
        assertEquals(ExitCodes.NO_HOST, cli(s, null).run(listOf("run", "--profile", "builtin:burst", "--out", Files.createTempDirectory("x").resolve("o").toString())))
        assertTrue(s.errText.contains("no host"))
    }

    @Test fun reportAndReplayReadTheFilesAsExported() {
        val run = TWO_PROCESS
        val s = Streams()
        val out = Files.createTempDirectory("rep").resolve("report.json")
        val rc = cli(s, null).run(listOf("report", "--run", run.toString(), "--out", out.toString()))
        assertEquals(ExitCodes.ERROR, rc, "the capture's L-L16 is vacuous (one closed session), so the report must not pass")
        assertTrue(Files.readString(out).contains("asom.loadgen-report/1"))
        assertTrue(s.outText.contains("law L-L14: cases=12 violations=0"), s.outText)
        val s2 = Streams()
        assertEquals(0, cli(s2, null).run(listOf("replay", "--trace", TWO_PROCESS.resolve("nodes/borrower/trace.jsonl").toString())))
        assertTrue(s2.outText.contains("integrityFailures=0"))
    }

    @Test fun chaosRunsOnlyInCiAndOnlyThePlannedArgv() {
        val plan = Files.createTempFile("plan", ".json")
        Files.writeString(plan, """{"schema":"asom.loadgen-chaos/1","steps":[{"atMs":50,"label":"second","argv":["true"]},{"atMs":10,"label":"first","argv":["true"]}]}""")
        val s = Streams()
        assertEquals(ExitCodes.REFUSED, cli(s, null).run(listOf("chaos", "--plan", plan.toString())))
        assertTrue(s.errText.contains("ASOM_LOADGEN_CHAOS"))
        val s2 = Streams()
        val log = Files.createTempDirectory("c").resolve("chaos.jsonl")
        assertEquals(0, cli(s2, null, mapOf("ASOM_LOADGEN_CHAOS" to "1")).run(listOf("chaos", "--plan", plan.toString(), "--out", log.toString())))
        val lines = Files.readAllLines(log)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("first") && lines[1].contains("second") && lines.all { it.contains("\"exit\":0") })
    }

    @Test fun usageErrorsExitTwo() {
        val s = Streams()
        assertEquals(ExitCodes.USAGE, cli(s, null).run(emptyList()))
        assertEquals(ExitCodes.USAGE, cli(s, null).run(listOf("frobnicate")))
        assertEquals(ExitCodes.USAGE, cli(s, null).run(listOf("run", "--out", "x")))
        assertEquals(ExitCodes.OK, cli(s, null).run(listOf("--help")))
    }
}
