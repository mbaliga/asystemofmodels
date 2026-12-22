package xyz.mdhv.asom.catalogue

/**
 * The compiled-in starter catalogue (OD-17): `fixtures/catalogue.starter.v1.json`, copied into
 * this module's resources at build time. Real, HEAD-checked values; the remote catalogue may only
 * ADD models later, never change a starter id.
 */
object StarterCatalogue {
    const val RESOURCE = "/xyz/mdhv/asom/catalogue/catalogue.starter.v1.json"

    fun rawBytes(): ByteArray =
        (StarterCatalogue::class.java.getResourceAsStream(RESOURCE)
            ?: error("compiled-in starter catalogue missing: $RESOURCE")).use { it.readBytes() }

    fun load(): Catalogue = CatalogueParser.parse(rawBytes().toString(Charsets.UTF_8))

    /** The compiled-in sha256 of a starter model, or null if [modelId] is not a starter. */
    fun pinnedSha256(modelId: String): String? = load().model(modelId)?.files?.firstOrNull()?.sha256

    /**
     * A downloaded file is accepted ONLY on the compiled-in sha256 for starter ids; for a
     * remote-only model the remote entry's own pin is used.
     */
    fun requirePinned(entry: ModelEntry): ModelEntry {
        val pin = pinnedSha256(entry.id) ?: return entry
        val sha = entry.files.firstOrNull()?.sha256
        require(sha == pin) { "catalogue entry '${entry.id}' disagrees with the compiled-in sha256" }
        return entry
    }
}

object CatalogueMerge {
    /** Adds the starter models to [base]. An id clash is an error (never silently overridden). */
    fun withStarter(base: Catalogue, starter: Catalogue): Catalogue {
        val clash = base.models.map { it.id }.toSet().intersect(starter.models.map { it.id }.toSet())
        if (clash.isNotEmpty()) throw CatalogueValidationException("model id clash with the compiled-in starter catalogue: $clash")
        return base.copy(models = base.models + starter.models)
    }
}
