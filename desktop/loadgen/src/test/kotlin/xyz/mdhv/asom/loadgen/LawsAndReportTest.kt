package xyz.mdhv.asom.loadgen

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue

class LawsAndReportTest {
    private fun captured(): List<NodeData> = listOf("borrower", "lender").map { NodeData.load(TWO_PROCESS.resolve("nodes").resolve(it)) }

    private fun mutate(nodes: List<NodeData>, name: String, f: (MutableList<JsonObject>) -> Unit): List<NodeData> = nodes.map { n ->
        if (n.name != name) n else {
            val objs = n.rows.map { it.o }.toMutableList()
            f(objs)
            NodeData(n.name, n.tag, objs.mapIndexed { i, o -> Row(i, o) }, n.traceLines)
        }
    }

    private fun with(o: JsonObject, vararg kv: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(o + kv)

    private fun violations(nodes: List<NodeData>) = mapOf("L-L14" to Laws.l14(nodes), "L-L16" to Laws.l16(nodes), "L-L17" to Laws.l17(nodes), "L-L18" to Laws.l18(nodes)).mapValues { it.value.detail["violationCount"] ?: 0L }

    @Test fun theCapturedTwoProcessRunPassesEveryLawItCanJudge() {
        val n = captured()
        val l16 = Laws.l16(n)
        // the capture closed one session on both nodes; STATE_REQ and STATE happened on a session the killed lender never closed, so non-vacuity (and only that) fires
        assertTrue(l16.violations.all { it.startsWith("non-vacuity") }, l16.violations.toString())
        for (l in listOf(Laws.l14(n), Laws.l17(n), Laws.l18(n))) assertTrue(l.ok && l.cases > 0, "${l.law}: ${l.violations}")
        val j = Laws.join(n)
        assertEquals(4, j.attemptsJoined)
        assertEquals(0, j.requesterOrphans + j.lenderOrphans)
        Report0.line("loadgen laws on the captured two-process run: L-L14 ${Laws.l14(n).cases} cases, L-L16 ${l16.cases}, L-L17 ${Laws.l17(n).cases}, L-L18 ${Laws.l18(n).cases}; 0 real violations; attempts joined ${j.attemptsJoined}")
    }

    private fun cloudNode(vararg rows: Map<String, Any>): List<NodeData> {
        fun js(m: Map<String, Any>) = JsonObject(m.mapValues { (_, v) -> if (v is Number) JsonPrimitive(v) else if (v is Boolean) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        return listOf(NodeData("A", "ta", rows.mapIndexed { i, m -> Row(i, js(m)) }))
    }

    @Test fun aRequestServedByTheNodesOwnCloudMemberNeedsNoSeparateOutcomeRowButAPeerServedOneStillDoes() {
        val intent = mapOf("requestId" to "q1", "attemptId" to "c1", "attemptIndex" to 0, "egress" to "CLOUD", "phase" to "INTENT", "status" to 0, "servedProvider" to "openrouter", "servedModel" to "m")
        val terminal = intent + mapOf("phase" to "OUTCOME", "terminal" to true, "servedClass" to "CLOUD", "status" to 200)
        // the router writes only the terminal row for a cloud attempt that served (a failed one appends its own outcome row): intent + terminal is the whole record
        val ok = Laws.l18(cloudNode(intent, terminal))
        assertTrue(ok.ok && ok.cases >= 1, ok.violations.toString())
        assertFalse(Laws.l18(cloudNode(terminal)).ok, "no cloud intent row")
        assertFalse(Laws.l18(cloudNode(intent, terminal + mapOf("servedModel" to "other"))).ok, "terminal names another model")
        assertFalse(Laws.l18(cloudNode(intent, terminal + mapOf("status" to 502))).ok, "terminal is not 2xx")
        // the allowance does not reach peers: a PEER-served terminal row with no serving outcome row still fails
        val peerTerminal = mapOf("requestId" to "q2", "attemptId" to "p1", "attemptIndex" to 0, "egress" to "PEER", "phase" to "OUTCOME", "terminal" to true, "servedClass" to "PEER", "status" to 200, "servedProvider" to "peer:tb", "peerNode" to "tb")
        assertFalse(Laws.l18(cloudNode(peerTerminal)).ok, "peer-served without a serving outcome row")
    }

    @Test fun negativeControlsEachBreakExactlyTheirLaw() {
        val base = captured()
        val was = violations(base)
        fun idx(rows: List<JsonObject>, kind: String, phase: String?, extra: (JsonObject) -> Boolean = { true }) = rows.indexOfFirst { it.str("meshKind") == kind && (phase == null || it.str("phase") == phase) && extra(it) }

        // missing intent
        var m = mutate(base, "borrower") { it.removeAt(idx(it, "INFER_SENT", "INTENT")) }
        assertTrue(violations(m)["L-L17"]!! > was["L-L17"]!!, "missing intent")
        // content before intent
        m = mutate(base, "borrower") { rows ->
            val i = idx(rows, "INFER_SENT", "INTENT"); val a = rows[i].str("attemptId")
            val j = rows.indices.first { it > i && rows[it].str("attemptId") == a && rows[it].str("phase") == "OUTCOME" }
            val t = rows[i]; rows[i] = rows[j]; rows[j] = t
        }
        assertTrue(violations(m)["L-L17"]!! > was["L-L17"]!!, "content before intent")
        // terminal mismatch
        m = mutate(base, "borrower") { rows -> val i = rows.indexOfFirst { it.bool("terminal") == true && it.str("servedClass") == "PEER" }; rows[i] = with(rows[i], "servedProvider" to JsonPrimitive("peer:someoneelse")) }
        assertTrue(violations(m)["L-L18"]!! > was["L-L18"]!!, "terminal mismatch")
        // DIAL outcome without its intent
        m = mutate(base, "borrower") { it.removeAt(idx(it, "DIAL", "INTENT")) }
        assertTrue(violations(m)["L-L14"]!! > was["L-L14"]!!, "dial without intent")
        // a frame row lost on the lender in a session both closed
        val sb = base.first { it.name == "borrower" }.rows.filter { Laws.isClose(it) }.mapNotNull { it.sessionId }.toSet()
        m = mutate(base, "lender") { rows ->
            val sid = rows.first { r -> r.str("meshKind") == "SESSION" && r.str("meshCode") == "close" && r.str("sessionId") in sb }.str("sessionId")
            val i = rows.indexOfFirst { it.str("sessionId") == sid && it.str("meshKind") == "CONTROL" && (it.long("bytesIn") ?: 0) > 0 }
            rows.removeAt(i)
        }
        assertTrue(violations(m)["L-L16"]!! > was["L-L16"]!!, "lost frame row")
        // orphan: the lender's rows of one attempt vanish
        m = mutate(base, "lender") { rows -> val a = rows[idx(rows, "INFER_SERVED", "INTENT")].str("attemptId"); rows.removeAll { it.str("attemptId") == a && it.str("meshKind") == "INFER_SERVED" } }
        assertEquals(1, Laws.join(m).requesterOrphans)
        Report0.line("loadgen negative controls: missing intent, content before intent, terminal mismatch, dial without intent, lost frame row -> each caught by its law; orphan -> counted")
    }

    private fun synthetic(outcomeStatus: Long, outcomeIn: Long, lenderCloseIn: Long = 29): List<NodeData> {
        fun row(i: Int, vararg kv: Pair<String, kotlinx.serialization.json.JsonElement>) = Row(i, JsonObject(mapOf<String, kotlinx.serialization.json.JsonElement>("ts" to JsonPrimitive(1), "status" to JsonPrimitive(200), "bytesIn" to JsonPrimitive(0), "bytesOut" to JsonPrimitive(0), "sessionId" to JsonPrimitive("s1")) + kv))
        val req = NodeData("R", "tr", listOf(
            row(0, "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("INTENT"), "attemptId" to JsonPrimitive("a1"), "peerNode" to JsonPrimitive("tl")),
            row(1, "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("OUTCOME"), "attemptId" to JsonPrimitive("a1"), "peerNode" to JsonPrimitive("tl"), "status" to JsonPrimitive(outcomeStatus), "bytesIn" to JsonPrimitive(outcomeIn)),
            row(2, "meshKind" to JsonPrimitive("CONTROL"), "meshCode" to JsonPrimitive("GOAWAY:idle"), "bytesIn" to JsonPrimitive(29), "peerNode" to JsonPrimitive("tl")),
            row(3, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tl")),
        ))
        val lend = NodeData("L", "tl", listOf(
            row(0, "meshKind" to JsonPrimitive("CONTROL"), "meshCode" to JsonPrimitive("GOAWAY:idle"), "bytesOut" to JsonPrimitive(29), "peerNode" to JsonPrimitive("tr")),
            row(1, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tr"), "bytesIn" to JsonPrimitive(lenderCloseIn)),
        ))
        return listOf(req, lend)
    }

    @Test fun anOfferThatRacedTheLendersCloseIsExcusedOnlyWhenNothingCameBack() {
        val raced = Laws.join(synthetic(599, 0))
        assertEquals(1, raced.requesterOrphans)
        assertEquals(1, raced.orphansOfferRacedLenderClose)
        assertEquals(0, raced.orphansInClosedSessions)
        val unseen = Laws.join(synthetic(599, 0, 0))
        assertEquals(1, unseen.requesterOrphans)
        assertEquals(0, unseen.orphansOfferRacedLenderClose, "a lender that read no extra input never saw the offer: not excused")
        assertEquals(1, unseen.orphansInClosedSessions)
        val real = Laws.join(synthetic(200, 40))
        assertEquals(1, real.requesterOrphans)
        assertEquals(0, real.orphansOfferRacedLenderClose)
        assertEquals(1, real.orphansInClosedSessions, "an orphan that got bytes back and ended 200 is not the race")
    }

    @Test fun aSessionThatEndedWithNoGoawayOwesNoRowForFramesTheLenderNeverRead() {
        fun row(i: Int, vararg kv: Pair<String, kotlinx.serialization.json.JsonElement>) = Row(i, JsonObject(mapOf<String, kotlinx.serialization.json.JsonElement>("ts" to JsonPrimitive(1), "status" to JsonPrimitive(200), "bytesIn" to JsonPrimitive(0), "bytesOut" to JsonPrimitive(0), "sessionId" to JsonPrimitive("s9")) + kv))
        fun pair(sent: Int, recv: Int): List<NodeData> {
            val req = NodeData("R", "tr", (0 until sent).map { row(it, "meshKind" to JsonPrimitive("CONTROL"), "meshCode" to JsonPrimitive("STATE_REQ"), "bytesOut" to JsonPrimitive(16), "peerNode" to JsonPrimitive("tl")) } + row(sent, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tl")))
            val lend = NodeData("L", "tl", (0 until recv).map { row(it, "meshKind" to JsonPrimitive("CONTROL"), "meshCode" to JsonPrimitive("STATE_REQ"), "bytesIn" to JsonPrimitive(16), "peerNode" to JsonPrimitive("tr")) } + row(recv, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tr")))
            return listOf(req, lend)
        }
        // run 50303017696: A wrote 41 STATE_REQ, the wedged slow lender read 26, A closed the session with no GOAWAY from either side
        val real = Laws.l16(pair(3, 1)).violations.filterNot { it.startsWith("non-vacuity") }
        assertTrue(real.isEmpty(), real.toString())
        assertEquals(1L, Laws.l16(pair(3, 1)).detail["endedWithoutGoaway"])
        assertEquals(1, Laws.l16(pair(3, 7)).violations.count { !it.startsWith("non-vacuity") }, "a received row with no sent row is a violation on any session")
    }

    @Test fun anOrphanOnASessionWithNoGoawayAtAllIsNotJudged() {
        fun row(i: Int, vararg kv: Pair<String, kotlinx.serialization.json.JsonElement>) = Row(i, JsonObject(mapOf<String, kotlinx.serialization.json.JsonElement>("ts" to JsonPrimitive(1), "status" to JsonPrimitive(200), "bytesIn" to JsonPrimitive(0), "bytesOut" to JsonPrimitive(0), "sessionId" to JsonPrimitive("s1")) + kv))
        val req = NodeData("R", "tr", listOf(
            row(0, "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("INTENT"), "attemptId" to JsonPrimitive("a1"), "peerNode" to JsonPrimitive("tl")),
            row(1, "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("OUTCOME"), "attemptId" to JsonPrimitive("a1"), "peerNode" to JsonPrimitive("tl"), "status" to JsonPrimitive(599), "bytesOut" to JsonPrimitive(229)),
            row(2, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tl")),
        ))
        val lend = NodeData("L", "tl", listOf(row(0, "meshKind" to JsonPrimitive("SESSION"), "meshCode" to JsonPrimitive("close"), "peerNode" to JsonPrimitive("tr"), "bytesIn" to JsonPrimitive(16))))
        val j = Laws.join(listOf(req, lend))
        assertEquals(1, j.requesterOrphans)
        assertEquals(0, j.orphansInClosedSessions, "no GOAWAY from either side: nothing proves the lender read the offer")
        assertEquals(0, j.orphansOfferRacedLenderClose)
    }

    private fun midStream(egress: String, bytesIn: Long): Int {
        fun row(i: Int, vararg kv: Pair<String, kotlinx.serialization.json.JsonElement>) = Row(i, JsonObject(mapOf<String, kotlinx.serialization.json.JsonElement>("ts" to JsonPrimitive(1), "requestId" to JsonPrimitive("q")) + kv))
        val rows = listOf(
            row(0, "attemptId" to JsonPrimitive("a2"), "attemptIndex" to JsonPrimitive(2), "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("INTENT"), "peerNode" to JsonPrimitive("tl")),
            row(1, "attemptId" to JsonPrimitive("a2"), "attemptIndex" to JsonPrimitive(2), "meshKind" to JsonPrimitive("INFER_SENT"), "phase" to JsonPrimitive("OUTCOME"), "peerNode" to JsonPrimitive("tl"), "status" to JsonPrimitive(599), "meshCode" to JsonPrimitive("PEER_UNREACHABLE"), "bytesOut" to JsonPrimitive(805), "bytesIn" to JsonPrimitive(bytesIn)),
            row(2, "attemptId" to JsonPrimitive("t"), "attemptIndex" to JsonPrimitive(2), "terminal" to JsonPrimitive(true), "servedClass" to JsonPrimitive("PEER"), "servedProvider" to JsonPrimitive("peer:tl"), "peerNode" to JsonPrimitive("tl"), "egress" to JsonPrimitive(egress), "reach" to JsonPrimitive(egress), "status" to JsonPrimitive(502), "meshCode" to JsonPrimitive("PEER_UNREACHABLE_MID_STREAM"), "phase" to JsonPrimitive("OUTCOME")),
        )
        return Laws.l18(listOf(NodeData("R", "tr", rows))).violations.size
    }

    @Test fun aStreamThePeerLostMidwayIsJudgedOnItsInterruptedAttemptAndItsEgress() {
        assertEquals(0, midStream("PEER", 786), "the terminal row names the peer and says PEER: no violation")
        assertEquals(1, midStream("LOCAL", 786), "the prompt reached the peer and bytes came back: LOCAL understates the egress")
        assertEquals(0, midStream("LOCAL", 0), "nothing came back: not judged an understatement")
    }

    @Test fun anEmptyOrOneNodeFleetIsVacuousNotPassing() {
        val l = Laws.l16(captured().take(1))
        assertFalse(l.ok, "a single export cannot prove a cross-node law")
        assertEquals(0, Laws.l14(emptyList()).cases)
    }

    @Test fun theKotlinReportAndJoinLedgersPyAgreeOnTheCapture() {
        val py = Path.of(System.getProperty("asom.repoRoot"), "tools", "mesh", "join_ledgers.py")
        val rc = ProcessBuilder("python3", "-I", "--version").redirectErrorStream(true).start().let { it.waitFor(10, TimeUnit.SECONDS); it.exitValue() }
        assumeTrue(rc == 0 && Files.isRegularFile(py), "python3 is not available")
        val (nodes, results) = Report.loadRun(TWO_PROCESS)
        val report = Report.json.encodeToString(JsonObject.serializer(), Report.build(nodes, results))
        val f = Files.createTempFile("loadgen-report", ".json")
        Files.writeString(f, report)
        val p = ProcessBuilder("python3", "-I", py.toString(), TWO_PROCESS.toString(), "--compare", f.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor(60, TimeUnit.SECONDS)
        val agree = out.lines().filter { it.contains(" agree ") }
        assertTrue(agree.size >= 15, out)
        assertTrue(agree.all { it.startsWith("PASS") }, out)
        Report0.line("loadgen vs join_ledgers.py on the capture: ${agree.size} shared numbers, all PASS (python exit ${p.exitValue()}; the only FAIL line allowed is L-L16 non-vacuity of this capture)")
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ report math

    private fun r(vararg kv: Pair<String, Any?>): JsonObject = JsonObject(kv.associate { (k, v) -> k to (if (v == null) kotlinx.serialization.json.JsonNull else if (v is Boolean) JsonPrimitive(v) else if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString())) })

    @Test fun placementSharesLatencyAdviceKicksAndIdleWindowsAreComputedFromTheRows() {
        val rowsA = listOf(
            r("ts" to 1000L, "meshKind" to "INFER_SENT", "phase" to "INTENT", "peerNode" to "tagB", "attemptId" to "a1"),
            r("ts" to 1100L, "meshKind" to "INFER_SENT", "phase" to "INTENT", "peerNode" to "tagB", "attemptId" to "a2"),
            r("ts" to 1200L, "meshKind" to "INFER_SENT", "phase" to "INTENT", "peerNode" to "tagB", "attemptId" to "a3"),
            r("ts" to 1300L, "meshKind" to "INFER_SENT", "phase" to "INTENT", "peerNode" to "tagC", "attemptId" to "a4"),
            r("ts" to 1400L, "egress" to "CLOUD", "phase" to "INTENT", "attemptId" to "c1", "requestId" to "q9"),
            r("ts" to 1500L, "egress" to "LOCAL", "phase" to "OUTCOME", "terminal" to true, "servedClass" to "LOCAL", "requestId" to "q1", "adviceCode" to "none", "status" to 200),
            r("ts" to 1600L, "egress" to "LOCAL", "phase" to "OUTCOME", "terminal" to true, "servedClass" to "LOCAL", "requestId" to "q2", "adviceCode" to "followed", "routeDetail" to "EVICTED_TTFT:tagC", "status" to 200),
            r("ts" to 9000L, "meshKind" to "INFER_SENT", "phase" to "INTENT", "peerNode" to "tagB", "attemptId" to "a5"),
            r("ts" to 1250L, "meshKind" to "INFER_SENT", "phase" to "OUTCOME", "peerNode" to "tagB", "attemptId" to "a2", "meshCode" to "PEER_BUSY", "status" to 503),
        )
        val a = NodeData("A", "tagA", rowsA.mapIndexed { i, o -> Row(i, o) })
        val b = NodeData("B", "tagB", emptyList())
        val c = NodeData("C", "tagC", emptyList())
        val s = Report.shares(listOf(a, b, c), ReportOptions(windowFromMs = 1000, windowToMs = 2000))
        assertEquals(7L, s.long("placedTotal"))   // 3 to B, 1 to C, 1 cloud, 2 self; a5 at ts 9000 is outside the window
        assertEquals("B", s.str("maxLender"))
        assertEquals(428L, s.long("maxLenderSharePermille"))
        assertEquals(2L, s.long("usableLendersSeen"))
        val whole = Report.shares(listOf(a, b, c), ReportOptions())
        assertEquals(8L, whole.long("placedTotal"))

        assertEquals(5L, Report.percentile((1L..10L).toList(), 50))
        assertEquals(10L, Report.percentile((1L..10L).toList(), 95))
        assertEquals(null, Report.percentile(emptyList(), 50))

        val res = (1..10).map { Outcome(it, "p", true, 0, 0, 0, it * 10L, it * 5L, 200, "peer:b/m", "peer", null, false, 1, null, 10) } +
            Outcome(11, "p", false, 0, 0, 0, 5, 5, 200, "local:m", "local", "peer-unavailable", false, 1, null, 3)
        val lat = Report.latency(res)
        assertEquals(50L, (lat["peer"] as JsonObject).long("totalP50"))
        assertEquals(100L, (lat["peer"] as JsonObject).long("totalP95"))
        assertEquals(1L, (lat["local"] as JsonObject).long("n"))

        val rep = Report.build(listOf(a, b, c), mapOf("A" to res), ReportOptions(idleFromMs = 8000, idleToMs = 9500))
        assertEquals(1L, (rep["failovers"] as JsonObject).long("peer-unavailable"))
        assertEquals(1L, (rep["adviceByCode"] as JsonObject).long("followed"))
        assertEquals(1L, (rep["declinesByCode"] as JsonObject).long("PEER_BUSY"))
        assertEquals(1, (rep["kicks"] as kotlinx.serialization.json.JsonArray).size)
        assertEquals(1L, ((rep["cloudUsePerNode"] as JsonObject).long("A")))
        val idle = rep["idleWindow"] as JsonObject
        assertEquals(1L, (idle["ledgerRows"] as JsonObject).long("A"))
        assertEquals("asom.loadgen-report/1", rep.str("schema"))
        Report0.line("loadgen report math: shares ${s.long("maxLenderSharePermille")} permille max lender of ${s.long("placedTotal")} placed in the window, p50/p95 nearest rank, failovers, advice codes, kicks, declines, cloud use, idle window rows all as computed by hand")
    }

    @Test fun theRequestJoinCountsOrphansOnBothSides() {
        val terminal = { ts: Long, id: String -> r("ts" to ts, "egress" to "PEER", "status" to 200, "terminal" to true, "requestId" to id, "callerPkg" to "local-uid:u") }
        val node = NodeData("A", "t", listOf(terminal(1_050, "q1"), terminal(2_050, "q2"), terminal(9_000, "stray")).mapIndexed { i, o -> Row(i, o) })
        val out = listOf(
            Outcome(0, "p", true, 0, 1_000, 0, 100, 10, 200, "peer:x/m", "peer", null, false, 1, null, 5),
            Outcome(1, "p", true, 0, 2_000, 0, 100, 10, 200, "peer:x/m", "peer", null, false, 1, null, 5),
            Outcome(2, "p", true, 0, 5_000, 0, 100, 10, 200, "peer:x/m", "peer", null, false, 1, null, 5),
        )
        val j = Report.requestJoin(node, out)
        assertEquals(2L, j.long("matched"))
        assertEquals(1L, j.long("loadgenOrphans"))
        assertEquals(0L, j.long("ledgerOrphans")) // the stray row lies outside the generator's window
    }

    @Test fun theCapturedTraceHasAnUnbrokenChainAndTheReplanLimitIsStatedNotHidden() {
        val lines = Files.readAllLines(TWO_PROCESS.resolve("nodes/borrower/trace.jsonl"))
        val c = TraceCheck.verify(lines)
        assertTrue(c.chainOk, c.integrityFailures.toString())
        assertTrue(c.planLines > 0)
        assertEquals(c.planLines, c.replanUnavailable)
        assertTrue(c.toJson().str("replan")!!.startsWith("UNAVAILABLE"))
        val tampered = lines.toMutableList().also { it[2] = it[2].replaceFirst("\"t\":", "\"t\":9") }
        assertFalse(TraceCheck.verify(tampered).chainOk, "an edited line must break the chain")
        val swapped = lines.toMutableList().also { val t = it[1]; it[1] = it[3]; it[3] = t }
        assertFalse(TraceCheck.verify(swapped).chainOk, "swapped lines must break the chain")
        Report0.line("loadgen replay: captured trace ${c.lines} lines, ${c.planLines} plan lines, chain intact; an edited line and swapped lines are each detected; re-plan equality is UNAVAILABLE offline (digests only)")
        assertNotNull(c)
    }
}
