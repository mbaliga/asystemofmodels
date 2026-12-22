package xyz.mdhv.asom.engine

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException

class LlamaLocalEngineTest {
    private lateinit var dir: File
    private lateinit var layout: ModelLayout
    private val rt = FakeRuntime()
    private val a = Fixtures.entry("model-a")
    private val b = Fixtures.entry("model-b")
    private var available = 10_000_000_000L

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("engine-test").toFile()
        layout = ModelLayout(dir)
        Fixtures.install(layout, a)
        Fixtures.install(layout, b)
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun engine(vararg entries: xyz.mdhv.asom.catalogue.ModelEntry = arrayOf(a, b), nCtx: Int = 2048) =
        LlamaLocalEngine(layout, { Fixtures.catalogue(*entries) }, { available }, EngineConfig(nThreads = 1, nCtx = nCtx), rt)

    private fun req(model: String, text: String = "hi", maxTokens: Int? = null, extra: JsonObject.() -> Unit = {}): JsonObject = buildJsonObject {
        put("model", model)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", text) }) })
        if (maxTokens != null) put("max_tokens", maxTokens)
    }

    // ------------------------------------------------------------ installedModels

    @Test
    fun `installedModels needs verified json and a matching size`() {
        val c = Fixtures.entry("model-c")
        val d = Fixtures.entry("model-d")
        val e = Fixtures.entry("model-e") // never installed
        Fixtures.install(layout, c, verified = false)
        Fixtures.install(layout, d, sizeDelta = 1)
        val ids = engine(a, b, c, d, e).installedModels().map { it.id }
        assertEquals(listOf("model-a", "model-b"), ids)
    }

    @Test
    fun `unknown model id is MODEL_UNKNOWN and nothing is loaded`() = runBlocking {
        val ex = assertFailsWith<AsomException> { engine().chatCompletion(req("nope")) }
        assertEquals(AsomErrorCode.MODEL_UNKNOWN, ex.code)
        assertEquals(0, rt.loads.get())
    }

    @Test
    fun `a model with an unverified file is MODEL_UNKNOWN`() = runBlocking {
        val c = Fixtures.entry("model-c")
        Fixtures.install(layout, c, verified = false)
        val ex = assertFailsWith<AsomException> { engine(a, c).chatCompletion(req("model-c")) }
        assertEquals(AsomErrorCode.MODEL_UNKNOWN, ex.code)
    }

    // ------------------------------------------------------------ RAM guard

    @Test
    fun `RAM guard refuses with MODEL_OOM using RamRule need`() = runBlocking {
        val need = RamRule.need(a.files.first().bytes, a.files.first().kvBytesPerToken!!, 2048)
        available = need - 1
        val ex = assertFailsWith<AsomException> { engine().chatCompletion(req("model-a")) }
        assertEquals(AsomErrorCode.MODEL_OOM, ex.code)
        assertEquals(0, rt.loads.get(), "no load is attempted when the guard refuses")
        available = need // exactly enough: need > available is false
        engine().chatCompletion(req("model-a"))
        assertEquals(1, rt.loads.get())
    }

    @Test
    fun `RAM guard uses the configured nCtx`() = runBlocking {
        val need128 = RamRule.need(a.files.first().bytes, a.files.first().kvBytesPerToken!!, 128)
        available = need128
        engine(nCtx = 128).chatCompletion(req("model-a"))
        val ex = assertFailsWith<AsomException> { engine(nCtx = 4096).chatCompletion(req("model-a")) }
        assertEquals(AsomErrorCode.MODEL_OOM, ex.code)
    }

    @Test
    fun `a native load failure is typed and leaves no handle`() = runBlocking {
        val e = engine()
        rt.failLoad = "bad gguf"
        val ex = assertFailsWith<AsomException> { e.chatCompletion(req("model-a")) }
        assertEquals(AsomErrorCode.MODEL_OOM, ex.code)
        assertTrue("bad gguf" in ex.message)
        assertEquals(0, rt.liveHandles.get())
        assertTrue(e.installedModels().none { it.loaded })
        rt.failLoad = null
        e.chatCompletion(req("model-a")) // recovers
        assertEquals(1, rt.liveHandles.get())
    }

    // ------------------------------------------------------------ LRU of one

