package xyz.mdhv.asom.loadgen

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ceil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.meshrouter.Replay

/** What the trace of one node proves offline. The trace holds digests, not the router's inputs, so a re-plan needs inputs that only a live test harness has. */
class TraceCheck(val lines: Int, val planLines: Int, val integrityFailures: List<String>, val replanUnavailable: Int) {
    val chainOk: Boolean get() = integrityFailures.isEmpty()

    fun toJson(): JsonObject = jobj(
        "lines" to jnum(lines.toLong()), "planLines" to jnum(planLines.toLong()), "chainOk" to JsonPrimitive(chainOk),
        "integrityFailures" to jnum(integrityFailures.size.toLong()), "firstFailures" to jarr(integrityFailures.take(5).map { JsonPrimitive(it) }),
        "replanUnavailable" to jnum(replanUnavailable.toLong()),
        "replan" to JsonPrimitive(if (replanUnavailable == 0) "checked" else "UNAVAILABLE: the exported trace holds digests of the router's inputs, not the inputs (no inputs export exists in S3; the in-process replay is MeshPipeline's PipelineTest)"),
    )

    companion object {
        /** `Replay.verify` with no inputs: the hash chain and the shape of every line are checked, every `plan` line is counted as "inputs not available". */
        fun verify(lines: List<String>): TraceCheck {
            val r = Replay.verify(lines) { null }
            val unavailable = r.mismatches.filter { it.contains("not available") }
            val integrity = r.mismatches.filter { !it.contains("not available") }
            return TraceCheck(lines.size, r.checked, integrity, unavailable.size)
        }
    }
}

class ReportOptions(
    /** The contention window: placement shares are counted over attempts whose intent row lies inside it (null: the whole run). */
    val windowFromMs: Long? = null,
    val windowToMs: Long? = null,
    /** An idle window: no row and no request may start inside it. */
    val idleFromMs: Long? = null,
    val idleToMs: Long? = null,
)

/**
 * `asom.loadgen-report/1`. It joins files the nodes exported and the results the generators wrote; it reads nothing from a network. Every number is derived from those files
 * and the report says which definition it used (docs/s3/FLEET.md). VIRTUALIZED runs stay labelled as such.
 */
object Report {
    const val SCHEMA = "asom.loadgen-report/1"
    val json = Json { prettyPrint = true }

