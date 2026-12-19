package xyz.mdhv.asom.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.desktop.models.LocalRows

/**
 * The Try screen's engine: streams tokens from the in-process engine (no socket) and writes one local ledger row
 * (RouteRecord egress LOCAL, servedProvider `local`) per run. A failed row write is shown, never hidden.
 */
class TryRunner(private val s: AppServices) {
    var output: String by mutableStateOf("")
    var running: Boolean by mutableStateOf(false)
    var summary: String by mutableStateOf("")
    var error: String? by mutableStateOf(null)
    var selected: String? by mutableStateOf(null)

    private var job: Job? = null

    /** Models the engine can serve right now (verified and size-matching on disk). */
    fun installed(): List<String> = s.wiring.engine.installedModels().map { it.id }

    fun start(modelId: String, prompt: String, maxTokens: Int = 96) {
        if (running) return
        running = true
        output = ""
        summary = ""
        error = null
        job = s.scope.launch {
            try {
                run(modelId, prompt, maxTokens)
            } finally {
                running = false
            }
        }
    }

    /**
     * "Use my devices": one chat request through the router. It may be served by this machine, a paired peer or a cloud member with a key on this node; the answer says which
     * (the badge and `served by`), and the ledger row is written by the node, not here. A refusal is shown, never hidden.
     */
    fun startViaDevices(modelId: String, prompt: String, maxTokens: Int = 96) {
        if (running) return
        running = true
        output = ""
        summary = ""
        error = null
        servedBy = null
        job = s.scope.launch {
            try {
                val t0 = System.nanoTime()
                val r = s.meshModel.infer(modelId, prompt, maxTokens) { output += it }
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (r == null) {
                    error = "the mesh is not available"
                } else {
                    servedBy = r.servedBy
                    if (r.status == 200) summary = "answered in $ms ms, served by ${r.servedBy}" else error = "status ${r.status}${r.error?.let { ": $it" }.orEmpty()}"
                }
                s.ledgerTick++
            } catch (e: CancellationException) {
                summary = "Stopped."
            } catch (e: Exception) {
                error = "${e::class.simpleName}: ${e.message}"
            } finally {
                running = false
            }
        }
    }

    var servedBy: String? by mutableStateOf(null)

    fun stop() {
        job?.cancel()
    }

    /** Suspends until the stream ends. The text so far is in [output]. */
    suspend fun run(modelId: String, prompt: String, maxTokens: Int = 96) {
        val req = buildJsonObject {
            put("model", modelId)
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", prompt) }) })
            put("stream", true)
            put("max_tokens", maxTokens)
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        val t0 = System.nanoTime()
        var firstAt = 0L
        var pieces = 0
        var usage: JsonObject? = null
        var status = 200
        try {
            s.wiring.engine.streamChatCompletion(req).collect { chunk ->
                chunk["usage"]?.let { usage = it.jsonObject }
                val delta = chunk["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject
                val text = delta?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                if (text.isNotEmpty()) {
                    if (firstAt == 0L) firstAt = System.nanoTime()
                    pieces++
                    output += text
                }
            }
        } catch (e: CancellationException) {
            status = 499
            summary = "Stopped."
        } catch (e: AsomException) {
            status = e.code.httpStatus
            error = "${e.code}: ${e.message}"
        } catch (e: Exception) {
            status = 500
            error = "${e::class.simpleName}: ${e.message}"
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        val promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull
        val outTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: pieces.takeIf { it > 0 }
        if (status == 200) {
            val genMs = ((System.nanoTime() - (if (firstAt == 0L) t0 else firstAt)) / 1_000_000).coerceAtLeast(1)
            val tps = if (outTokens != null && outTokens > 1) " at ${"%.1f".format(outTokens * 1000.0 / genMs)} tok/s" else ""
            summary = "${outTokens ?: 0} tokens in $ms ms$tps (in-process, no network)"
        }
        try {
            LocalRows.append(s.ledger, LocalRows.row(modelId, promptTokens?.toLong(), outTokens?.toLong(), ms, status))
        } catch (e: Exception) {
            error = (error?.plus("; ") ?: "") + "the local ledger row could not be written: ${e.message}"
        }
        s.ledgerTick++
    }
}
