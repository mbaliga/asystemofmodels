package xyz.mdhv.asom.wear.ui

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.storage.DownloadStatus
import xyz.mdhv.asom.storage.ModelDownloadEntity
import xyz.mdhv.asom.wear.models.WearHost

/** E2 evidence only: a scripted engine that never touches a native library. */
class FakeEngine(private val reply: String) : LocalEngine {
    private val count = AtomicInteger(0)
    val calls: Int get() = count.get()
    override val hasLocalEngine: Boolean = true
    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject = buildJsonObject { }
    override fun installedModels(): List<LocalModel> = emptyList()
    override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
        count.incrementAndGet()
        emit(buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject { put("index", 0); put("delta", buildJsonObject { put("content", reply) }) })
            })
        })
    }
}

class FakeWearHost(override val engine: LocalEngine, override val mesh: xyz.mdhv.asom.wear.mesh.WearMesh? = null) : WearHost {
    override val engineStatus: String =
        if (engine.hasLocalEngine) "llama.cpp engine ready (in process)" else "No local engine in this build"
    override val profile = DeviceProfile(
        deviceClass = "watch", os = "wearos", arch = "aarch64",
        totalRamBytes = 2L shl 30, freeStorageBytes = 8L shl 30, availableAppBytes = 1L shl 30,
    )
    val downloads = mutableListOf<Pair<String, Boolean>>()
    private val state = MutableStateFlow<List<ModelDownloadEntity>>(emptyList())

    override fun items(): List<OneClickItem> = OneClickCatalogue.list(StarterCatalogue.load(), profile)
    override fun states(): Flow<List<ModelDownloadEntity>> = state
    override fun download(modelId: String, wifiOnly: Boolean) { downloads += modelId to wifiOnly }
    override fun cancel(modelId: String) = Unit
    override fun evict(modelId: String) { state.value = state.value.filterNot { it.modelId == modelId } }

    fun markVerified(id: String) {
        state.value = state.value + ModelDownloadEntity(modelId = id, status = DownloadStatus.VERIFIED.name)
    }
}
