package xyz.mdhv.asom.desktop.mesh

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.mesh.session.EngineEvent
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.wire.Terminal

/**
 * Wraps the serving engine and counts what is queued and running, because `LlamaLocalEngine` (engine/, not owned here) does not implement
 * [LocalEngine.occupancy]. The count is of calls this decorator has let in: [queued] is calls waiting behind the running one. It never shares state with
 * the advisor's engine, which is a different instance.
 */
class QueueCountingEngine(private val inner: LocalEngine, private val estMsPerQueued: Long = 20_000) : LocalEngine {
    private val running = AtomicInteger()
    private val waiting = AtomicInteger()
    private val gate = kotlinx.coroutines.sync.Semaphore(1)

    override val hasLocalEngine: Boolean get() = inner.hasLocalEngine

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        waiting.incrementAndGet()
        gate.acquire()
        waiting.decrementAndGet()
        running.incrementAndGet()
        try {
            return inner.chatCompletion(rawRequest)
        } finally {
            running.decrementAndGet()
            gate.release()
        }
    }

    override fun streamChatCompletion(rawRequest: JsonObject): kotlinx.coroutines.flow.Flow<JsonObject> = kotlinx.coroutines.flow.flow {
        waiting.incrementAndGet()
        gate.acquire()
        waiting.decrementAndGet()
        running.incrementAndGet()
        try {
            inner.streamChatCompletion(rawRequest).collect { emit(it) }
        } finally {
            running.decrementAndGet()
            gate.release()
        }
    }

    override fun installedModels(): List<LocalModel> = inner.installedModels()

    override fun describe() = inner.describe()

    override fun occupancy(): EngineOccupancy {
        val q = waiting.get()
        val innerOcc = inner.occupancy()
        val loaded = inner.installedModels().firstOrNull { it.loaded }?.id ?: innerOcc.loadedModelId
        val est = if (q == 0) innerOcc.estQueueMs else maxOf(q * estMsPerQueued, innerOcc.estQueueMs ?: 0L)
        return EngineOccupancy(maxOf(q, innerOcc.queued), running.get() > 0 || innerOcc.running, loaded, est)
    }
}

/**
 * The lender's [EnginePort] over a [LocalEngine]. The model id of an offer is the installed model id; the file hash is the catalogue's hash of that model's file
 * (a model the catalogue does not list gets an all-zero hash and so never matches a requester's prior). A request runs on this port's own scope; the engine is
 * the one [QueueCountingEngine] the node serves with, never the advisor's.
 */
class LocalEnginePort(private val engine: LocalEngine, private val catalogue: () -> Catalogue) : EnginePort {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    override fun offered(model: String): ModelOffer? {
        if (!engine.hasLocalEngine) return null
        val m = engine.installedModels().firstOrNull { it.id == model } ?: return null
        return ModelOffer(m.id, shaOf(m.id))
    }

    fun shaOf(modelId: String): String =
        runCatching { catalogue().models.firstOrNull { it.id == modelId }?.files?.firstOrNull()?.sha256 }.getOrNull() ?: "0".repeat(64)

    override fun open(request: EngineRequest): EngineRun {
        val q = LinkedBlockingQueue<EngineEvent>()
        val parsed: JsonObject = try {
            json.parseToJsonElement(String(request.body, Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }
        val body = JsonObject(parsed + ("model" to JsonPrimitive(request.model)))
        val job: Job = scope.launch {
            try {
                q.add(EngineEvent.Head(200, request.model))
                if (request.stream) {
                    engine.streamChatCompletion(body).collect { c -> q.add(EngineEvent.Chunk("data: $c\n\n".toByteArray(Charsets.UTF_8))) }
                    q.add(EngineEvent.Chunk("data: [DONE]\n\n".toByteArray(Charsets.UTF_8)))
                } else {
                    q.add(EngineEvent.Chunk(engine.chatCompletion(body).toString().toByteArray(Charsets.UTF_8)))
                }
                q.add(EngineEvent.End(Terminal.DONE, 200, null))
            } catch (e: CancellationException) {
                q.add(EngineEvent.End(Terminal.CANCELLED, 499, null))
                throw e
            } catch (e: Exception) {
                q.add(EngineEvent.End(Terminal.ERROR, 500, null))
            }
        }
        return object : EngineRun {
            @Volatile private var ended = false

            override fun next(): EngineEvent {
                if (ended) return EngineEvent.End(Terminal.CANCELLED, 499, null)
                val e = q.take()
                if (e is EngineEvent.End) ended = true
                return e
            }

            override fun cancel() {
                job.cancel()
            }
        }
    }

    fun close() = scope.cancel()
}

/** Counts the lender's runs that have been opened and not yet ended, because the drain (INFLIGHT_DONE) needs to know when the last peer attempt is over. */
class CountingEnginePort(private val inner: EnginePort) : EnginePort {
    private val open = AtomicInteger()
    val inflight: Int get() = open.get()

    override fun offered(model: String): ModelOffer? = inner.offered(model)

    override fun open(request: EngineRequest): EngineRun {
        val run = inner.open(request)
        open.incrementAndGet()
        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
        fun end() { if (ended.compareAndSet(false, true)) open.decrementAndGet() }
        return object : EngineRun {
            override fun next(): EngineEvent {
                val e = try { run.next() } catch (t: Throwable) { end(); throw t }
                if (e is EngineEvent.End) end()
                return e
            }

            override fun cancel() = run.cancel()
        }
    }
}