    @Test
    fun `LRU of one evicts the previous model before loading the next`() = runBlocking {
        val e = engine()
        e.chatCompletion(req("model-a"))
        e.chatCompletion(req("model-a"))
        assertEquals(1, rt.loads.get(), "same model is not reloaded")
        assertEquals(listOf(true, false), e.installedModels().map { it.loaded })
        e.chatCompletion(req("model-b"))
        assertEquals(2, rt.loads.get())
        assertEquals(1, rt.liveHandles.get())
        assertEquals(listOf(false, true), e.installedModels().map { it.loaded })
        val ev = rt.events.filter { it.startsWith("load") || it.startsWith("close") }
        assertEquals(listOf("load:model-a:nCtx=2048", "close:model-a", "load:model-b:nCtx=2048"), ev)
    }

    // ------------------------------------------------------------ templates

    @Test
    fun `template selection is embedded then catalogue family then role join`() {
        runBlocking {
            val e = engine()
            e.chatCompletion(req("model-a", "q"))
            assertEquals("EMB[user:q]", rt.prompts.last())

            rt.embeddedTemplate = false
            rt.familyTemplates = setOf("chatml")
            val fam = Fixtures.entry("model-f", template = "chatml")
            Fixtures.install(layout, fam)
            val e2 = engine(a, b, fam)
            e2.chatCompletion(req("model-f", "q"))
            assertEquals("FAM(chatml)[user:q]", rt.prompts.last())

            // family that llama.cpp does not know, and a family name equal to gguf-embedded: both fall to the join
            val unknownFam = Fixtures.entry("model-u", template = "no-such-family")
            Fixtures.install(layout, unknownFam)
            engine(a, unknownFam).chatCompletion(req("model-u", "q"))
            assertEquals("user: q\nassistant:", rt.prompts.last())
            engine(a, b).chatCompletion(req("model-a", "q"))
            assertEquals("user: q\nassistant:", rt.prompts.last())
        }
    }

    @Test
    fun `role join helper`() {
        assertEquals(
            "system: s\nuser: u\nassistant:",
            ChatTemplates.roleJoin(listOf(ChatMessage("system", "s"), ChatMessage("user", "u"))),
        )
    }

    // ------------------------------------------------------------ max_tokens defaulting and finish reason

