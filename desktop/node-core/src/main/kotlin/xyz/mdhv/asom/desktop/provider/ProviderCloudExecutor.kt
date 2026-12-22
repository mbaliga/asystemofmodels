package xyz.mdhv.asom.desktop.provider

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.contract.openai.Usage
import xyz.mdhv.asom.meshrouter.AttemptCtx
import xyz.mdhv.asom.meshrouter.CloudExecutor
import xyz.mdhv.asom.meshrouter.ExecResult
import xyz.mdhv.asom.routing.Candidate
import xyz.mdhv.asom.server.driver.DriverOutcome
import xyz.mdhv.asom.server.driver.ProviderDriver
import xyz.mdhv.asom.server.util.estimateTokens
import xyz.mdhv.asom.server.util.usageCost
import xyz.mdhv.asom.server.util.usageFrom

/**
 * One cloud attempt on the desktop node, as `:server`'s `MeshBridge.CloudExecutorImpl` makes it on the phone (same drivers, same retryable/fatal split, same v1 row shape),
 * with this node's key from [ProviderSeam]. The pipeline wrote the attempt's intent row (fail-closed) before this runs and writes the outcome and terminal rows from what
 * it returns; nothing here writes a row or logs, and the key is read here, handed to the driver and wiped, never stored in a field, a message or a result.
 */
