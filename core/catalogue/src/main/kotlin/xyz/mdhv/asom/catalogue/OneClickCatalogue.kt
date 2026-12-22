package xyz.mdhv.asom.catalogue

import java.net.URI

/** A model rejected from one-click, with every reason. Parse never fails on these. */
data class Rejected(val id: String, val reasons: List<String>)

/** One row of the one-click list. */
data class OneClickItem(val entry: ModelEntry, val fit: Fit, val isStarter: Boolean)

/** Host allow-list matching: a leading `*.` means a (proper) suffix match. */
object HostPattern {
    fun matches(host: String, patterns: List<String>): Boolean {
        val h = host.lowercase()
        return patterns.any { p ->
            val pat = p.lowercase()
            if (pat.startsWith("*.")) h.endsWith(pat.substring(1)) && h.length > pat.length - 1 else h == pat
        }
    }
}

/**
 * One-click validation, listing and starter selection (S2).
 *
 * Candidates are all models with at least one file. A candidate that violates any one-click
 * rule goes to [Result.rejected] with reasons and is never listed.
 */
object OneClickCatalogue {
    val ALLOWED_LICENCES: Set<String> = setOf("Apache-2.0", "MIT")
    const val ALLOWED_HOST = "huggingface.co"
    private val HEX40 = Regex("^[0-9a-f]{40}$")
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    data class Result(val valid: List<ModelEntry>, val rejected: List<Rejected>)

    fun validate(catalogue: Catalogue): Result {
        val valid = mutableListOf<ModelEntry>()
        val rejected = mutableListOf<Rejected>()
        for (m in catalogue.models) {
            if (m.files.isEmpty()) continue
            val reasons = reasonsFor(m)
            if (reasons.isEmpty()) valid += m else rejected += Rejected(m.id, reasons)
        }
        return Result(valid, rejected)
    }

    fun reasonsFor(m: ModelEntry): List<String> {
        val r = mutableListOf<String>()
        if (!m.ciOnly && m.licence !in ALLOWED_LICENCES) {
            r += "licence '${m.licence}' is not in the one-click allow-list $ALLOWED_LICENCES"
        }
        val f = m.files.firstOrNull() ?: return listOf("no files")
        val rev = f.revision
        if (rev == null || !HEX40.matches(rev)) r += "revision must be 40 lowercase hex"
        val uri = try { URI(f.url) } catch (e: Exception) { null }
        if (uri == null || uri.scheme != "https") {
            r += "url must be https"
        } else if (!uri.host.equals(ALLOWED_HOST, ignoreCase = true)) {
            r += "url host '${uri.host}' must be $ALLOWED_HOST"
        }
        if (uri != null && (rev == null || !uri.path.orEmpty().contains("/resolve/$rev/"))) {
            r += "url must contain /resolve/<revision>/ equal to files[0].revision (never /main/)"
        }
        if (!HEX64.matches(f.sha256)) r += "sha256 must be 64 lowercase hex"
        if (f.bytes <= 0) r += "bytes must be > 0"
        if (f.format != "gguf") r += "format must be gguf"
        if (f.hosts.isEmpty()) r += "hosts must be non-empty"
        val kv = f.kvBytesPerToken
        if (kv == null) {
            r += "kvBytesPerToken missing"
        } else {
            val expected = RamRule.roundUpToMiB(RamRule.need(f.bytes, kv, RamRule.CATALOGUE_NCTX))
            if (m.minRamBytes != expected) {
                r += "minRamBytes ${m.minRamBytes} != RamRule at nCtx ${RamRule.CATALOGUE_NCTX} rounded up to MiB ($expected)"
            }
        }
        return r
    }

    /**
     * Lists valid, one-click entries sorted by `oneClick.order`, each with its fit on [profile].
     * Entries that do not fit are included (fit.ok == false, with reasons) so a UI can grey them out.
     * CI-only entries appear only with [includeCiOnly].
     */
    fun list(catalogue: Catalogue, profile: DeviceProfile, includeCiOnly: Boolean = false): List<OneClickItem> {
        val entries = validate(catalogue).valid
            .filter { it.oneClick != null && (includeCiOnly || !it.ciOnly) }
            .sortedWith(compareBy<ModelEntry> { it.oneClick!!.order }.thenBy { it.id })
        val fits = entries.associateWith { ModelFit.evaluate(it, profile) }
        val starter = pickStarter(entries.filter { fits.getValue(it).ok && !it.ciOnly }, profile)
        return entries.map { OneClickItem(it, fits.getValue(it), it == starter) }
    }

    /**
     * Starter: among fitting entries with a matching `starterFor`, the most specific match
     * (class < class:os < class:os-arch), ties by order; else the first fitting entry.
     */
    private fun pickStarter(fitting: List<ModelEntry>, profile: DeviceProfile): ModelEntry? {
        var best: ModelEntry? = null
        var bestSpec = 0
        for (e in fitting) {
            val spec = e.oneClick!!.starterFor.maxOfOrNull { specificity(it, profile) } ?: 0
            if (spec > bestSpec) {
                best = e
                bestSpec = spec
            }
        }
        return best ?: fitting.firstOrNull()
    }

    private val KNOWN_OS = setOf(
        "android", "wearos", "ios", "ipados", "watchos", "macos", "windows", "linux", "ubuntu-touch",
    )
    private val KNOWN_ARCH_SUFFIXES = listOf("-x86_64", "-aarch64")

    /**
     * 0 = no match, 1 = class, 2 = class:os, 3 = class:os-arch.
     * The part after ':' is parsed against the known os ids (some contain a dash, e.g. ubuntu-touch),
     * then against a known arch suffix; it is never split on the first dash.
     */
    fun specificity(rule: String, profile: DeviceProfile): Int {
        val parts = rule.split(':', limit = 2)
        if (parts[0] != profile.deviceClass) return 0
        if (parts.size == 1) return 1
        val osArch = parts[1]
        if (osArch in KNOWN_OS) return if (osArch == profile.os) 2 else 0
        for (suffix in KNOWN_ARCH_SUFFIXES) {
            if (osArch.endsWith(suffix)) {
                val os = osArch.removeSuffix(suffix)
                return if (os == profile.os && suffix.substring(1) == profile.arch) 3 else 0
            }
        }
        return 0
    }
}
