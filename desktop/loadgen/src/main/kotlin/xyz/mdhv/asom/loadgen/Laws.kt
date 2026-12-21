package xyz.mdhv.asom.loadgen

/**
 * The ledger laws of design 8.4 that can be judged from the nodes' EXPORTS alone (no wire tap, no clock): L-L14, L-L16, L-L17 and L-L18, plus the cross-node attempt
 * join. The definitions are the ones in docs/s3/FLEET.md "Checker definitions"; `tools/mesh/join_ledgers.py` is the second, independent implementation of the same text
 * and CI requires the two to report identical case and violation counts.
 *
 * What this cannot prove: durability ordering across a crash (that is the SIGKILL harness), L-L15 (needs the record tap), and anything about a node whose export is missing.
 * A row file is the node's own account (P1); a join of two accounts shows that they agree, not that either is true.
 */
class LawResult(val law: String, val cases: Int, val violations: List<String>, val detail: Map<String, Long> = emptyMap()) {
    val ok: Boolean get() = violations.isEmpty()
}

class JoinResult(
    val attemptsJoined: Int,
    val requesterOrphans: Int,
    val lenderOrphans: Int,
    val externalAttempts: Int,
    val orphansInClosedSessions: Int,
    /** Requester orphans on a session both nodes closed whose offer got no byte back (outcome 599) and whose lender had sent a GOAWAY: the offer raced the lender's close and was never read. Not counted in [orphansInClosedSessions]. */
    val orphansOfferRacedLenderClose: Int,
    val collisions: Int,
    val sessionsClosedBoth: Int,
    val sessionsJudged: Int,
    val sessionsOpenOrOneSided: Int,
    val orphanDetail: List<String>,
)

object Laws {
    const val MAX_LISTED = 20

    private val FRAME_KINDS = setOf("CONTROL", "PAIRING", "REVOCATION", "MANIFEST_SENT", "MANIFEST_RECEIVED")
    private val OPEN_CODES = setOf("established", "pairing")

    /** The frame types a live fleet must have exercised for L-L16 to mean anything (non-vacuity). */
    val MANDATORY_CODES = listOf("HELLO", "HELLO_ACK", "STATE_REQ", "STATE")

    fun isClose(r: Row): Boolean = r.kind == "SESSION" && r.code != null && r.code !in OPEN_CODES

    /** `S` (sent) or `R` (received) for a per-frame row; null for a row of another shape. */
    fun direction(r: Row): String? = when {
        r.kind !in FRAME_KINDS -> null
        r.kind == "MANIFEST_SENT" -> "S"
        r.kind == "MANIFEST_RECEIVED" -> "R"
        r.bytesOut > 0 -> "S"
        r.bytesIn > 0 -> "R"
        else -> null
    }

    /** The code a frame row is counted under: every manifest row is `MANIFEST` (the received row's code is the verdict). */
    fun frameCode(r: Row): String = if (r.kind == "MANIFEST_SENT" || r.kind == "MANIFEST_RECEIVED") "MANIFEST" else r.code ?: "?"

    private fun capped(v: List<String>) = if (v.size > MAX_LISTED) v.take(MAX_LISTED) + "... and ${v.size - MAX_LISTED} more" else v

    /** L-L14: every TCP connect has a durable DIAL intent before its outcome (and so before its SYN). */
    fun l14(nodes: List<NodeData>): LawResult {
        val v = ArrayList<String>()
        var cases = 0
        var open = 0L
        for (n in nodes) {
            val intents = HashMap<String, Int>()
            val outcomes = HashSet<String>()
            for (r in n.rows) {
                if (r.kind != "DIAL") continue
                cases++
                val sid = r.sessionId
                if (sid == null || r.destAddr == null) { v += "${n.name}: a DIAL row #${r.index} has no sessionId or destAddr"; continue }
                if (r.phase == "INTENT") intents.putIfAbsent(sid, r.index)
                else if (r.phase == "OUTCOME") {
                    outcomes += sid
                    val i = intents[sid]
                    if (i == null || i > r.index) v += "${n.name}: DIAL outcome #${r.index} (session $sid) has no earlier intent"
                }
            }
            open += intents.keys.count { it !in outcomes }
        }
        return LawResult("L-L14", cases, capped(v), mapOf("violationCount" to v.size.toLong(), "dialsWithoutOutcome" to open))
    }

