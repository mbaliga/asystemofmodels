package xyz.mdhv.asom.catalogue

/** What the host reports about itself. [availableAppBytes] is the per-app memory limit when the platform exposes one. */
data class DeviceProfile(
    val deviceClass: String,
    val os: String,
    val arch: String,
    val totalRamBytes: Long,
    val freeStorageBytes: Long,
    val availableAppBytes: Long? = null,
)

data class Fit(
    val ok: Boolean,
    val reasons: List<String>,
    /** RAM need at the class nCtx, or null when it cannot be computed (no file / no kvBytesPerToken). */
    val needBytes: Long?,
)

object ModelFit {

    fun evaluate(model: ModelEntry, profile: DeviceProfile): Fit {
        val reasons = mutableListOf<String>()
        val file = model.files.firstOrNull()
        if (profile.deviceClass !in model.deviceClasses) {
            reasons += "device class '${profile.deviceClass}' is not supported by this model"
        }
        if (file == null) {
            reasons += "model has no downloadable file"
            return Fit(false, reasons, null)
        }
        val kv = file.kvBytesPerToken
        if (kv == null) {
            reasons += "kvBytesPerToken missing: RAM need cannot be computed"
            return Fit(false, reasons, null)
        }
        val need = RamRule.need(file.bytes, kv, RamRule.classNCtx(profile.deviceClass))
        val limit = profile.totalRamBytes * RamRule.permille(profile.deviceClass) / 1000
        if (need > limit) {
            reasons += "needs $need bytes of RAM, limit is $limit (${RamRule.permille(profile.deviceClass)} permille of total)"
        }
        val appLimit = profile.availableAppBytes
        if (appLimit != null && need > appLimit) {
            reasons += "needs $need bytes of RAM, per-app limit is $appLimit"
        }
        val storageNeed = file.bytes + RamRule.STORAGE_MARGIN_BYTES
        if (profile.freeStorageBytes < storageNeed) {
            reasons += "needs $storageNeed bytes of free storage, ${profile.freeStorageBytes} available"
        }
        return Fit(reasons.isEmpty(), reasons, need)
    }
}
