package xyz.mdhv.asom.mesh

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.session.EngineEvent
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.wire.Terminal

/**
 * The phone's engine with a queue-counting decorator (S3 brief C: "LenderEngine = EngineHost's engine with an occupancy decorator"). `LlamaLocalEngine` does not
 * override `occupancy()` (engine/jni is not owned by this package), so the app counts what it hands the engine: [queued] callers waiting for a turn and whether
 * one [running]. One decorator instance serves BOTH the local daemon requests and the lender, so the router's SELF queue term and the lender's own admission read the
 * same numbers.
 */
class OccupancyEngine(private val inner: LocalEngine) : LocalEngine by inner {
    private val inFlight = AtomicInteger(0)

    override fun occupancy(): EngineOccupancy {
        val n = inFlight.get()
        return EngineOccupancy(queued = (n - 1).coerceAtLeast(0), running = n > 0, loadedModelId = inner.installedModels().firstOrNull { it.loaded }?.id, estQueueMs = null)
    }

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        inFlight.incrementAndGet()
        try {
            return inner.chatCompletion(rawRequest)
        } finally {
            inFlight.decrementAndGet()
        }
    }

    override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> {
        val upstream = inner.streamChatCompletion(rawRequest)
        return kotlinx.coroutines.flow.flow {
            inFlight.incrementAndGet()
            try {
                upstream.collect { emit(it) }
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }
}

/**
 * The lender side of the node over the phone's [LocalEngine]: what `LenderSide` calls to know whether a model may be served ([offered]) and to run it ([open]).
 * The served bytes are what the local daemon would answer: an OpenAI `chat.completion` JSON for a non-stream request, SSE `data:` lines ending in `[DONE]` for a stream.
 * [offered] says yes only for a model that is installed on this phone; the file hash is the catalogue's pinned sha256 for it (an unknown one is the zero hash, which no
 * requester has in a manifest, so it never matches a placed file).
 */
class LocalEngineLender(private val engine: () -> LocalEngine, private val catalogue: () -> Catalogue) : EnginePort {
    override fun offered(model: String): ModelOffer? {
        val e = engine()
        if (!e.hasLocalEngine || e.installedModels().none { it.id == model }) return null
        val sha = catalogue().model(model)?.files?.firstOrNull()?.sha256 ?: "0".repeat(64)
        return ModelOffer(model, sha)
    }

    override fun open(request: EngineRequest): EngineRun {
        val q = LinkedBlockingQueue<EngineEvent>()
        val body = Json.parseToJsonElement(String(request.body, Charsets.UTF_8)).jsonObject
        val req = JsonObject(body + ("model" to JsonPrimitive(request.model)))
        val job: Job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                q.put(EngineEvent.Head(200, request.model))
                if (request.stream) {
                    engine().streamChatCompletion(req).collect { chunk -> q.put(EngineEvent.Chunk("data: $chunk\n\n".toByteArray(Charsets.UTF_8))) }
                    q.put(EngineEvent.Chunk("data: [DONE]\n\n".toByteArray(Charsets.UTF_8)))
                } else {
                    q.put(EngineEvent.Chunk(engine().chatCompletion(req).toString().toByteArray(Charsets.UTF_8)))
                }
                q.put(EngineEvent.End(Terminal.DONE, 200, null))
            } catch (e: CancellationException) {
                q.put(EngineEvent.End(Terminal.CANCELLED, 499, null))
            } catch (e: Exception) {
                q.put(EngineEvent.End(Terminal.ERROR, 500, null))
            }
        }
        return object : EngineRun {
            @Volatile private var ended = false

            override fun next(): EngineEvent {
                if (ended) return EngineEvent.End(Terminal.CANCELLED, 499, null)
                val ev = q.take()
                if (ev is EngineEvent.End) ended = true
                return ev
            }

            override fun cancel() { job.cancel() }
        }
    }
}