    /** One session's frame-row counts on one node, by direction and code, and whether that node wrote its close row. */
    private class Dir(val from: SessionSide, val to: SessionSide, val fromName: String, val toName: String)

    private class SessionSide(var closed: Boolean = false, val counts: HashMap<String, Int> = HashMap(), var closeIn: Long = 0)

    private fun goaways(s: SessionSide, d: String) = s.counts.filterKeys { it.startsWith("$d GOAWAY") }.values.sum()

    /**
     * The transport carried the end of the session: every GOAWAY either side sent was received by the other. A session whose connection died under the chaos (an address change, a killed
     * node) has frames written, durably and before the send, that no one received; it is not judged.
     */
    private fun deliveredEnd(x: SessionSide, y: SessionSide) = goaways(x, "S") == goaways(y, "R") && goaways(y, "S") == goaways(x, "R")

    private fun sessionSides(n: NodeData): Map<String, SessionSide> {
        val m = LinkedHashMap<String, SessionSide>()
        for (r in n.rows) {
            val sid = r.sessionId ?: continue
            val side = m.getOrPut(sid) { SessionSide() }
            if (isClose(r)) { side.closed = true; side.closeIn += r.bytesIn }
            val d = direction(r) ?: continue
            side.counts.merge("$d ${frameCode(r)}", 1, Int::plus)
        }
        return m
    }

    /**
     * L-L16: on every session that BOTH nodes closed AND whose GOAWAY frames were delivered both ways, each frame row a node wrote as sent has exactly one received row on the other node (same code), and every
     * attempt intent on a session that node closed has an outcome row. Sessions without a close row on both sides are not judged here (they belong to the crash tests)
     * and are counted in the join result.
     */
    fun l16(nodes: List<NodeData>): LawResult {
        val v = ArrayList<String>()
        var cases = 0
        val sides = nodes.associate { it.name to sessionSides(it) }
        val exercised = HashMap<String, Long>()
        var judged = 0
        var excused = 0L
        var abortive = 0L
        for (i in nodes.indices) for (j in i + 1 until nodes.size) {
            val a = nodes[i]; val b = nodes[j]
            val sa = sides.getValue(a.name); val sb = sides.getValue(b.name)
            for ((sid, x) in sa) {
                val y = sb[sid] ?: continue
                if (!x.closed || !y.closed || !deliveredEnd(x, y)) continue
                // A session nobody said GOAWAY on (0 == 0 above) did not end in order: a requester that gave up on a wedged lender, or a lost path, drops the connection with frames
                // still in the lender's socket that it never read (run 50303017696: A wrote 41 STATE_REQ, the slow lender E read 26, A closed its wedged session with no GOAWAY, and E's
                // last STATE replies crossed A's close). Those sessions owe no row for what was never read, but a received row without a sent one is still a violation.
                val inOrder = goaways(x, "S") + goaways(y, "S") > 0
                if (!inOrder) abortive++
                judged++
                val keys = (x.counts.keys + y.counts.keys).filter { it.startsWith("S ") || it.startsWith("R ") }
                for (k in keys.map { it.substring(2) }.toSortedSet()) {
                    for (dir in listOf(Dir(x, y, a.name, b.name), Dir(y, x, b.name, a.name))) {
                        val sent = dir.from.counts["S $k"] ?: 0
                        val recv = dir.to.counts["R $k"] ?: 0
                        cases++
                        if (inOrder && sent > 0) exercised.merge(k, sent.toLong(), Long::plus)
                        if (!inOrder) { if (recv > sent) v += "session $sid $k: ${dir.toName} wrote $recv received row(s), ${dir.fromName} wrote only $sent sent row(s) (a session that ended with no GOAWAY)" }
                        else if (sent > recv && dir.to.closeIn > 0) excused++ // the frame reached the closing receiver; its SESSION close row carries the bytes (8.4)
                        else if (sent != recv) v += "session $sid $k: ${dir.fromName} wrote $sent sent row(s), ${dir.toName} wrote $recv received row(s)"
                    }
                }
            }
        }
        // attempt closure: an attempt intent on a session this node closed has an outcome row
        for (n in nodes) {
            val closedSessions = sides.getValue(n.name).filterValues { it.closed }.keys
            val outcomes = HashSet<String>()
            n.rows.filter { (it.kind == "INFER_SENT" || it.kind == "INFER_SERVED") && it.phase == "OUTCOME" }.forEach { outcomes += "${it.kind} ${it.attemptId}" }
            for (r in n.rows) {
                if ((r.kind != "INFER_SENT" && r.kind != "INFER_SERVED") || r.phase != "INTENT" || r.sessionId !in closedSessions) continue
                cases++
                if ("${r.kind} ${r.attemptId}" !in outcomes) v += "${n.name}: ${r.kind} attempt ${r.attemptId} has an intent and no outcome on a closed session"
            }
        }
        for (m in MANDATORY_CODES) if ((exercised[m] ?: 0L) == 0L) v += "non-vacuity: no $m frame was exercised on a session closed by both nodes"
        val detail = LinkedHashMap<String, Long>()
        detail["violationCount"] = v.size.toLong()
        detail["sessionsJudged"] = judged.toLong()
        detail["excusedByCloseBytes"] = excused
        detail["endedWithoutGoaway"] = abortive
        exercised.toSortedMap().forEach { (k, c) -> detail["frames:$k"] = c }
        return LawResult("L-L16", cases, capped(v), detail)
    }

