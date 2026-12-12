package xyz.mdhv.asom.wear.models

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.storage.ModelDownloadEntity

/**
 * Everything the watch screens need from the running app, behind one seam. Production is `RealWearHost` (Room, WorkManager,
 * the in-process llama.cpp engine); the Robolectric walk uses a fake with a fake engine (E2, labelled as such).
 *
 * The watch has NO server: Try calls [engine] directly in this process.
 */
interface WearHost {
    /** [xyz.mdhv.asom.inference.NoopEngine] when the native library is absent or failed to load. */
    val engine: LocalEngine

    /** `No local engine in this build` or the engine line. */
    val engineStatus: String

    val profile: DeviceProfile

    /** One-click list for THIS watch (fit, starter marked). */
    fun items(): List<OneClickItem>

    fun states(): Flow<List<ModelDownloadEntity>>

    fun download(modelId: String, wifiOnly: Boolean)

    fun cancel(modelId: String)

    fun evict(modelId: String)

    /** S3: the watch's mesh requester. Null in a host that has none (the Robolectric fakes of S2). */
    val mesh: xyz.mdhv.asom.wear.mesh.WearMesh? get() = null
}

/** Wording of the watch screens, as pure functions (unit-tested). */
object WearPresentation {
    const val HOSTS_LINE = "huggingface.co and its download CDN *.hf.co, e.g. us.aws.cdn.hf.co"
    const val NO_ENGINE = "No local engine in this build"

    fun publisherLabel(publisher: String?): String = when (publisher) {
        "model-author" -> "model author"
        "llama.cpp-org" -> "llama.cpp project"
        "third-party-quantiser" -> "third-party build"
        null -> "unknown publisher"
        else -> publisher
    }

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

    fun fitLine(item: OneClickItem): String {
        val need = item.fit.needBytes?.let { " (needs ${formatBytes(it)})" }.orEmpty()
        return if (item.fit.ok) "fits$need" else "does not fit: ${item.fit.reasons.firstOrNull().orEmpty()}"
    }

    /** The in-process chat request of the Try screen: a short streamed answer. */
    fun tryRequest(model: String, prompt: String, maxTokens: Int = 48): JsonObject = buildJsonObject {
        put("model", model)
        put("stream", true)
        put("max_tokens", maxTokens)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", prompt) }) })
    }

    /** The text delta of one `chat.completion.chunk` (empty for a role-only or final chunk). */
    fun chunkText(chunk: JsonObject): String = try {
        chunk["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
    } catch (e: Exception) {
        ""
    }
}
