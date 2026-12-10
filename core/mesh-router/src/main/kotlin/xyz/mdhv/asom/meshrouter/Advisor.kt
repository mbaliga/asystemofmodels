package xyz.mdhv.asom.meshrouter

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink

/**
 * The port for the advisor's engine: a [LocalEngine] instance DISTINCT from the serving engine (S3_PLAN 4.5). The advisor never queues on the serving engine and never
 * causes an evict/reload of the served model. [engine] is null when no dedicated instance could be built within the RAM guard: the advisor is then off.
 */
interface AdvisorEngine {
    fun engine(): LocalEngine?

    companion object {
        /** No advisor engine: advice is off and its code is `unavailable`. */
        val NONE = object : AdvisorEngine {
            override fun engine(): LocalEngine? = null
        }

        /**
         * A dedicated advisor engine. [factory] builds a new instance and is called only when [ramGuardAllows] is true; an instance that IS the [serving] engine (identity) is
         * refused, so the advisor can never share the serving engine's queue or its one-model LRU.
         */
        fun dedicated(serving: LocalEngine, ramGuardAllows: () -> Boolean, factory: () -> LocalEngine?): AdvisorEngine {
            val built: LocalEngine? = if (ramGuardAllows()) factory()?.takeIf { it !== serving } else null
            return object : AdvisorEngine {
                override fun engine(): LocalEngine? = built
            }
        }
    }
}

/** One candidate as the advisor sees it: a letter, a reach class and BANDED numbers only. No prompt text, no app identity, no alias, no node id. */
data class AdvisorCandidate(val letter: Char, val reach: Int, val finishBand: String, val queueBand: String, val observedBand: String)

data class AdvisorInput(val model: String, val candidates: List<AdvisorCandidate>)

sealed interface AdvisorReply {
    data class Text(val text: String) : AdvisorReply

    data object Timeout : AdvisorReply

    data object Unavailable : AdvisorReply
}

fun interface Advisor {
    suspend fun advise(input: AdvisorInput): AdvisorReply
}

/** The banded numbers of the fixed template. */
object Bands {
    private val MS = listOf(500L, 1_000, 2_000, 5_000, 10_000, 20_000, 30_000, 60_000, 120_000, 600_000)

    /** The smallest band edge `>= ms` ("<=1s"), or ">600s". */
    fun ms(ms: Long): String {
        val e = MS.firstOrNull { ms <= it } ?: return ">600s"
        return if (e < 1_000) "<=0.5s" else "<=${e / 1_000}s"
    }

    /** Tenths: permille rounded down to a multiple of 100, "0".."10" tenths, or "?" when there is no observation. */
    fun ratio(permille: Long?): String = if (permille == null) "?" else "${(permille.coerceIn(0, 1_000) / 100)}/10"
}

/** When the advisor is asked (S3_PLAN 4.5): the top two sovereign candidates are within the window, at most once per 30 s; or the observed/claimed ratio of the top is below 60%. */
object AdviceTrigger {
    fun shouldAsk(plan: MeshPlan, nowMonoMs: Long, lastAskMonoMs: Long?, observedPermille: Map<String, Long>, cfg: MeshConfig): Boolean {
        if (lastAskMonoMs != null && nowMonoMs - lastAskMonoMs < cfg.advisorMinIntervalMs) return false
        val sov = plan.attempts.filter { it.tier != Tier.CLOUD && it.usable && it.estimate != null }
        if (sov.size < 2) return false
        val a = sov[0].estimate!!.totalMs
        val b = sov[1].estimate!!.totalMs
        val near = Sat.mul(b, 1_000) <= Sat.mul(a, cfg.adviceSlackPermille)
        val top = sov[0].nodeId
        val low = top != null && (observedPermille[top] ?: Long.MAX_VALUE) < cfg.advisorObservedPermille
        return near || low
    }

    /** Builds the advisor's input from the first [8] attempts of the plan. */
    fun inputOf(plan: MeshPlan, model: String, observedPermille: Map<String, Long>): AdvisorInput =
        AdvisorInput(
            model,
            plan.attempts.take(8).mapIndexed { i, a ->
                AdvisorCandidate(
                    AdviceBounds.letter(i), reachClass(a), a.estimate?.let { Bands.ms(it.totalMs) } ?: "?", a.estimate?.let { Bands.ms(it.queueMs) } ?: "?",
                    Bands.ratio(a.nodeId?.let { observedPermille[it] }),
                )
            },
        )
}

/**
 * The advisor on a small local model, on its OWN engine instance. Fixed template with letters A-H and banded numbers only; temperature 0, max_tokens 24; its reply must
 * match [AdviceBounds.REPLY] or the router rejects it. Its runs are ledgered as `egress=local`, `callerPkg = "asom:advisor"`.
 */
class LocalModelAdvisor(
    private val advisorEngine: AdvisorEngine,
    private val modelId: String,
    private val ledger: MeshLedgerSink,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = 2_000,
) : Advisor {
    override suspend fun advise(input: AdvisorInput): AdvisorReply {
        val engine = advisorEngine.engine() ?: return AdvisorReply.Unavailable
        val t0 = clockMs()
        val reply: JsonObject? = withTimeoutOrNull(timeoutMs) { engine.chatCompletion(request(input)) }
        val text = reply?.let { contentOf(it) }
        val status = if (reply == null) 408 else 200
        // The advisor's run is a local run like any other: one row, no content, egress local.
        ledger.append(
            RouteRecord(
                ts = clockMs(), callerPkg = CALLER, requestedModel = modelId, servedProvider = "local", servedModel = modelId, egress = Egress.LOCAL,
                costBasis = CostBasis.NONE, latencyMs = clockMs() - t0, status = status,
            ),
        )
        return if (text == null) AdvisorReply.Timeout else AdvisorReply.Text(text.trim())
    }

    private fun contentOf(r: JsonObject): String? = try {
        r["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.contentOrNull
    } catch (_: Exception) {
        null
    }

    fun request(input: AdvisorInput): JsonObject = buildJsonObject {
        put("model", modelId)
        put("temperature", 0)
        put("max_tokens", 24)
        put(
            "messages",
            JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", template(input)) })),
        )
    }

    companion object {
        const val CALLER = "asom:advisor"

        /** The fixed template: the same words every time, only letters, reach classes and banded numbers vary. */
        fun template(input: AdvisorInput): String = buildString {
            append("Rank the candidates for the next request. Reach: 0 local, 1 peer, 2 cloud. Numbers are bands.\n")
            for (c in input.candidates) append(c.letter).append(" reach=").append(c.reach).append(" finish=").append(c.finishBand).append(" queue=").append(c.queueBand).append(" seen=").append(c.observedBand).append('\n')
            append("Reply exactly: PREFER <letters separated by commas> [KICK <letters or NONE>]\n")
        }
    }
}

/** A scripted advisor for tests: returns whatever it was given. */
class FixedAdvisor(private val reply: AdvisorReply) : Advisor {
    override suspend fun advise(input: AdvisorInput): AdvisorReply = reply
}

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