internal class ProviderCloudExecutor(
    private val seam: ProviderSeam,
    private val drivers: (ProviderKind) -> ProviderDriver,
    private val clock: () -> Long,
) : CloudExecutor {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun execute(ctx: AttemptCtx): ExecResult {
        val cand = ctx.planned.cloud ?: return ExecResult.Failed("NO_CLOUD_CANDIDATE", 500, contentLeft = false, breaker = false)
        val provider = seam.provider(cand.provider.id) ?: return ExecResult.Failed("NO_PROVIDER", 503, contentLeft = false, breaker = false)
        // the endpoint is checked BEFORE the key is read: a cleartext non-test endpoint gets neither the key nor the prompt
        if (!seam.endpointAllowed(provider)) return ExecResult.Failed("CLEARTEXT_REFUSED", 502, contentLeft = false, breaker = false)
        val key = seam.keyFor(provider.id) ?: return ExecResult.Failed("NO_PROVIDER_KEY", AsomErrorCode.NO_PROVIDER_KEY.httpStatus, contentLeft = false, breaker = false)
        val req = ctx.request
        val upstream = withModel(json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject, cand.modelId)
        val bytesOut = upstream.toString().toByteArray().size.toLong()
        val started = clock()
        val driver = drivers(provider.kind)
        val apiKey = String(key)
        key.fill('\u0000')
        val outcome = try {
            driver.chat(provider, apiKey, upstream, req.stream)
        } catch (e: CancellationException) {
            ctx.partialRow = row(req.callerPkg, req.requestedModel, cand, started, bytesOut, null, 0, upstream, CLIENT_CLOSED)
            throw e
        } catch (e: AsomException) {
            return ExecResult.Failed(e.code.name, e.code.httpStatus, contentLeft = false, breaker = false)
        } catch (e: IOException) {
            DriverOutcome.Error(599, "upstream I/O failure", retryable = true)
        } catch (e: Exception) {
            DriverOutcome.Error(502, """{"error":{"message":"upstream returned a response this driver could not read","type":"server_error"}}""", retryable = true)
        }
        return when (outcome) {
            is DriverOutcome.Json -> {
                seam.cooldowns.recordSuccess(provider.id)
                seam.latency.record(provider.id, clock() - started)
                val usage = outcome.usage ?: usageFrom(outcome.body)
                ExecResult.Served(row(req.callerPkg, req.requestedModel, cand, started, bytesOut, usage, 0, upstream, 200), body = outcome.body.toString(), tokensOut = usage?.completionTokens)
            }
            is DriverOutcome.Stream -> {
                seam.cooldowns.recordSuccess(provider.id)
                seam.latency.record(provider.id, clock() - started)
                var tail: Usage? = null
                var outChars = 0L
                var first = true
                try {
                    reframe(outcome.events).collect { b ->
                        if (first) { first = false; ctx.progress.firstByte(clock()) }
                        val seen = scan(b)
                        seen.first?.let { tail = it }
                        outChars += seen.second
                        ctx.out.chunk(b)
                    }
                } catch (e: CancellationException) {
                    ctx.partialRow = row(req.callerPkg, req.requestedModel, cand, started, bytesOut, tail, outChars, upstream, CLIENT_CLOSED)
                    throw e
                } catch (e: Exception) {
                    return ExecResult.Failed("UPSTREAM_STREAM", 502, contentLeft = true, outcomeObserved = true)
                }
                ExecResult.Served(row(req.callerPkg, req.requestedModel, cand, started, bytesOut, tail, outChars, upstream, 200), body = null, tokensOut = tail?.completionTokens)
            }
            is DriverOutcome.Error ->
                if (outcome.retryable) {
                    seam.cooldowns.recordFailure(provider.id)
                    ExecResult.Failed("UPSTREAM_${outcome.status}", outcome.status, contentLeft = true, row = bare(req.callerPkg, req.requestedModel, cand, started, bytesOut, outcome.status))
                } else {
                    ExecResult.Relayed(bare(req.callerPkg, req.requestedModel, cand, started, bytesOut, outcome.status), outcome.status, outcome.bodyText)
                }
        }
    }

    private fun bare(caller: String, requested: String, c: Candidate, t0: Long, bytesOut: Long, status: Int) = RouteRecord(
        ts = clock(), callerPkg = caller, requestedModel = requested, servedProvider = c.provider.id, servedModel = c.modelId, egress = Egress.CLOUD,
        bytesOut = bytesOut, latencyMs = clock() - t0, status = status,
    )

    /** The one record of a served attempt (invariant: echo headers and the ledger row are built from it): cost on usage when the provider reported it, else the chars/4 heuristic when priced. */
    private fun row(caller: String, requested: String, c: Candidate, t0: Long, bytesOut: Long, usage: Usage?, outChars: Long, upstream: JsonObject, status: Int): RouteRecord {
        val heuristicIn = estimateTokens(upstream)
        val heuristicOut = (outChars / 4).coerceAtLeast(if (outChars > 0) 1 else 0)
        val tokensIn = usage?.promptTokens ?: heuristicIn
        val tokensOut = usage?.completionTokens ?: heuristicOut.takeIf { it > 0 }
        val priced = c.pricing
        val (cost, basis) = when {
            usage != null && priced != null -> usageCost(priced, usage) to CostBasis.USAGE
            priced != null -> usageCost(priced, Usage(tokensIn, tokensOut ?: 0, 0)) to CostBasis.HEURISTIC
            else -> null to CostBasis.NONE
        }
        return RouteRecord(
            ts = clock(), callerPkg = caller, requestedModel = requested, servedProvider = c.provider.id, servedModel = c.modelId, egress = Egress.CLOUD,
            bytesOut = bytesOut, tokensIn = tokensIn, tokensOut = tokensOut, costEst = cost, costBasis = basis, latencyMs = clock() - t0, status = status,
        )
    }

    private fun withModel(body: JsonObject, modelId: String): JsonObject =
        if ((body["model"] as? JsonPrimitive)?.contentOrNull == modelId) body else buildJsonObject { body.forEach { (k, v) -> if (k != "model") put(k, v) }; put("model", modelId) }

    /** Re-frames raw socket reads onto SSE event boundaries (the bytes are unchanged), so the usage tee sees whole events. */
    private fun reframe(events: Flow<ByteArray>): Flow<ByteArray> = flow {
        val carry = ByteArrayOutputStream()
        events.collect { bytes ->
            carry.write(bytes)
            val buf = carry.toByteArray()
            val cut = lastBoundary(buf)
            if (cut > 0) {
                emit(buf.copyOfRange(0, cut))
                carry.reset()
                carry.write(buf, cut, buf.size - cut)
            }
        }
        if (carry.size() > 0) emit(carry.toByteArray())
    }

    private fun lastBoundary(buf: ByteArray): Int {
        for (i in buf.size - 1 downTo 1) {
            if (buf[i] != '\n'.code.toByte()) continue
            if (buf[i - 1] == '\n'.code.toByte()) return i + 1
            if (i >= 2 && buf[i - 1] == '\r'.code.toByte() && buf[i - 2] == '\n'.code.toByte()) return i + 1
        }
        return 0
    }

    private fun scan(bytes: ByteArray): Pair<Usage?, Long> {
        var usage: Usage? = null
        var chars = 0L
        for (block in bytes.toString(Charsets.UTF_8).split("\n\n")) {
            val line = block.trim()
            if (!line.startsWith("data: ") || line.startsWith("data: [DONE]")) continue
            val obj = try { json.parseToJsonElement(line.removePrefix("data: ")).jsonObject } catch (_: Exception) { continue }
            usageFrom(obj)?.let { usage = it }
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val text = (choice?.get("delta") as? JsonObject)?.get("content") as? JsonPrimitive ?: choice?.get("text") as? JsonPrimitive
            chars += text?.contentOrNull?.length ?: 0
        }
        return usage to chars
    }

    private companion object {
        /** A ledger-only marker for a caller that hung up (not an HTTP code). */
        const val CLIENT_CLOSED = 499
    }
}
