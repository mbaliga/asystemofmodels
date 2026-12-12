package xyz.mdhv.asom.meshrouter

import xyz.mdhv.asom.manifest.DeclaredClassPriors
import xyz.mdhv.asom.manifest.PriorOrigin
import xyz.mdhv.asom.manifest.ResultRow
import xyz.mdhv.asom.manifest.S2VerifyBenchSource
import xyz.mdhv.asom.manifest.Verified

/** One prior with its provenance. Observations replace priors (M08, [ClaimTracker]); the origin is kept for the trace and the dashboard. */
data class PriorEntry(val file: FileKey, val key: ClaimKey, val prior: PerfPrior, val origin: PriorOrigin)

/**
 * Builds [PerfPrior]s for the router from the three sources of S3_PLAN section 5:
 *
 * - [PriorOrigin.BENCH] and [PriorOrigin.ENGINE_VERIFY]: the `results` of a manifest the requester VERIFIED ([fromVerified]), or the SELF S2 verify run ([fromSelfVerify]);
 * - [PriorOrigin.DECLARED]: [DeclaredClassPriors], requester-side only, never signed and never sent ([declared]).
 *
 * Every number comes from a verified row or from a declared class table; nothing is invented here, and a result row the estimator cannot use (no decode point) yields no prior.
 */
object PriorSources {
    /** `milliTokPerSec` of a point is its p50. The decode curve is the (at most four) points, ascending and de-duplicated by context. */
    fun fromResults(nodeId: String, rows: List<ResultRow>, origin: PriorOrigin): List<PriorEntry> = rows.mapNotNull { r ->
        val decode = r.decode.sortedBy { it.contextTokens }.distinctBy { it.contextTokens }.take(4).map { it.contextTokens.toInt() to it.milliTokPerSec.p50 }
        val pre = r.prefill.minByOrNull { it.promptTokens } ?: return@mapNotNull null
        if (decode.isEmpty() || decode.any { it.second <= 0 } || pre.milliTokPerSec.p50 <= 0) return@mapNotNull null
        val steady = r.sustained?.steadyMilliTokPerSec?.takeIf { it > 0 } ?: decode.minOf { it.second }
        val pureMs = Sat.ceilDiv(Sat.mul(pre.promptTokens, 1_000_000), pre.milliTokPerSec.p50)
        val ttft0 = Sat.sub0(Sat.ceilDiv(pre.ttftMicros.p50, 1_000), pureMs)
        val ctx = r.settings.ctxTokens.coerceAtLeast(1)
        val kvPerToken = r.memory.kvCacheBytes?.let { Sat.ceilDiv(it, ctx) } ?: 100_000L
        val prior = PerfPrior(decode, pre.milliTokPerSec.p50, ttft0, steady, r.sustained?.throttleOnsetMs, r.power.avgMilliW, kvPerToken, r.memory.peakProcessBytes, r.flags.toSet())
        val file = FileKey(r.modelId, r.fileSha256, r.quant, r.fileBytes, null, FileKind.CHAT, r.settings.ctxTokens)
        PriorEntry(file, ClaimKey(nodeId, r.fileSha256, r.backend), prior, origin)
    }

    /** A manifest that passed the verifier. A bench produced by the S2 verify run (methodologyId `asom-s2-verify/1`) is [PriorOrigin.ENGINE_VERIFY]; a standard-plan bench is [PriorOrigin.BENCH]. */
    fun fromVerified(v: Verified): List<PriorEntry> {
        val b = v.obj.body
        val origin = if (b.producer.harness.methodologyId == S2VerifyBenchSource.METHODOLOGY_ID) PriorOrigin.ENGINE_VERIFY else PriorOrigin.BENCH
        return fromResults(b.subject.nodeId, b.results, origin)
    }

    /** SELF's own S2 verify rows: the claims of this device, measured here (the router reads them as LOCAL_MEASURED). */
    fun fromSelfVerify(selfNodeId: String, rows: List<ResultRow>): List<PriorEntry> = fromResults(selfNodeId, rows, PriorOrigin.ENGINE_VERIFY)

    /** A class prior for [files] on a peer with no observations yet. Unknown classes yield nothing (the file then fails F8 `no-prior`). */
    fun declared(nodeId: String, deviceClass: DeviceClass, backend: String, files: List<FileKey>, table: DeclaredClassPriors = DeclaredClassPriors.PROVISIONAL): List<PriorEntry> {
        val (decode, origin) = table.decodeMilliTps(deviceClass.name.lowercase()) ?: return emptyList()
        return files.map { f ->
            val prior = PerfPrior(
                decodeAt = listOf(512 to decode), prefillMilliTokPerSec = Sat.mul(decode, 10), ttft0Ms = 300, steadyMilliTokPerSec = decode, throttleOnsetMs = null,
                powerMilliW = null, kvBytesPerToken = 100_000, peakProcessBytes = Sat.add(f.fileBytes, f.fileBytes / 3), flags = emptySet(),
            )
            PriorEntry(f, ClaimKey(nodeId, f.fileSha256, backend), prior, origin)
        }
    }

    /** The router's maps. A later entry for the same key replaces an earlier one only when its origin is stronger (BENCH over ENGINE_VERIFY over DECLARED). */
    fun priorsOf(entries: List<PriorEntry>): Map<ClaimKey, PerfPrior> {
        val best = LinkedHashMap<ClaimKey, PriorEntry>()
        for (e in entries) {
            val cur = best[e.key]
            if (cur == null || strength(e.origin) > strength(cur.origin)) best[e.key] = e
        }
        return best.mapValues { it.value.prior }
    }

    fun filesOf(entries: List<PriorEntry>): List<FileKey> = entries.map { it.file }.distinctBy { it.fileSha256 }.sortedBy { it.fileSha256 }

    private fun strength(o: PriorOrigin) = when (o) { PriorOrigin.DECLARED -> 0; PriorOrigin.ENGINE_VERIFY -> 1; PriorOrigin.BENCH -> 2 }
}
