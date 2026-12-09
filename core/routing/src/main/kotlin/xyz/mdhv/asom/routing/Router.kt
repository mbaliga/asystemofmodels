package xyz.mdhv.asom.routing

import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.Pricing
import xyz.mdhv.asom.catalogue.ProviderEntry
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.contract.Policy

/** Pure view of "does the user have a key stored for this provider" (vault-backed on device). */
fun interface KeyPresence {
    fun hasKey(providerId: String): Boolean
}

/** What the router parses from a request — nothing more (§5.9). */
data class RouteQuery(
    /** Raw `model` field: concrete id or virtual policy name (§5.5). */
    val model: String,
    /** `X-Asom-Policy` header, already parsed; overrides the default policy. */
    val policyHeader: Policy? = null,
    /** `X-Asom-Fallback` provider ids, in order; overrides ordering (§7). */
    val fallback: List<String> = emptyList(),
    /** `X-Asom-No-Train: true` → exclude providers with trainsOnData=true. */
    val noTrain: Boolean = false,
)

/** One attemptable (provider, model) pair, in policy order. */
data class Candidate(
    val provider: ProviderEntry,
    val modelId: String,
    /** S2: served by the on-device engine (no provider, no network). */
    val isLocal: Boolean = false,
) {
    val pricing: Pricing? get() = provider.pricing[modelId]

    companion object {
        /** Id used for the synthetic provider of a local candidate (ledger `servedProvider`). */
        const val LOCAL_PROVIDER_ID = "local"

        private val LOCAL_PROVIDER = ProviderEntry(
            id = LOCAL_PROVIDER_ID,
            displayName = "On-device engine",
            kind = xyz.mdhv.asom.catalogue.ProviderKind.OPENAI_COMPAT,
            baseUrl = "local:",
            auth = xyz.mdhv.asom.catalogue.AuthSpec("none"),
            trainsOnData = false,
            programmaticAllowed = true,
        )

        fun local(modelId: String): Candidate = Candidate(LOCAL_PROVIDER, modelId, isLocal = true)
    }
}

/**
 * Deterministic v1 router (brief §7): resolve → filter → order → (caller
 * attempts in order against the [CooldownRegistry]). No ML, no embeddings,
 * no NL parsing.
 *
 * Deterministic laws (also encoded in tests):
 *  - `cheapest`: blended price (in+out USD/MTok) ascending; unpriced last.
 *  - `fastest`: latency EWMA ascending; unmeasured providers after measured.
 *  - `best-reasoning`: catalogue model `rank` ascending (1 = best); unranked last.
 *  - `auto`: cheapest within the fastest latency band (EWMA ≤ [autoBandFactor] ×
 *    best known EWMA; unmeasured providers optimistically in-band); out-of-band
 *    candidates follow as fallbacks, cheapest first.
 *  - All orderings tie-break by provider id, then model id — total order.
 *  - `X-Asom-Fallback` replaces ordering AND restricts the candidate set to the
 *    listed providers, in the given order.
 */