    /** L-L17: content is preceded, in the same node's file, by an intent row of the same request or attempt and destination class. */
    fun l17(nodes: List<NodeData>): LawResult {
        val v = ArrayList<String>()
        var cases = 0
        for (n in nodes) {
            val intentIdx = HashMap<String, Int>()
            for (r in n.rows) if (r.phase == "INTENT") {
                when {
                    r.kind == "INFER_SENT" -> { intentIdx.putIfAbsent("P ${r.attemptId}", r.index); intentIdx.putIfAbsent("PR ${r.requestId}", r.index) }
                    r.kind == "INFER_SERVED" -> intentIdx.putIfAbsent("L ${r.attemptId}", r.index)
                    r.kind == null && r.egress == "CLOUD" -> { intentIdx.putIfAbsent("C ${r.attemptId}", r.index); intentIdx.putIfAbsent("CR ${r.requestId}", r.index) }
                }
            }
            fun need(key: String, r: Row, what: String) {
                cases++
                val i = intentIdx[key]
                if (i == null || i > r.index) v += "${n.name}: $what (row #${r.index}) has no earlier intent row ($key)"
            }
            for (r in n.rows) {
                when {
                    r.kind == "INFER_SENT" && r.phase == "OUTCOME" && r.bytesOut > 0 -> need("P ${r.attemptId}", r, "peer attempt that sent content")
                    r.kind == "INFER_SERVED" && r.phase == "OUTCOME" && r.status == 200L -> need("L ${r.attemptId}", r, "lender attempt that served")
                    r.kind == null && r.egress == "CLOUD" && r.phase == "OUTCOME" && !r.terminal && r.bytesOut > 0 -> need("C ${r.attemptId}", r, "cloud attempt that sent content")
                    r.terminal && r.o.str("reach") == "PEER" -> need("PR ${r.requestId}", r, "terminal row of a request that reached a peer")
                    r.terminal && r.o.str("reach") == "CLOUD" -> need("CR ${r.requestId}", r, "terminal row of a request that reached the cloud")
                }
            }
        }
        return LawResult("L-L17", cases, capped(v), mapOf("violationCount" to v.size.toLong()))
    }

