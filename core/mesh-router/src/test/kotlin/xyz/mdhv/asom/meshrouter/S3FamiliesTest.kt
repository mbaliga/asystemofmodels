package xyz.mdhv.asom.meshrouter

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.mesh.policy.Freshness

/**
 * R10 to R15 (S3_PLAN 4.1 to 4.5, 4.9): vectors in `src/test/resources/conformance/router`, oracle `self`, cross-checked by `tools/ref_s3.py` (an independent Python
 * reading; `python3 -I core/mesh-router/tools/ref_s3.py check` recomputes every expectation). Each family prints `family <F>: <n> vectors, <pass> pass, <fail> fail`.
 */
class S3FamiliesTest {
    private fun load(name: String): List<JsonObject> {
        val f = File(W.repoRoot, "core/mesh-router/src/test/resources/conformance/router/$name")
        return Json.parseToJsonElement(f.readText()).jsonObject["vectors"]!!.jsonArray.map { it.jsonObject }
    }

    private fun ids(a: JsonArray) = a.map { it.jsonPrimitive.content }

    private fun runFamily(fam: String, file: String, min: Int, run: (JsonObject) -> JsonObject) {
        val vs = load(file)
        var pass = 0
        val fails = ArrayList<String>()
        for (v in vs) {
            val got = try { run(v["input"]!!.jsonObject) } catch (e: Throwable) { fails += "${v["id"]!!.jsonPrimitive.content}: ${e::class.simpleName}: ${e.message}"; continue }
            val want = v["expect"]!!.jsonObject
            if (got == want) pass++ else fails += "${v["id"]!!.jsonPrimitive.content}: expected $want but observed $got"
        }
        println("family $fam: ${vs.size} vectors, $pass pass, ${fails.size} fail, oracle: self")
        fails.take(5).forEach { println("  FAIL $it") }
        assertEquals(emptyList(), fails, "$fam failed")
        assertTrue(vs.size >= min, "$fam has ${vs.size} vectors, floor $min")
    }

    private fun longs(xs: List<Long>): JsonArray = buildJsonArray { xs.forEach { add(JsonPrimitive(it)) } }

    private fun strs(xs: List<String>): JsonArray = buildJsonArray { xs.forEach { add(JsonPrimitive(it)) } }

    private fun nodeOf(a: PlannedAttempt): String = if (a.tier == Tier.SELF) ReservationBook.SELF else a.nodeId!!

    // ---------------------------------------------------------------------------------------------------------------- R10
    private fun r10(inp: JsonObject): JsonObject {
        if (inp.str("kind") == "book") {
            val cfg = MeshConfig(coolDownMs = inp.long("coolDownMs"), cloudConcurrency = inp.long("cloudConcurrency").toInt())
            val b = ReservationBook(cfg)
            val reads = ArrayList<Long>()
            for (s in inp.arr("steps")) {
                val o = s.jsonObject
                when {
                    "reserve" in o -> o.obj("reserve").let { r -> b.reserve(r.str("attempt"), r.str("node"), r.long("ms"), if (r["deadlineAt"] is JsonNull) null else r.long("deadlineAt")) }
                    "release" in o -> b.release(o.str("release"))
                    "lost" in o -> o.obj("lost").let { b.lost(it.str("attempt"), it.long("at")) }
                    "read" in o -> o.obj("read").let { reads += b.reservedMs(it.str("node"), it.long("at")) }
                    "readLive" in o -> o.obj("readLive").let { reads += b.liveCount(it.str("node"), it.long("at")).toLong() }
                    "readCloud" in o -> o.obj("readCloud").let { reads += b.cloudQueueMs(it.str("provider"), it.long("at")) }
                }
            }
            return buildJsonObject { put("reads", longs(reads)) }
        }
        val (q, base) = S3World.query(inp.obj("world").obj("query")) to S3World.snapshot(inp.obj("world"))
        val book = ReservationBook(base.config)
        val chosen = ArrayList<String>()
        for (k in 0 until inp.long("requests").toInt()) {
            val snap = SnapshotBuilder.freeze(base, book, EngineOccupancy.IDLE, null, null)
            val top = MeshRouter().plan(q, snap).attempts.first()
            chosen += top.id()
            book.reserve("r$k", nodeOf(top), maxOf(1L, top.estimate!!.totalMs - top.estimate.queueMs))
        }
        return buildJsonObject { put("placements", strs(chosen)) }
    }

    // ---------------------------------------------------------------------------------------------------------------- R11
    private fun kickJson(d: KickDecision): JsonElement = when (d) {
        is KickDecision.Kick -> buildJsonObject { put("kind", JsonPrimitive(d.kind.name)); put("replace", JsonPrimitive(d.replace)) }
        else -> JsonNull
    }

