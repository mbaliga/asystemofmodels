package xyz.mdhv.asom.models

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.contract.Asom
import xyz.mdhv.asom.contract.AsomHeaders

/** What the Try screen shows besides the text: the echo headers of the response (they are built from the ledger's RouteRecord). */
data class ChatEcho(val status: Int, val egress: String?, val servedBy: String?, val failover: String? = null)

/**
 * The Try screen's client. It talks to the daemon the same way any paired app does: HTTP to `127.0.0.1:11435` with the
 * app's own device-owner token, `X-Asom-Policy: local-only`, `stream: true`. No other host is ever contacted.
 */
object LocalChatClient {
    private val json = Json { ignoreUnknownKeys = true }

    fun requestBody(model: String, prompt: String, maxTokens: Int = 64): String = buildJsonObject {
        put("model", model)
        put("stream", true)
        put("max_tokens", maxTokens)
        put("messages", buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", prompt) })
        })
    }.toString()

    /** The text delta of one SSE line, or null for a keep-alive, `[DONE]`, a role-only chunk or anything not a data line. */
    fun deltaOf(line: String): String? {
        if (!line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        return try {
            val choices: JsonArray = json.parseToJsonElement(payload).jsonObject["choices"]?.jsonArray ?: return null
            val delta: JsonObject = choices.firstOrNull()?.jsonObject?.get("delta")?.jsonObject ?: return null
            delta["content"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * One NON-stream request with `X-Asom-Policy: [policy]` (the Mesh test burst uses `auto`), through the same 127.0.0.1 API as any app. Returns the echo headers;
     * the body is read and dropped. Blocking; run it off the main thread.
     */
    fun completeOnce(token: String, model: String, prompt: String, policy: String): ChatEcho {
        val conn = URL("http://${Asom.BIND_HOST}:${Asom.DEFAULT_PORT}/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 180_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty(AsomHeaders.POLICY, policy)
            val body = buildJsonObject {
                put("model", model)
                put("stream", false)
                put("max_tokens", 16)
                put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", prompt) }) })
            }.toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            (if (status in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
            return ChatEcho(status, conn.getHeaderField(AsomHeaders.EGRESS), conn.getHeaderField(AsomHeaders.SERVED_BY), conn.getHeaderField(AsomHeaders.FAILOVER))
        } finally {
            conn.disconnect()
        }
    }

    /** Blocking; run it off the main thread. [onText] receives each delta. Throws on a connection failure. */
    fun streamLocalOnly(token: String, model: String, prompt: String, onText: (String) -> Unit): ChatEcho {
        val conn = URL("http://${Asom.BIND_HOST}:${Asom.DEFAULT_PORT}/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 120_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty(AsomHeaders.POLICY, "local-only")
            conn.outputStream.use { it.write(requestBody(model, prompt).toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val echo = ChatEcho(status, conn.getHeaderField(AsomHeaders.EGRESS), conn.getHeaderField(AsomHeaders.SERVED_BY))
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).useLines { lines ->
                    lines.forEach { line ->
                        if (status in 200..299) deltaOf(line)?.let(onText) else onText(line)
                    }
                }
            }
            return echo
        } finally {
            conn.disconnect()
        }
    }
}