    private fun is2xx(r: Row) = r.status in 200..299

    /**
     * L-L18: the terminal row names the one serving outcome row's provider (and model, where that row recorded one); attemptIndex is constant across an attempt's rows and differs
     * between the attempts of a request. 8.4 says it is 0-based, but an attempt that failed at the dial has only DIAL rows (no request id), so a failed-over request may start above 0;
     * those are counted as `indexGaps`, not violations.
     */
    fun l18(nodes: List<NodeData>): LawResult {
        val v = ArrayList<String>()
        var cases = 0
        var modelUnchecked = 0L
        var indexGaps = 0L
        for (n in nodes) {
            val byReq = n.rows.filter { it.requestId != null }.groupBy { it.requestId!! }
            for ((req, rows) in byReq) {
                val t = rows.firstOrNull { it.terminal }
                if (t != null && t.servedClass == "PEER") {
                    cases++
                    val served = rows.filter { it.kind == "INFER_SENT" && it.phase == "OUTCOME" && is2xx(it) }
                    if (served.isEmpty() && (t.code ?: "").endsWith("_MID_STREAM")) {
                        // A stream the peer began and lost (headers committed, ended in-band): its serving attempt has no 2xx outcome (the requester writes 599 when the connection dies), so
                        // the attempt is the outcome row with the terminal's attemptIndex and peer. Identity applies to it, and so does the egress: a peer that took the prompt and sent
                        // bytes back saw the content, so the terminal row (and the header built from it) may not say LOCAL.
                        val cand = rows.filter { it.kind == "INFER_SENT" && it.phase == "OUTCOME" && it.attemptIndex == t.attemptIndex && it.peerNode == t.peerNode }
                        if (cand.size != 1) v += "${n.name}: request $req ended mid-stream on ${t.peerNode} but has ${cand.size} outcome rows for its attempt ${t.attemptIndex}"
                        else {
                            val s = cand.single()
                            if (t.servedProvider != "peer:${s.peerNode}") v += "${n.name}: request $req servedProvider '${t.servedProvider}' != peer:${s.peerNode}"
                            if (s.bytesIn > 0 && s.bytesOut > 0 && t.egress != "PEER") v += "${n.name}: request $req ended mid-stream after peer ${s.peerNode} took ${s.bytesOut} bytes and returned ${s.bytesIn}, but its terminal row records egress=${t.egress} reach=${t.o.str("reach")}"
                        }
                    } else if (served.size != 1) v += "${n.name}: request $req terminal row is PEER-served but has ${served.size} serving outcome rows (terminal status=${t.status} code=${t.code} attemptIndex=${t.attemptIndex}; INFER_SENT outcomes of the request: ${rows.filter { it.kind == "INFER_SENT" && it.phase == "OUTCOME" }.map { Triple(it.attemptIndex, it.status, it.code) }})"
                    else {
                        val s = served.single()
                        if (t.servedProvider != "peer:${s.peerNode}") v += "${n.name}: request $req servedProvider '${t.servedProvider}' != peer:${s.peerNode}"
                        if (t.peerNode != s.peerNode) v += "${n.name}: request $req terminal peerNode '${t.peerNode}' != serving row's '${s.peerNode}'"
                        if (t.attemptIndex != s.attemptIndex) v += "${n.name}: request $req terminal attemptIndex differs from the serving attempt's"
                        if (s.servedModel != null) { if (t.servedModel != s.servedModel) v += "${n.name}: request $req servedModel '${t.servedModel}' != '${s.servedModel}'" } else modelUnchecked++
                    }
                } else if (t != null && t.servedClass == "CLOUD") {
                    cases++
                    val served = rows.filter { it.kind == null && it.egress == "CLOUD" && it.phase == "OUTCOME" && !it.terminal && is2xx(it) }
                    if (served.isEmpty()) {
                        // a cloud attempt that served has no separate outcome row: the terminal row is its outcome (only a failed attempt appends one); the intent row of the terminal's own attempt completes the record
                        val intents = rows.filter { it.kind == null && it.egress == "CLOUD" && it.phase == "INTENT" && !it.terminal && t.attemptId != null && it.attemptId == t.attemptId }
                        if (!is2xx(t) || intents.size != 1) v += "${n.name}: request $req terminal row is CLOUD-served with 0 serving outcome rows and ${intents.size} cloud intent rows of the terminal's attempt (terminal status=${t.status} attemptId=${t.attemptId})"
                        else if (t.servedProvider != intents.single().servedProvider || t.servedModel != intents.single().servedModel || t.attemptIndex != intents.single().attemptIndex) v += "${n.name}: request $req terminal provider/model/attemptIndex differ from its cloud intent row"
                    } else if (served.size != 1) v += "${n.name}: request $req terminal row is CLOUD-served but has ${served.size} serving outcome rows"
                    else if (t.servedProvider != served.single().servedProvider || t.servedModel != served.single().servedModel) v += "${n.name}: request $req terminal provider/model differ from the cloud outcome row"
                }
                // the terminal row is the request's own record and carries its own attempt id; only attempt rows are indexed
                val attemptRows = rows.filter { it.attemptId != null && it.attemptIndex != null && !it.terminal }
                if (attemptRows.isNotEmpty()) {
                    cases++
                    val per = attemptRows.groupBy { it.attemptId!! }
                    for ((a, rs) in per) if (rs.map { it.attemptIndex }.toSet().size != 1) v += "${n.name}: attempt $a has rows with different attemptIndex"
                    val firsts = per.values.map { it.map { r -> r.attemptIndex }.toSet() }.filter { it.size == 1 }.map { it.single()!! }
                    if (firsts.isNotEmpty() && (firsts.size != firsts.toSet().size || firsts.min() < 0)) v += "${n.name}: request $req gives two attempts the same attemptIndex (or a negative one)"
                    if (attemptRows.minOf { it.attemptIndex!! } > 0) indexGaps++
                }
            }
        }
        return LawResult("L-L18", cases, capped(v), mapOf("violationCount" to v.size.toLong(), "modelUnchecked" to modelUnchecked, "indexGaps" to indexGaps))
    }

