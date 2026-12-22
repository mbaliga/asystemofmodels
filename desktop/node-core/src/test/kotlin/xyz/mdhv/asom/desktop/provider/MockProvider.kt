package xyz.mdhv.asom.desktop.provider

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A tiny OpenAI-compatible mock provider on 127.0.0.1 (test only). It logs every request's headers and body size (the "header log" the key-leak positive control reads) and
 * answers with a canned completion, as JSON or as an SSE stream.
 */
class MockProvider(private val status: Int = 200) : AutoCloseable {
    class Seen(val path: String, val headers: Map<String, String>, val bodyBytes: Int, val body: String)

    val seen = CopyOnWriteArrayList<Seen>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val port: Int get() = server.address.port
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"

    init {
        server.createContext("/") { ex -> handle(ex) }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "mock-provider").apply { isDaemon = true } }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readBytes()
        seen += Seen(ex.requestURI.path, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }, body.size, String(body, Charsets.UTF_8))
        if (status != 200) {
            val b = """{"error":{"message":"mock failure","type":"server_error"}}""".toByteArray()
            ex.sendResponseHeaders(status, b.size.toLong()); ex.responseBody.use { it.write(b) }; return
        }
        if (String(body, Charsets.UTF_8).contains("\"stream\":true")) {
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { o ->
                for (w in listOf("canned ", "mock ", "answer")) {
                    o.write("data: {\"id\":\"m\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$w\"}}]}\n\n".toByteArray()); o.flush()
                }
                o.write("data: {\"id\":\"m\",\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}\n\n".toByteArray())
                o.write("data: [DONE]\n\n".toByteArray())
            }
        } else {
            val b = """{"id":"m","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"canned mock answer"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
    }

    /** Every header line the mock saw, flattened, for the canary scan. */
    fun headerLog(): String = seen.joinToString("\n") { s -> s.path + " " + s.headers.entries.joinToString(";") { "${it.key}=${it.value}" } }

    override fun close() = server.stop(0)
}
