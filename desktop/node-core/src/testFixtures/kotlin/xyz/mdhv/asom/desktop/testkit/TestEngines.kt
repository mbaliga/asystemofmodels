package xyz.mdhv.asom.desktop.testkit

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.testkit.ScriptedEngine

/** The one model the test machines know: the starter catalogue's `stories15m` and its real file hash. TEST ONLY. */
object TestEngines {
    const val MODEL = "stories15m"
    val SHA: String = StarterCatalogue.pinnedSha256(MODEL)!!

    /** A lender engine that "generates" `max_tokens` tokens (`tok0 tok1 ...`) and offers [MODEL] with the catalogue's real hash. */
    class CatalogueScripted(decodeTps: Double = 200.0, ttftMs: Long = 20, failAfterTokens: Int = -1) : EnginePort {
        private val inner = ScriptedEngine(setOf(MODEL), decodeTps, ttftMs, failAfterTokens)
        override fun offered(model: String): ModelOffer? = inner.offered(model)?.let { ModelOffer(it.servedModel, SHA) }
        override fun open(request: EngineRequest): EngineRun = inner.open(request)
    }

    /** A requester's own engine, used when no peer can serve (the failover target). [queueMs] makes it look busy so a peer is preferred. */
    class FakeLocal(private val queueMs: Long? = null) : LocalEngine {
        override fun occupancy() = EngineOccupancy(if (queueMs == null) 0 else 3, false, MODEL, queueMs)
        override val hasLocalEngine = true
        override fun installedModels() = listOf(LocalModel(MODEL, 1_000_000, true))
        override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject = buildJsonObject { put("id", "local"); put("model", MODEL) }
        override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
            for (i in 0 until 3) {
                delay(5)
                emit(buildJsonObject { put("id", "local-$i"); put("choices", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("delta", buildJsonObject { put("content", JsonPrimitive("loc$i ")) }) }))) })
            }
        }
    }
}