    fun percentile(sorted: List<Long>, p: Int): Long? = if (sorted.isEmpty()) null else sorted[(ceil(p / 100.0 * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]

    private fun hist(items: Iterable<String?>): JsonObject = jobjOf(items.filterNotNull().groupingBy { it }.eachCount().toSortedMap().mapValues { jnum(it.value.toLong()) })

    fun loadResults(file: Path): List<Outcome> =
        if (!Files.isRegularFile(file)) emptyList() else Files.readAllLines(file, Charsets.UTF_8).filter { it.isNotBlank() }.map { Outcome.fromJson(Json.parseToJsonElement(it) as JsonObject) }

    fun lawJson(l: LawResult): JsonObject = jobj(
        "cases" to jnum(l.cases.toLong()), "ok" to JsonPrimitive(l.ok), "violationCount" to jnum(l.detail["violationCount"] ?: l.violations.size.toLong()),
        "violations" to jarr(l.violations.map { JsonPrimitive(it) }), "detail" to jobjOf(l.detail.mapValues { jnum(it.value) }),
    )

    fun joinJson(j: JoinResult): JsonObject = jobj(
        "attemptsJoined" to jnum(j.attemptsJoined.toLong()), "requesterOrphans" to jnum(j.requesterOrphans.toLong()), "lenderOrphans" to jnum(j.lenderOrphans.toLong()),
        "externalAttempts" to jnum(j.externalAttempts.toLong()), "orphansInClosedSessions" to jnum(j.orphansInClosedSessions.toLong()), "orphansOfferRacedLenderClose" to jnum(j.orphansOfferRacedLenderClose.toLong()), "collisions" to jnum(j.collisions.toLong()), "sessionsClosedBoth" to jnum(j.sessionsClosedBoth.toLong()), "sessionsJudged" to jnum(j.sessionsJudged.toLong()),
        "sessionsOpenOrOneSided" to jnum(j.sessionsOpenOrOneSided.toLong()), "orphanDetail" to jarr(j.orphanDetail.map { JsonPrimitive(it) }),
    )

    /** The target an attempt was placed on, by node name where the tag is one of the exported nodes. */
    private fun targetName(tag: String?, byTag: Map<String, NodeData>) = tag?.let { byTag[it]?.name ?: "tag:$it" } ?: "?"

    /** Placed attempts per target (a lender node, `cloud@<requester>` or `self@<requester>`) over the window, in parts per thousand of all placements. */
    fun shares(nodes: List<NodeData>, o: ReportOptions): JsonObject {
        val byTag = nodes.filter { it.tag != null }.associateBy { it.tag!! }
        val counts = LinkedHashMap<String, Long>()
        fun inWindow(r: Row) = (o.windowFromMs == null || r.ts >= o.windowFromMs) && (o.windowToMs == null || r.ts <= o.windowToMs)
        for (n in nodes) for (r in n.rows) {
            if (!inWindow(r)) continue
            when {
                r.kind == "INFER_SENT" && r.phase == "INTENT" -> counts.merge(targetName(r.peerNode, byTag), 1, Long::plus)
                r.kind == null && r.egress == "CLOUD" && r.phase == "INTENT" -> counts.merge("cloud@${n.name}", 1, Long::plus)
                r.terminal && r.servedClass == "LOCAL" -> counts.merge("self@${n.name}", 1, Long::plus)
            }
        }
        val total = counts.values.sum()
        val per = counts.toSortedMap().mapValues { (_, c) -> jobj("placed" to jnum(c), "sharePermille" to jnum(if (total == 0L) 0 else c * 1000 / total)) }
        val lenders = counts.filterKeys { k -> !k.startsWith("cloud@") && !k.startsWith("self@") }
        val maxLender = lenders.maxByOrNull { it.value }
        return jobj(
            "definition" to JsonPrimitive("placed attempt = peer INFER_SENT intent row, cloud attempt intent row, or a terminal row served LOCAL (self), counted in the window; share = placed / all placed"),
            "placedTotal" to jnum(total), "targets" to jobjOf(per),
            "usableLendersSeen" to jnum(lenders.size.toLong()),
            "maxLender" to jstr(maxLender?.key), "maxLenderSharePermille" to jnum(if (total == 0L || maxLender == null) 0 else maxLender.value * 1000 / total),
            "maxAnySharePermille" to jnum(if (total == 0L) 0 else (counts.values.maxOrNull() ?: 0) * 1000 / total),
        )
    }

    fun latency(results: List<Outcome>): JsonObject {
        val tiers = results.filter { it.status in 200..299 && it.error == null }.groupBy { (it.egress ?: "unknown").lowercase() }
        return jobjOf(
            tiers.toSortedMap().mapValues { (_, rs) ->
                val tot = rs.map { it.totalMs }.sorted()
                val ttft = rs.mapNotNull { it.ttftMs }.sorted()
                jobj(
                    "n" to jnum(rs.size.toLong()), "totalP50" to (percentile(tot, 50)?.let { jnum(it) } ?: JsonPrimitive(null as String?)), "totalP95" to (percentile(tot, 95)?.let { jnum(it) } ?: JsonPrimitive(null as String?)),
                    "ttftP50" to (percentile(ttft, 50)?.let { jnum(it) } ?: JsonPrimitive(null as String?)), "ttftP95" to (percentile(ttft, 95)?.let { jnum(it) } ?: JsonPrimitive(null as String?)),
                )
            },
        )
    }

    /**
     * The generators' results against each requester node's terminal rows. No request id crosses the control channel, so the join is by time and class: a result takes the
     * earliest unmatched terminal row of its node that completed inside [start - 100 ms, start + total + 2 s] with the same egress class and status.
     */
    fun requestJoin(node: NodeData, results: List<Outcome>): JsonObject {
        val terminals = node.rows.filter { it.terminal && it.requestId != null }.sortedBy { it.ts }
        val used = HashSet<Int>()
        var matched = 0
        val unmatchedResults = ArrayList<Int>()
        for (r in results.sortedBy { it.startWallMs }) {
            val t = terminals.firstOrNull {
                it.index !in used && it.ts >= r.startWallMs - 100 && it.ts <= r.startWallMs + r.totalMs + 2_000 &&
                    (r.egress == null || it.egress.equals(r.egress, ignoreCase = true)) && (r.status == 0L || it.status == r.status)
            }
            if (t == null) unmatchedResults += r.index else { used += t.index; matched++ }
        }
        val lo = results.minOfOrNull { it.startWallMs - 100 } ?: Long.MAX_VALUE
        val hi = results.maxOfOrNull { it.startWallMs + it.totalMs + 2_000 } ?: Long.MIN_VALUE
        val ledgerOrphans = terminals.count { it.index !in used && it.ts in lo..hi && it.o.str("callerPkg")?.startsWith("local-") == true }
        return jobj("results" to jnum(results.size.toLong()), "matched" to jnum(matched.toLong()), "loadgenOrphans" to jnum(unmatchedResults.size.toLong()), "ledgerOrphans" to jnum(ledgerOrphans.toLong()))
    }

    fun build(nodes: List<NodeData>, results: Map<String, List<Outcome>>, o: ReportOptions = ReportOptions()): JsonObject {
        val all = results.values.flatten()
        val laws = listOf(Laws.l14(nodes), Laws.l16(nodes), Laws.l17(nodes), Laws.l18(nodes))
        val terminals = nodes.flatMap { n -> n.rows.filter { it.terminal } }
        val kicks = nodes.flatMap { n -> n.rows.filter { it.terminal && it.routeDetail?.contains("EVICTED_") == true }.map { r -> "${n.name}: ${r.routeDetail}" } }
        val declines = nodes.flatMap { n -> n.rows.filter { it.kind == "INFER_SENT" && it.phase == "OUTCOME" && it.code != null && it.status !in 200..299 }.map { it.code } }
        val idle: JsonElement = if (o.idleFromMs == null || o.idleToMs == null) JsonPrimitive("no idle window requested") else jobj(
            "fromMs" to jnum(o.idleFromMs), "toMs" to jnum(o.idleToMs),
            "ledgerRows" to jobjOf(nodes.associate { n -> n.name to jnum(n.rows.count { it.ts in o.idleFromMs..o.idleToMs }.toLong()) }),
            "requestsStarted" to jnum(all.count { it.startWallMs in o.idleFromMs..o.idleToMs }.toLong()),
            "note" to JsonPrimitive("rows with ts inside the window; the pcap proves the wire side (tools/mesh/fleet_assert.py)"),
        )
        return jobj(
            "schema" to JsonPrimitive(SCHEMA),
            "label" to JsonPrimitive("VIRTUALIZED - NOT DEVICE EVIDENCE when produced by a hosted job; a device run is labelled by its checklist row"),
            "nodes" to jarr(nodes.map { n -> jobj("name" to JsonPrimitive(n.name), "tag" to jstr(n.tag), "rows" to jnum(n.rows.size.toLong()), "traceLines" to jnum(n.traceLines.size.toLong())) }),
            "requests" to jobj(
                "total" to jnum(all.size.toLong()), "ok" to jnum(all.count { it.status in 200..299 && it.error == null }.toLong()),
                "byEgress" to hist(all.map { it.egress?.lowercase() }), "byStatus" to hist(all.map { it.status.toString() }), "byRequester" to jobjOf(results.mapValues { jnum(it.value.size.toLong()) }),
                "servedBy" to hist(all.map { it.servedBy?.substringBefore('/') }),
            ),
            "shares" to shares(nodes, o),
            "latency" to latency(all),
            "failovers" to hist(all.map { it.failover }),
            "interruptions" to jnum(all.count { it.interrupted }.toLong()),
            "kicks" to jarr(kicks.map { JsonPrimitive(it) }),
            "declinesByCode" to hist(declines),
            "cloudUsePerNode" to jobjOf(nodes.associate { n -> n.name to jnum(n.rows.count { it.kind == null && it.egress == "CLOUD" && it.phase == "INTENT" }.toLong()) }),
            "adviceByCode" to hist(terminals.map { it.adviceCode }),
            "laws" to jobjOf(laws.associate { it.law to lawJson(it) }),
            "joins" to jobj(
                "attempts" to joinJson(Laws.join(nodes)),
                "requests" to jobjOf(results.entries.associate { (name, rs) -> name to (nodes.firstOrNull { it.name == name }?.let { requestJoin(it, rs) } ?: JsonPrimitive("no ledger for $name")) }),
            ),
            "idleWindow" to idle,
            "trace" to jobjOf(nodes.associate { n -> n.name to (if (n.traceLines.isEmpty()) JsonPrimitive("no trace exported") else TraceCheck.verify(n.traceLines).toJson()) }),
        )
    }

    /** `<run>/nodes/<name>/{ledger.jsonl,trace.jsonl,identity.json,loadgen.jsonl}`: the layout `asom-loadgen run --out <run>/nodes/<name>` and tools/mesh/fleet_run.py write. */
    fun loadRun(run: Path): Pair<List<NodeData>, Map<String, List<Outcome>>> {
        val base = run.resolve("nodes")
        val dirs = Files.list(base).use { s -> s.filter { Files.isDirectory(it) && Files.isRegularFile(it.resolve("ledger.jsonl")) }.sorted().toList() }
        require(dirs.isNotEmpty()) { "no node directory with a ledger.jsonl under $base" }
        val nodes = dirs.map { NodeData.load(it) }
        val results = nodes.zip(dirs).associate { (n, d) -> n.name to loadResults(d.resolve("loadgen.jsonl")) }.filterValues { it.isNotEmpty() }
        return nodes to results
    }
}