    private fun r11(inp: JsonObject): JsonObject {
        val cfg = MeshConfig()
        fun bool(k: String) = inp[k]!!.jsonPrimitive.content.toBoolean()
        return when (inp.str("rule")) {
            "k1" -> buildJsonObject { put("kick", kickJson(KickPolicy.k1(inp.long("estTtftMs"), inp.long("elapsedMs"), bool("headersCommitted"), bool("alreadyReplaced"), cfg))) }
            "k2" -> buildJsonObject { put("kick", kickJson(KickPolicy.k2(bool("stream"), inp.long("tokens"), inp.long("decodeMs"), inp.long("estDec"), bool("headersCommitted"), bool("alreadyReplaced"), cfg))) }
            "k3" -> buildJsonObject { put("kick", kickJson(KickPolicy.k3(inp.long("tokens"), inp.long("decodeMs"), inp.long("estDec"), cfg))) }
            "backoff" -> {
                val kb = KickBook(cfg)
                val views = ArrayList<JsonElement>()
                for (e in inp.arr("events")) {
                    val o = e.jsonObject
                    when {
                        "kick" in o -> kb.kick("n1", KickKind.EVICTED_SLOW, o.obj("kick").long("at"))
                        "probeAnswered" in o -> kb.probeAnswered("n1")
                        "probeFailed" in o -> kb.probeFailed("n1", o.obj("probeFailed").long("at"))
                        "view" in o -> views += (kb.view("n1", o.obj("view").long("at"))?.let { v -> buildJsonObject { put("coolingUntil", JsonPrimitive(v.coolingUntilMonoMs)); put("halfOpen", JsonPrimitive(v.halfOpen)) } } ?: JsonNull)
                    }
                }
                buildJsonObject { put("views", JsonArray(views)); put("strikes", JsonPrimitive(kb.strikes("n1").toLong())) }
            }
            else -> error("rule")
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- R12
    private val cloudCandidate by lazy {
        val plan = (CloudAdapter.plan(W.cloud(keys = setOf("openrouter", "groq")), xyz.mdhv.asom.routing.RouteQuery("llama-3.3-70b", null, emptyList(), false), 1_790_000_000_000, xyz.mdhv.asom.contract.Policy.AUTO) as CloudTier.Plan)
        plan.candidates.first()
    }

    private fun planned(o: JsonObject): PlannedAttempt {
        val tier = Tier.valueOf(o.str("tier"))
        val total = o.strOrNull("totalMs")?.toLong()
        val node = o.strOrNull("nodeId")
        return PlannedAttempt(
            tier, node, if (tier == Tier.CLOUD) null else W.file(), if (tier == Tier.CLOUD) cloudCandidate else null, total?.let { Estimate.ZERO.copy(totalMs = it, outTokens = 1) },
            if (tier == Tier.CLOUD) null else ScoreBreakdown(total ?: 0, 0, 0, 0, 0, 0), o["usable"]!!.jsonPrimitive.content.toBoolean(), o["probe"]!!.jsonPrimitive.content.toBoolean(), "r",
            Freshness.FRESH, ClaimState.valueOf(o.str("claim")),
        )
    }

    private fun r12(inp: JsonObject): JsonObject {
        val plan = inp.arr("plan").map { planned(it.jsonObject) }
        val adv = (inp["advice"] as? JsonObject)?.let { a ->
            AdviceState(
                a.long("atMonoMs"), a.str("model"), a.strOrNull("text"), a.strOrNull("failure"),
                a.obj("observed").entries.associate { (k, v) -> k to v.jsonPrimitive.content.toLong() }, a.obj("kickAdvised").entries.associate { (k, v) -> k to v.jsonPrimitive.content.toLong() },
            )
        }
        val fallback = inp["fallback"]!!.jsonPrimitive.content.toBoolean()
        val q = W.query(model = "llama-3.3-70b", fallback = if (fallback) listOf("groq") else emptyList(), deadline = inp.long("deadlineMs"))
        val snap = W.snapshot(now = inp.long("nowMonoMs")).copy(advice = adv)
        val out = AdviceBounds.apply(MeshPlan(plan, emptyList(), CapDelta()), q, snap)
        val order = out.plan.attempts.map { a -> plan.indexOfFirst { it === a }.toLong() }
        val viol = AdviceBounds.violations(plan, out.plan.attempts, q, snap.config)
        assertEquals(emptySet(), viol, "advised order breaks ${viol} for ${inp}")
        assertTrue(out.code in AdviceCodes.ALL)
        return buildJsonObject {
            put("code", JsonPrimitive(out.code)); put("order", longs(order)); put("kicks", strs(out.kicks)); put("detail", JsonPrimitive(out.detail))
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- R13
    private fun r13(inp: JsonObject): JsonObject {
        val world = inp.obj("world")
        val q = S3World.query(world.obj("query"))
        val base = S3World.snapshot(world)
        val conf = base.config.copy(cloudConcurrency = inp.long("cloudConcurrency").toInt())
        val book = ReservationBook(conf)
        inp.arr("reservations").forEachIndexed { i, r -> r.jsonObject.let { book.reserve("x$i", it.str("node"), it.long("ms")) } }
        val snap = SnapshotBuilder.freeze(base.copy(config = conf), book, EngineOccupancy.IDLE, null, null)
        val plan = MeshRouter().plan(q, snap)
        // the cloud candidates the real v1 router gives are the ones the vector lists, in the same order (the frozen adapter)
        val wantCloud = inp.arr("cloud").map { it.jsonObject.let { c -> c.str("provider") + "/" + c.str("model") } }
        assertEquals(wantCloud, plan.attempts.filter { it.tier == Tier.CLOUD }.map { it.cloud!!.provider.id + "/" + it.cloud.modelId }, "the cloud tier of the vector is not what the v1 router plans")
        val queue = buildJsonObject { inp.arr("cloud").forEach { c -> val p = c.jsonObject.str("provider"); put(p, JsonPrimitive(book.cloudQueueMs(p, snap.nowMonoMs))) } }
        return buildJsonObject { put("order", strs(plan.attempts.map { it.id() })); put("cloudQueue", queue) }
    }

    // ---------------------------------------------------------------------------------------------------------------- R14
    private fun r14(inp: JsonObject): JsonObject {
        val book = ReservationBook()
        if (inp.str("kind") == "split") {
            val s = MeshScheduler(book, { 0 })
            val chunks = s.split(inp.str("prefix"), inp.long("totalWorkMs"))
            return buildJsonObject { put("chunks", buildJsonArray { chunks.forEach { c -> add(buildJsonObject { put("id", JsonPrimitive(c.id)); put("workMs", JsonPrimitive(c.workMs)) }) } }) }
        }
        inp["reservedBefore"]?.jsonArray?.forEachIndexed { i, r -> r.jsonObject.let { book.reserve("pre$i", it.str("node"), it.long("ms")) } }
        val s = MeshScheduler(book, { inp["interactiveQueued"]?.jsonPrimitive?.content?.toInt() ?: 0 })
        val nodes = inp.arr("nodes").map { it.jsonObject.let { n -> SchedNode(n.str("id"), n.long("speedPermille")) } }
        val chunks = inp.arr("chunks").map { it.jsonObject.let { c -> Chunk(c.str("id"), c.long("workMs")) } }
        val out = s.plan(chunks, nodes, 0, WorkPriority.valueOf(inp.str("priority")))
        return buildJsonObject {
            put("assignments", if (out == null) JsonNull else buildJsonArray { out.forEach { a -> add(buildJsonObject { put("chunk", JsonPrimitive(a.chunkId)); put("node", JsonPrimitive(a.nodeId)); put("estMs", JsonPrimitive(a.estMs)); put("startAfterMs", JsonPrimitive(a.startAfterMs)) }) } })
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- R15
    private fun r15(inp: JsonObject): JsonObject {
        val world = inp.obj("world")
        val q = S3World.query(world.obj("query"))
        val base = S3World.snapshot(world)
        val cfg = base.config.copy(tieBandPermille = inp.long("tieBandPermille"), tieBandFloorMs = inp.long("tieBandFloorMs"))
        val pins = inp.arr("requesters").map { it.jsonPrimitive.content }
        val orders = pins.map { pin -> MeshRouter().plan(q, base.copy(config = cfg, requesterTieKey = TieBreak.keyFor(pin))).attempts.map { it.id() } }
        // never across reach classes: the reach classes of the order are non-decreasing wherever the tie-break may act, and the plan holds the same set of candidates
        val plain = MeshRouter().plan(q, base.copy(config = cfg)).attempts.map { it.id() }
        val full = MeshRouter().plan(q, base.copy(config = cfg.copy(maxAttempts = 100, maxPeerAttempts = 100))).attempts.map { it.id() }.toSet()
        for (o in orders) {
            assertEquals(o.size, o.toSet().size, "a candidate appears twice")
            assertTrue(o.toSet().all { it in full }, "the tie-break invented a candidate")
            if (full.count { it.startsWith("PEER") } <= 3) assertEquals(plain.toSet(), o.toSet(), "the tie-break changed the set of candidates")
            assertEquals(plain.map { it.substringBefore(':') }, o.map { it.substringBefore(':') }, "the tie-break moved a candidate across a reach class")
        }
        return buildJsonObject {
            put("orders", buildJsonArray { orders.forEach { add(strs(it)) } })
            put("keys", strs(pins.map { TieBreak.keyFor(it) }))
            put("topsDiffer", JsonPrimitive(orders.size > 1 && orders[0][0] != orders[1][0]))
        }
    }

    @Test fun `R10 reservations and earliest estimated finish`() = runFamily("R10", "R10-reservations-eef.json", 30, ::r10)

    @Test fun `R11 kick rules and back-off`() = runFamily("R11", "R11-kick.json", 20, ::r11)

    @Test fun `R12 advice bounds`() = runFamily("R12", "R12-advice-bounds.json", 45, ::r12)

    @Test fun `R13 cloud spill`() = runFamily("R13", "R13-cloud-spill.json", 20, ::r13)

    @Test fun `R14 scheduler`() = runFamily("R14", "R14-scheduler.json", 15, ::r14)

    @Test fun `R15 per-requester tie-break`() = runFamily("R15", "R15-tiebreak.json", 20, ::r15)
}