    /**
     * The attempt join of design 8.4 "Export": requester rows and lender rows meet on (requester tag, lender tag, attemptId). A node without a known tag cannot be a join
     * end; an attempt whose peer is not among the exported nodes is `external` (not an orphan).
     */
    fun join(nodes: List<NodeData>): JoinResult {
        val byTag = nodes.filter { it.tag != null }.associateBy { it.tag!! }
        class Att(val node: NodeData, val kind: String, val attemptId: String, val peer: String?, val sessionId: String?)
        val req = LinkedHashMap<String, Att>() // key node|attempt
        val lend = LinkedHashMap<String, Att>()
        var collisions = 0
        for (n in nodes) for (r in n.rows) {
            val a = r.attemptId ?: continue
            if (r.kind == "INFER_SENT") {
                val k = "${n.name}|$a"
                if (r.phase == "INTENT" && req.containsKey(k)) collisions++
                req.putIfAbsent(k, Att(n, "INFER_SENT", a, r.peerNode, r.sessionId))
            } else if (r.kind == "INFER_SERVED") lend.putIfAbsent("${n.name}|$a", Att(n, "INFER_SERVED", a, r.peerNode, r.sessionId))
        }
        var joined = 0; var ro = 0; var lo = 0; var ext = 0; var inClosed = 0; var raced = 0
        val outcomeOf = HashMap<String, Row>() // requester node|attempt -> its INFER_SENT outcome row
        for (n in nodes) for (r in n.rows) if (r.kind == "INFER_SENT" && r.phase == "OUTCOME" && r.attemptId != null) outcomeOf.putIfAbsent("${n.name}|${r.attemptId}", r)
        val side0 = nodes.associate { it.name to sessionSides(it) }
        fun closedBoth(x: String, y: String, sid: String?): Boolean {
            val sx = sid?.let { side0.getValue(x)[it] }
            val sy = sid?.let { side0.getValue(y)[it] }
            // judged only when the end is PROVEN read through: a GOAWAY was sent and received (deliveredEnd alone is also true for a session nobody sent a GOAWAY on: 0 == 0, and a
            // requester that gave up and dropped the connection leaves offers in the socket the lender never read, so it owes no row for them)
            return sx != null && sy != null && sx.closed && sy.closed && deliveredEnd(sx, sy) && goaways(sx, "S") + goaways(sy, "S") > 0
        }
        val detail = ArrayList<String>()
        val matchedLend = HashSet<String>()
        for ((_, x) in req) {
            val lender = x.peer?.let { byTag[it] }
            if (lender == null) { ext++; continue }
            val l = lend["${lender.name}|${x.attemptId}"]
            if (l != null && l.peer != null && l.peer == x.node.tag) { joined++; matchedLend += "${lender.name}|${x.attemptId}" }
            else {
                ro++
                val out = outcomeOf["${x.node.name}|${x.attemptId}"]
                val closed = closedBoth(x.node.name, lender.name, x.sessionId)
                // The offer raced the lender's own close: nothing came back (599, no byte in) the lender had said GOAWAY on that session, AND the lender's close row carries uncovered input bytes
                // (the offer reached a closing lender: the evidence L-L16 requires). A lender that read nothing extra and wrote no row is a real orphan.
                val ls = x.sessionId?.let { side0.getValue(lender.name)[it] }
                val racedClose = closed && out != null && out.status == 599L && out.bytesIn == 0L && ls != null && goaways(ls, "S") > 0 && ls.closeIn > 0
                if (racedClose) raced++ else if (closed) inClosed++
                detail += "requester ${x.node.name} attempt ${x.attemptId} -> ${lender.name}: no lender row [session closed by both with GOAWAY delivered=$closed, requester outcome status=${out?.status} code=${out?.code} bytesIn=${out?.bytesIn}, lender GOAWAY sent=${ls?.let { goaways(it, "S") }}, lender close bytesIn=${ls?.closeIn}${if (racedClose) ", EXCUSED offer raced the lender's close" else ""}]"
            }
        }
        for ((k, l) in lend) {
            if (k in matchedLend) continue
            val requester = l.peer?.let { byTag[it] }
            if (requester == null) { ext++; continue }
            lo++; if (closedBoth(l.node.name, requester.name, l.sessionId)) inClosed++; detail += "lender ${l.node.name} attempt ${l.attemptId} <- ${requester.name}: no requester row"
        }
        // sessions: closed by both ends vs not
        val sides = nodes.associate { it.name to sessionSides(it) }
        var both = 0; var rest = 0; var judgedSessions = 0
        val seen = HashSet<String>()
        for (i in nodes.indices) for (j in i + 1 until nodes.size) {
            val sa = sides.getValue(nodes[i].name); val sb = sides.getValue(nodes[j].name)
            for ((sid, x) in sa) { val y = sb[sid] ?: continue; if (!seen.add("$sid|${nodes[i].name}|${nodes[j].name}")) continue; if (x.closed && y.closed) { both++; if (deliveredEnd(x, y)) judgedSessions++ } else rest++ }
        }
        return JoinResult(joined, ro, lo, ext, inClosed, raced, collisions, both, judgedSessions, rest, detail.take(MAX_LISTED))
    }
}