class Router(
    private val catalogue: () -> Catalogue,
    private val keys: KeyPresence,
    private val latency: LatencyTracker,
    private val cooldowns: CooldownRegistry,
    private val defaultPolicy: Policy = Policy.AUTO,
    private val hasLocalEngine: Boolean = false,
    private val autoBandFactor: Double = 2.0,
    /** S2: ids of models installed in the local engine. Only consulted when [hasLocalEngine]. */
    private val localModels: () -> Set<String> = { emptySet() },
    /**
     * S2: the model a virtual `local-only` request resolves to: the single loaded model, else the first
     * installed by one-click order; null when nothing is installed.
     */
    private val localDefault: () -> String? = { localModels().firstOrNull() },
) {

    /**
     * Produces the ordered, non-cooling attempt list for a request.
     * @throws AsomException with a typed §5.6 code on every failure path.
     */
    fun plan(query: RouteQuery): List<Candidate> {
        val cat = catalogue()
        val virtualPolicy = Policy.fromWire(query.model)
        val policy = virtualPolicy ?: query.policyHeader ?: defaultPolicy

        // local-only: no engine -> 501 (unchanged); engine present -> a local candidate or MODEL_UNKNOWN.
        if (policy == Policy.LOCAL_ONLY) {
            if (!hasLocalEngine) {
                throw AsomException(
                    AsomErrorCode.LOCAL_ENGINE_ABSENT,
                    "no local engine present; 'local-only' cannot be served",
                )
            }
            val installed = localModels()
            val target = if (virtualPolicy != null) localDefault() else query.model.takeIf { it in installed }
            if (target == null || target !in installed) {
                throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "model not installed locally")
            }
            return listOf(Candidate.local(target))
        }

        // A concrete id that is installed locally and listed by no keyed provider is local under any policy.
        if (virtualPolicy == null && hasLocalEngine && query.model in localModels()) {
            val listedByKeyedProvider = cat.providers.any { keys.hasKey(it.id) && it.serves(query.model) }
            if (!listedByKeyedProvider) return listOf(Candidate.local(query.model))
        }

        // Resolve the model selector to raw (provider, model) pairs.
        val universe: List<Candidate> = if (virtualPolicy != null) {
            cat.providers.flatMap { p -> p.models.map { Candidate(p, it) } }
        } else {
            val serving = cat.providers.filter { it.serves(query.model) }
            if (serving.isEmpty()) {
                throw AsomException(
                    AsomErrorCode.MODEL_UNKNOWN,
                    "model '${query.model}' is not served by any catalogue provider",
                )
            }
            serving.map { Candidate(it, query.model) }
        }

        // Filter (§7): user key stored ∧ programmaticAllowed ∧ No-Train.
        val filtered = universe.filter { c ->
            c.provider.programmaticAllowed &&
                keys.hasKey(c.provider.id) &&
                !(query.noTrain && c.provider.trainsOnData)
        }
        if (filtered.isEmpty()) {
            throw AsomException(
                AsomErrorCode.NO_PROVIDER_KEY,
                "no usable provider for '${query.model}' " +
                    "(need: stored key, programmatic access${if (query.noTrain) ", no-train" else ""})",
            )
        }

        // X-Asom-Fallback restricts + orders; otherwise order by policy.
        val ordered = if (query.fallback.isNotEmpty()) {
            val byProvider = filtered.groupBy { it.provider.id }
            val restricted = query.fallback.flatMap { id ->
                byProvider[id].orEmpty().sortedWith(CHEAPEST_ORDER)
            }
            if (restricted.isEmpty()) {
                throw AsomException(
                    AsomErrorCode.NO_PROVIDER_KEY,
                    "no provider in X-Asom-Fallback list ${query.fallback} is usable for '${query.model}'",
                )
            }
            restricted
        } else {
            order(policy, filtered)
        }

        // Circuit breaker: skip cooling providers; all cooling = typed 503.
        // Distinct first: a provider id repeated in X-Asom-Fallback would
        // otherwise become two attempts on one provider, and each failure
        // increments its breaker streak — doubling the §7 backoff curve.
        val attemptable = ordered
            .distinctBy { it.provider.id to it.modelId }
            .filterNot { cooldowns.isCooling(it.provider.id) }
        if (attemptable.isEmpty()) {
            throw AsomException(
                AsomErrorCode.ALL_PROVIDERS_COOLING,
                "all candidate providers are cooling down; retry later",
            )
        }
        return attemptable
    }

    private fun order(policy: Policy, candidates: List<Candidate>): List<Candidate> = when (policy) {
        Policy.CHEAPEST -> candidates.sortedWith(CHEAPEST_ORDER)
        Policy.FASTEST -> candidates.sortedWith(fastestOrder())
        Policy.BEST_REASONING -> candidates.sortedWith(bestReasoningOrder(catalogue()))
        Policy.AUTO -> autoOrder(candidates)
        Policy.LOCAL_ONLY -> error("unreachable — handled in plan()")
    }

    private fun fastestOrder(): Comparator<Candidate> =
        compareBy<Candidate> { latency.ewma(it.provider.id) ?: Double.MAX_VALUE }
            .thenComparing(CHEAPEST_ORDER)

    private fun bestReasoningOrder(cat: Catalogue): Comparator<Candidate> =
        compareBy<Candidate> { cat.model(it.modelId)?.rank ?: Int.MAX_VALUE }
            .thenComparing(CHEAPEST_ORDER)

    /** `auto` = cheapest within the fastest latency band; out-of-band appended. */
    private fun autoOrder(candidates: List<Candidate>): List<Candidate> {
        val known = candidates.mapNotNull { latency.ewma(it.provider.id) }
        if (known.isEmpty()) return candidates.sortedWith(CHEAPEST_ORDER)
        val best = known.min()
        val (inBand, outOfBand) = candidates.partition {
            (latency.ewma(it.provider.id) ?: best) <= best * autoBandFactor
        }
        return inBand.sortedWith(CHEAPEST_ORDER) + outOfBand.sortedWith(CHEAPEST_ORDER)
    }

    companion object {
        /** Blended USD/MTok price; unpriced candidates sort last. */
        fun blendedPrice(c: Candidate): Double =
            c.pricing?.let { it.inPerMTok + it.outPerMTok } ?: Double.MAX_VALUE

        /** Total order: price asc, then provider id, then model id. */
        val CHEAPEST_ORDER: Comparator<Candidate> =
            compareBy<Candidate> { blendedPrice(it) }
                .thenBy { it.provider.id }
                .thenBy { it.modelId }
    }
}
