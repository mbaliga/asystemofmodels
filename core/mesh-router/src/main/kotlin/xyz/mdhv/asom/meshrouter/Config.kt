package xyz.mdhv.asom.meshrouter

import xyz.mdhv.asom.contract.Policy
import xyz.mdhv.asom.mesh.ledger.PeerPath

/** Bytes per token of one file's tokenizer (LAB_SPEC 5: the class defaults 4000 and 8000 are PROVISIONAL [A37]). */
data class Bpt(val bptPermille: Long, val bptCapPermille: Long)

/**
 * A ceiling on a claimed rate, in milliTok/s. NO value is defined by the spec (R3-CLOSURE-5 (1)): the maps below are empty by default, so the
 * `capRef` term is absent unless a caller supplies it. Nothing here is invented.
 */
data class RateCeiling(val prefillMilliTokPerSec: Long, val decodeMilliTokPerSec: Long, val steadyMilliTokPerSec: Long)

data class CeilingKey(val modelId: String, val backend: String, val deviceClass: DeviceClass)

/**
 * Every value is PROVISIONAL [RA12]: the laws of LAB_SPEC 6.8 are normative, the numbers are not. The tables are the ones of LAB_SPEC 6.4.
 */
data class MeshConfig(
    val defaultPolicy: Policy = Policy.AUTO,
    val peerBiasMs: Long = 1_000,
    val msPerBatteryPermille: Long = 2_000,
    val heatPermilleUserActive: Long = 500,
    val heatPermille: Long = 250,
    val stalePermille: Long = 250,
    val expiredPermille: Long = 500,
    val minDecodeMilliTokPerSec: Long = 4_000,
    val maxTtftMs: Long = 20_000,
    val defaultDeadlineMs: Long = 120_000,
    val handshakeExtraMs: Long = 40,
    val loadBytesPerMs: Map<DeviceClass, Long> = mapOf(
        DeviceClass.PHONE to 500_000, DeviceClass.TABLET to 500_000, DeviceClass.HANDHELD to 1_000_000,
        DeviceClass.SBC to 1_000_000, DeviceClass.LAPTOP to 2_000_000, DeviceClass.DESKTOP to 2_000_000,
    ),
    val pathKbps: Map<PeerPath, Long> = mapOf(PeerPath.LAN to 100_000, PeerPath.OVERLAY to 20_000),
    val powerMilliW: Map<DeviceClass, Long> = mapOf(
        DeviceClass.PHONE to 5_000, DeviceClass.TABLET to 7_000, DeviceClass.HANDHELD to 15_000,
        DeviceClass.LAPTOP to 30_000, DeviceClass.DESKTOP to 150_000, DeviceClass.SBC to 8_000,
    ),
    val queueBucketMs: List<Long> = listOf(0, 10_000, 30_000),
    val quantPenaltyMs: Map<String, Long> = mapOf(
        "F16" to 0, "BF16" to 0, "Q8_0" to 0, "Q6_K" to 200, "Q5_K_M" to 400, "Q4_K_M" to 800, "Q4_0" to 1_000, "Q3_K_M" to 2_500, "Q2_K" to 5_000,
    ),
    val unknownQuantPenaltyMs: Long = 1_000,
    val msPerRankStep: Long = 5_000,
    val unrankedRankOffset: Int = 10,
    val autoRankFloor: Int? = null,
    val cloudDecodePriorMilliTokPerSec: Long = 50_000,
    val maxAttempts: Int = 6,
    val maxPeerAttempts: Int = 3,
    val offerTimeoutMs: Long = 2_000,
    val headTimeoutFloorMs: Long = 5_000,
    val defaultBpt: Bpt = Bpt(4_000, 8_000),
    val bptByFile: Map<String, Bpt> = emptyMap(),
    val classCeilings: Map<CeilingKey, RateCeiling> = emptyMap(),
    /** Only entries the requester verified as signed by the compiled-in reference key (RT-12 fails closed); the router never verifies a signature. */
    val signedReferenceP90: Map<CeilingKey, RateCeiling> = emptyMap(),
    val outTokensDefault: Long = 256,
    val outTokensMax: Long = 32_768,
    val memorySlackBytes: Long = 268_435_456,
    val cloudEwmaRoundsUp: Boolean = true,
    /** PROVISIONAL (ERR-FX4-RT-4): the design capacity charged to THIS device on battery when it did not supply one. Small on purpose: an unknown battery is never cheaper than a known one. */
    val unknownSelfDesignMilliWh: Long = 10_000,
    /** PROVISIONAL (ERR-FX4-RT-2): a peer is sent an offer-only probe at most once per interval. */
    val probeIntervalMs: Long = 30_000,
    // ---- S3 load balancing (S3_PLAN 4.1 to 4.5). Every value is PROVISIONAL (D43, OD-S3-9). ----
    /** 4.2: candidates whose estimated finish is within `max(tieBandFloorMs, best * tieBandPermille / 1000)` of the best are ordered by the requester's tie key. Needs a tie key in the snapshot; 0 disables. */
    val tieBandPermille: Long = 100,
    val tieBandFloorMs: Long = 500,
    /** 4.1: the residue of a lost outcome decays to 0 over this time. */
    val coolDownMs: Long = 30_000,
    /** 4.1: a cloud provider takes this many concurrent attempts before its E3 grows. */
    val cloudConcurrency: Int = 4,
    /** 4.3: `auto` treats a sovereign candidate whose estimated finish exceeds the class deadline as unusable. */
    val interactiveDeadlineMs: Long = 60_000,
    val batchDeadlineMs: Long = 600_000,
    /** SELF queue per waiting or running request when the engine gives no estimate of its own (PROVISIONAL). */
    val selfQueueItemMs: Long = 10_000,
    /** 4.4 kick policy. */
    val kickTtftMultiplier: Long = 2,
    val kickTtftFloorMs: Long = 8_000,
    val kickSlowPermille: Long = 400,
    val kickMinTokens: Long = 32,
    val kickBackoffMs: Long = 300_000,
    val kickBackoffCapMs: Long = 3_600_000,
    /** 4.5 advice. */
    val adviceTtlMs: Long = 60_000,
    val adviceSlackPermille: Long = 1_250,
    val adviceKickObservationWindowMs: Long = 600_000,
    val adviceKickPerPeerIntervalMs: Long = 300_000,
    val advisorMinIntervalMs: Long = 30_000,
    val advisorObservedPermille: Long = 600,
) {
    /** 4.3: interactive 60 000 ms, batch 600 000 ms. */
    fun deadlineFor(batch: Boolean): Long = if (batch) batchDeadlineMs else interactiveDeadlineMs

    fun bpt(fileSha256: String): Bpt = bptByFile[fileSha256] ?: defaultBpt

    fun quantPenalty(quant: String?): Long = if (quant == null) unknownQuantPenaltyMs else quantPenaltyMs[quant] ?: unknownQuantPenaltyMs

    fun loadRate(c: DeviceClass): Long = loadBytesPerMs.getValue(c)

    fun headTimeoutMs(ttftMs: Long): Long = maxOf(headTimeoutFloorMs, Sat.mul(2, ttftMs))
}
