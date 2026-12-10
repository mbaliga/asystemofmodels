package xyz.mdhv.asom.loadgen

import java.io.PrintStream

/** The time the generator runs on. Tests replace it so that a ten minute profile runs in milliseconds. */
interface LoadClock {
    /** Wall clock, epoch milliseconds (the only clock that is comparable with a ledger row's `ts` on the same machine). */
    fun nowMs(): Long

    /** A monotonic clock for durations and for pacing. */
    fun monoMs(): Long

    fun sleepMs(ms: Long)

    object Real : LoadClock {
        override fun nowMs(): Long = System.currentTimeMillis()
        override fun monoMs(): Long = System.nanoTime() / 1_000_000
        override fun sleepMs(ms: Long) { if (ms > 0) Thread.sleep(ms) }
    }
}

/**
 * Everything the generator reads from the process and writes to it. This is the ONE source file of `:loadgen` that may name the process streams
 * (desktop/tools/check_law.py: LoadgenEnv.kt), exactly as NodeEnv.kt is for `:node-core`; every other file prints through [out] and [err].
 */
class LoadgenEnv(
    val vars: Map<String, String>,
    val out: PrintStream,
    val err: PrintStream,
    val clock: LoadClock = LoadClock.Real,
) {
    companion object {
        fun system(): LoadgenEnv = LoadgenEnv(System.getenv(), System.out, System.err)
    }
}