    @Test
    fun `absent max_tokens becomes -1 and a given value is passed through`() = runBlocking {
        val e = engine()
        e.chatCompletion(req("model-a"))
        assertEquals(-1, rt.params.last().maxTokens)
        e.chatCompletion(req("model-a", maxTokens = 17))
        assertEquals(17, rt.params.last().maxTokens)
        e.chatCompletion(buildJsonObject {
            put("model", "model-a")
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "x") }) })
            put("max_completion_tokens", 9)
        })
        assertEquals(9, rt.params.last().maxTokens)
    }

    @Test
    fun `finish reasons and usage come from the native result`() = runBlocking {
        val e = engine()
        rt.result = GenResult.OK
        val ok = e.chatCompletion(req("model-a"))
        assertEquals("stop", ok["choices"]!!.jsonArray[0].jsonObject["finish_reason"]!!.jsonPrimitive.content)
        assertEquals("hello world", ok["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(5, ok["usage"]!!.jsonObject["prompt_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, ok["usage"]!!.jsonObject["completion_tokens"]!!.jsonPrimitive.content.toInt())
        rt.result = GenResult.LENGTH
        val len = e.chatCompletion(req("model-a"))
        assertEquals("length", len["choices"]!!.jsonArray[0].jsonObject["finish_reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CONTEXT_OVERFLOW from the native layer is a typed error`() = runBlocking {
        rt.result = GenResult.CONTEXT_OVERFLOW
        val ex = assertFailsWith<AsomException> { engine().chatCompletion(req("model-a", maxTokens = 99999)) }
        assertEquals(AsomErrorCode.CONTEXT_OVERFLOW, ex.code)
    }

    @Test
    fun `stream emits role then content chunks and a final chunk with usage when asked`() = runBlocking {
        val e = engine()
        val chunks = e.streamChatCompletion(buildJsonObject {
            put("model", "model-a")
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "x") }) })
            put("stream", true)
            putJsonObject("stream_options") { put("include_usage", true) }
        }).toList()
        assertEquals(3, chunks.size)
        val d0 = chunks[0]["choices"]!!.jsonArray[0].jsonObject["delta"]!!.jsonObject
        assertEquals("assistant", d0["role"]!!.jsonPrimitive.content)
        assertEquals("hello", d0["content"]!!.jsonPrimitive.content)
        val last = chunks.last()
        assertEquals("stop", last["choices"]!!.jsonArray[0].jsonObject["finish_reason"]!!.jsonPrimitive.content)
        assertEquals(7, last["usage"]!!.jsonObject["total_tokens"]!!.jsonPrimitive.content.toInt())
        assertFalse(chunks[1].containsKey("usage"))
    }

    @Test
    fun `stream errors surface before any chunk`() = runBlocking {
        rt.result = GenResult.CONTEXT_OVERFLOW
        rt.pieces = emptyList()
        val flow = engine().streamChatCompletion(req("model-a"))
        val ex = assertFailsWith<AsomException> { flow.toList() }
        assertEquals(AsomErrorCode.CONTEXT_OVERFLOW, ex.code)
    }

    // ------------------------------------------------------------ queue

    @Test
    fun `generation is single-flight and FIFO`() = runBlocking {
        val e = engine()
        val gate = CountDownLatch(1)
        rt.gate = gate
        rt.started = CountDownLatch(1)
        val jobs = (1..4).map { i ->
            async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { e.chatCompletion(req("model-a", "req$i")) }.also {
                if (i == 1) assertTrue(rt.started!!.await(5, TimeUnit.SECONDS))
                delay(30) // let this request take its place in the queue before the next arrives
            }
        }
        delay(100)
        assertEquals(1, rt.prompts.size, "only the first request is running")
        rt.gate = null
        gate.countDown()
        jobs.forEach { it.await() }
        assertEquals(listOf("EMB[user:req1]", "EMB[user:req2]", "EMB[user:req3]", "EMB[user:req4]"), rt.prompts.toList())
        // never two generations at once
        val starts = rt.events.filter { it.startsWith("gen-") }
        assertEquals(listOf("gen-start", "gen-end").let { p -> List(4) { p }.flatten() }, starts.map { it.substringBefore(':') })
    }

    @Test
    fun `cancelling a running request calls cancel and frees the queue quickly`() = runBlocking {
        val e = engine()
        rt.gate = CountDownLatch(1) // never released: only cancel ends it
        rt.started = CountDownLatch(1)
        val running = launch(Dispatchers.Default) { e.chatCompletion(req("model-a", "slow")) }
        assertTrue(rt.started!!.await(5, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        running.cancelAndJoin()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 1000, "cancel took $ms ms")
        assertTrue(rt.cancels.get() >= 1)
        rt.gate = null
        withTimeout(2000) { e.chatCompletion(req("model-a", "next")) } // the queue is free
        assertEquals("EMB[user:next]", rt.prompts.last())
    }

    @Test
    fun `a cancelled waiter leaves the queue without running`() = runBlocking {
        val e = engine()
        val gate = CountDownLatch(1)
        rt.gate = gate
        rt.started = CountDownLatch(1)
        val first = async(Dispatchers.Default) { e.chatCompletion(req("model-a", "first")) }
        assertTrue(rt.started!!.await(5, TimeUnit.SECONDS))
        val waiter = launch(Dispatchers.Default) { e.chatCompletion(req("model-a", "waiter")) }
        delay(50)
        waiter.cancelAndJoin()
        rt.gate = null
        gate.countDown()
        first.await()
        assertEquals(listOf("EMB[user:first]"), rt.prompts.toList())
    }

    // ------------------------------------------------------------ describe

    @Test
    fun `describe reports llama cpp with the runtime commit and backends`() {
        val info = engine().describe()
        assertEquals("llama.cpp", info.name)
        assertEquals("deadbeef", info.engineCommit)
        assertEquals("CPU", info.backend)
        assertTrue(info.present)
        assertTrue(engine().hasLocalEngine)
    }

    @Test
    fun `request parsing handles content parts, stop and seed`() {
        val r = ChatRequest.parse(buildJsonObject {
            put("model", "m")
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", "a") })
                        add(buildJsonObject { put("type", "image_url") })
                        add(buildJsonObject { put("type", "text"); put("text", "b") })
                    })
                })
            })
            put("stop", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("x")); add(kotlinx.serialization.json.JsonPrimitive("")) })
            put("seed", 5)
            put("temperature", 0.0)
        })
        assertEquals("ab", r.messages.single().content)
        assertEquals(listOf("x"), r.stop)
        assertEquals(5, r.seed)
        assertEquals(0f, r.temperature)
        assertEquals(-1, r.maxTokens)
    }
}
