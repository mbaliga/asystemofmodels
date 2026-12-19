package xyz.mdhv.asom.engine

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.ModelFile
import xyz.mdhv.asom.catalogue.download.ModelLayout

/** A scripted engine runtime: no native library involved. */
class FakeRuntime : EngineRuntime {
    val events = CopyOnWriteArrayList<String>()
    val prompts = CopyOnWriteArrayList<String>()
    val params = CopyOnWriteArrayList<GenParams>()
    val loads = AtomicInteger()
    val liveHandles = AtomicInteger()
    @Volatile var failLoad: String? = null
    @Volatile var embeddedTemplate: Boolean = true
    @Volatile var familyTemplates: Set<String> = emptySet()
    @Volatile var pieces: List<String> = listOf("hello", " world")
    @Volatile var result: GenResult = GenResult.OK

    /** When set, generate blocks until released (or cancelled). */
    @Volatile var gate: CountDownLatch? = null
    @Volatile var started: CountDownLatch? = null
    val cancels = AtomicInteger()

    override fun load(weights: File, nCtx: Int, nThreads: Int, nGpuLayers: Int): ModelHandle {
        failLoad?.let { throw EngineLoadException(it) }
        loads.incrementAndGet()
        liveHandles.incrementAndGet()
        events += "load:${weights.parentFile.name}:nCtx=$nCtx"
        return Handle(weights.parentFile.name, nCtx)
    }

    override fun backendInfo() = "backends=CPU;features=AVX2=1;version=fake"
    override fun version() = "llama.cpp b0 deadbeef"

    private inner class Handle(val id: String, nCtx: Int) : ModelHandle {
        override val info = ModelInfo(2048, 100, true, 1, nCtx)
        private val cancelled = AtomicBoolean(false)
        override fun applyTemplate(template: String?, messages: List<ChatMessage>, addAssistant: Boolean): String? = when {
            template == null && embeddedTemplate -> "EMB[" + messages.joinToString("|") { "${it.role}:${it.content}" } + "]"
            template != null && template in familyTemplates -> "FAM($template)[" + messages.joinToString("|") { "${it.role}:${it.content}" } + "]"
            else -> null
        }

        override fun generate(prompt: String, params: GenParams, sink: TokenSink): GenResult {
            events += "gen-start:$prompt"
            prompts += prompt
            this@FakeRuntime.params += params
            cancelled.set(false)
            started?.countDown()
            val g = gate
            if (g != null) {
                while (!g.await(5, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (cancelled.get()) { events += "gen-cancelled"; return GenResult.CANCELLED }
                }
            }
            for (p in pieces) {
                if (cancelled.get()) return GenResult.CANCELLED
                if (sink.onBytes(p.toByteArray())) return GenResult.CANCELLED
            }
            events += "gen-end"
            return result
        }

        override fun cancel() { cancels.incrementAndGet(); cancelled.set(true) }
        override fun stats() = GenStats(5, pieces.size, 1.0, 1.0, false)
        override fun nll(text: String) = NllResult(1.0, 1)
        override fun close() { liveHandles.decrementAndGet(); events += "close:$id" }
    }
}

object Fixtures {
    fun entry(id: String, bytes: Long = 1000, kv: Long = 10, template: String? = "gguf-embedded"): ModelEntry =
        ModelEntry(
            id = id, family = "t", kind = "chat",
            files = listOf(ModelFile(url = "https://x/resolve/${"a".repeat(40)}/w.gguf", sha256 = "0".repeat(64), bytes = bytes, kvBytesPerToken = kv)),
            chatTemplate = template,
        )

    fun catalogue(vararg models: ModelEntry) = Catalogue(version = 1, updatedAt = "t", providers = emptyList(), models = models.toList())

    /** Creates weights.gguf (of the entry's size) and, unless [verified] is false, verified.json. */
    fun install(layout: ModelLayout, entry: ModelEntry, verified: Boolean = true, sizeDelta: Long = 0) {
        layout.dir(entry.id).mkdirs()
        val bytes = entry.files.first().bytes + sizeDelta
        layout.weights(entry.id).outputStream().use { o -> repeat(bytes.toInt()) { o.write(0) } }
        if (verified) layout.verified(entry.id).writeText("{}")
    }
}
