package xyz.mdhv.asom.catalogue

/**
 * THE one RAM rule (S2). Used by device-fit ([ModelFit]), by the catalogue
 * `minRamBytes` validation ([OneClickCatalogue]) and by every engine RAM guard
 * (engine-jvm imports this function; the Swift twin mirrors it).
 *
 * need = weights bytes + nCtx * kvBytesPerToken (f16 KV cache) + 300 MiB runtime overhead.
 */
object RamRule {
    const val MIB: Long = 1L shl 20
    const val OVERHEAD_BYTES: Long = 300 * MIB

    /** The nCtx at which the catalogue `minRamBytes` is stated (also the engine default). */
    const val CATALOGUE_NCTX: Int = 2048

    /** Free storage margin required on top of the file size (see [ModelFit]). */
    const val STORAGE_MARGIN_BYTES: Long = 64 * MIB

    fun need(bytes: Long, kvBytesPerToken: Long, nCtx: Int): Long =
        bytes + nCtx.toLong() * kvBytesPerToken + OVERHEAD_BYTES

    /** Context length used by fit and the engine guard: 1024 for watch, 2048 for every other class. */
    fun classNCtx(deviceClass: String): Int = if (deviceClass == "watch") 1024 else 2048

    fun roundUpToMiB(value: Long): Long = (value + MIB - 1) / MIB * MIB

    /** Fraction of total RAM a model may use, in permille (OD-S2-4 assumption). */
    fun permille(deviceClass: String): Int = when (deviceClass) {
        "watch" -> 600
        "phone", "tablet" -> 700
        else -> 750
    }
}
