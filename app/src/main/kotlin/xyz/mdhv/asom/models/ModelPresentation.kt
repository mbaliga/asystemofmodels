package xyz.mdhv.asom.models

import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.inference.conformance.CheckResult
import xyz.mdhv.asom.inference.conformance.CheckStatus

/**
 * Everything the Models, consent and Load and verify screens say, as plain functions so that the wording is
 * unit-tested and the screens stay token-only layout (the Hyle literal guard covers the screen files).
 */
object ModelPresentation {

    /** The consent sheet names every host a download may touch. Hugging Face serves the bytes from its CDN after a redirect. */
    const val HOSTS_LINE = "huggingface.co and its download CDN *.hf.co, e.g. us.aws.cdn.hf.co"

    const val THIRD_PARTY = "third-party build"

    fun publisherLabel(publisher: String?): String = when (publisher) {
        "model-author" -> "model author"
        "llama.cpp-org" -> "llama.cpp project"
        "third-party-quantiser" -> THIRD_PARTY
        null -> "unknown publisher"
        else -> publisher
    }

    /** `hashed`: computed by the asom project and compiled in. Anything else: only Hugging Face's own report backs the hash. */
    fun checksumSource(shaSource: String?): String =
        if (shaSource == "hashed") "verified by asom project" else "HF-reported"

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024.0 && i < units.size - 1) {
            v /= 1024.0
            i++
        }
        return if (i == 0) "$bytes B" else "%.1f %s".format(java.util.Locale.US, v, units[i])
    }

    /** One line for the card: `fits` or the first reason it does not, with the numbers behind it. */
    fun fitLine(item: OneClickItem): String {
        val need = item.fit.needBytes?.let { " (needs ${formatBytes(it)} RAM)" }.orEmpty()
        return if (item.fit.ok) "fits this device$need" else "does not fit: ${item.fit.reasons.firstOrNull().orEmpty()}"
    }

    /** What the consent sheet shows, in order. `Download` is offered only when [canDownload]. */
    data class Consent(
        val modelId: String,
        val bytes: String,
        val licence: String,
        val publisher: String,
        val hosts: String,
        val checksum: String,
        val wifiOnly: Boolean,
        val freeStorage: String,
        val needStorage: String,
        val ramNeed: String,
        val ramTotal: String,
        val canDownload: Boolean,
    )

    fun consent(item: OneClickItem, profile: DeviceProfile, wifiOnly: Boolean): Consent {
        val file = item.entry.files.first()
        return Consent(
            modelId = item.entry.id,
            bytes = formatBytes(file.bytes),
            licence = item.entry.licence ?: "no licence recorded (CI-only test model)",
            publisher = publisherLabel(item.entry.publisher),
            hosts = HOSTS_LINE,
            checksum = checksumSource(file.shaSource),
            wifiOnly = wifiOnly,
            freeStorage = formatBytes(profile.freeStorageBytes),
            needStorage = formatBytes(file.bytes),
            ramNeed = item.fit.needBytes?.let(::formatBytes) ?: "unknown",
            ramTotal = formatBytes(profile.totalRamBytes),
            canDownload = item.fit.ok,
        )
    }

    /** The checks "Load and verify" shows: C1-C3 and C7, plus C6 for an instruction-tuned model; any FAIL is always shown. */
    fun verifyChecks(results: List<CheckResult>, instruct: Boolean): List<CheckResult> {
        val shown = mutableSetOf("C1", "C2", "C3", "C7")
        if (instruct) shown += "C6"
        return results.filter { it.id in shown || it.status == CheckStatus.FAIL }
    }

    fun verifyPassed(results: List<CheckResult>, instruct: Boolean): Boolean {
        val mine = verifyChecks(results, instruct)
        return mine.isNotEmpty() && mine.all { it.status == CheckStatus.PASS }
    }

    fun checkLabel(r: CheckResult): String = "${r.id} ${r.status.name.lowercase()}: ${r.detail}"

    /** Evidence label: an emulator result is never device evidence. */
    fun evidenceLabel(emulator: Boolean): String = if (emulator) "EMULATOR EVIDENCE" else "device run"
}
