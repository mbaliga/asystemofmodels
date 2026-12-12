package xyz.mdhv.asom.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.writeFully
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.contract.SseErrorCodes
import xyz.mdhv.asom.contract.openai.ErrorBody
import xyz.mdhv.asom.contract.openai.ErrorEnvelope
import xyz.mdhv.asom.contract.openai.Usage
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.meshrouter.Advisor
import xyz.mdhv.asom.meshrouter.AppMeshPolicy
import xyz.mdhv.asom.meshrouter.AttemptCtx
import xyz.mdhv.asom.meshrouter.ClientChannel
import xyz.mdhv.asom.meshrouter.CloudExecutor
import xyz.mdhv.asom.meshrouter.ExecResult
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.meshrouter.LocalExecutor
import xyz.mdhv.asom.meshrouter.MeshConfig
import xyz.mdhv.asom.meshrouter.MeshPipeline
import xyz.mdhv.asom.meshrouter.MeshRequest
import xyz.mdhv.asom.meshrouter.MeshResult
import xyz.mdhv.asom.meshrouter.MeshSnapshot
import xyz.mdhv.asom.meshrouter.MeshTrace
import xyz.mdhv.asom.meshrouter.PeerBody
import xyz.mdhv.asom.meshrouter.PeerExecutor
import xyz.mdhv.asom.routing.CooldownRegistry
import xyz.mdhv.asom.server.driver.DriverOutcome
import xyz.mdhv.asom.server.util.estimateTokens
import xyz.mdhv.asom.server.util.usageCost
import xyz.mdhv.asom.server.util.usageFrom

/**
 * The ports of the mesh that the node (`:core:mesh`) supplies to the server (S3 work item G). A server built WITHOUT a runtime (`AsomServerConfig.meshRuntime == null`)
 * behaves exactly as in S2: nothing here is reached. With one, every chat request of an app whose mesh toggle is on goes through the [MeshPipeline]; a request of any other
 * app, and every request while the mesh is off, takes the unchanged S2 path.
 *
 * - [nodeSnapshot] freezes the mesh views of this node (this device, the paired peers, the network state) at request time; the server adds the cloud view it owns
 *   (catalogue, keys, cooldowns, EWMAs) and the models this device can serve. `nowMonoMs` in it must be [clock]'s time base.
 * - [peerModels] lists, per app, the models offered by `routeEnabled` peers (A4). Empty for an app whose mesh toggle is off.
 */
class MeshRuntime(
    val peerExecutor: PeerExecutor,
    val nodeSnapshot: (cloud: FrozenCloudView, localModels: List<LocalModel>) -> MeshSnapshot,
    val apps: AppMeshPolicy,
    val clock: Clock = Clock.SYSTEM,
    val cfg: MeshConfig = MeshConfig(),
    val trace: MeshTrace? = null,
    val advisor: Advisor? = null,
    val advisorModel: String = "",
    val ownNikPin: String? = null,
    val peerModels: (callerPkg: String) -> List<String> = { emptyList() },
    val meshOn: () -> Boolean = { true },
) {
    fun activeFor(callerPkg: String): Boolean = meshOn() && apps.policyFor(callerPkg).meshAllowed
}

/**
 * The server's side of the pipeline: [CloudExecutorImpl] (the same drivers, keys, cooldowns and EWMAs as the S2 path, so the cloud tier of a mesh plan is the v1 plan and a
 * cloud attempt is the v1 attempt) and a local executor over the server's engine; the response writer (headers committed before the first stream byte, the in-band
 * `MESH_STREAM_INTERRUPTED` event with no `[DONE]` and no new status, `X-Asom-Failover`, `LEDGER_UNAVAILABLE`); and `/v1/models` `asom-peer` entries. No endpoint, header or
 * AIDL method is added.
 */
internal class MeshBridge(private val server: AsomServer, private val config: AsomServerConfig, private val rt: MeshRuntime) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val ledger = MeshLedgerSink { r ->
        try {
            runBlocking(Dispatchers.IO) { config.ledger.append(r) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LedgerWriteException("the server ledger did not take the row", e)
        }
    }

    private val cloudExec = CloudExecutorImpl()
    private val localExec = LocalExecutorImpl()

    val pipeline: MeshPipeline by lazy {
        MeshPipeline(
            snapshots = { rt.nodeSnapshot(frozenCloud(), config.engine.installedModels()) },
            local = localExec, peer = rt.peerExecutor, cloud = cloudExec, ledger = ledger, apps = rt.apps, clock = rt.clock, cfg = rt.cfg, trace = rt.trace,
            advisor = rt.advisor, advisorModel = rt.advisorModel, occupancy = { config.engine.occupancy() }, ownNikPin = rt.ownNikPin,
        )
    }

    /** The cloud tier's inputs as the requester freezes them: catalogue, the providers with a key, cooldown deadlines and EWMAs (read-only accessors of `:core:routing`). */
    private fun frozenCloud(): FrozenCloudView {
        val cat: Catalogue = config.catalogue()
        val keyed = cat.providers.filter { config.keys.keyFor(it.id) != null }.map { it.id }.toSet()
        return FrozenCloudView(cat, keyed, config.cooldowns.snapshot(), config.latency.snapshot())
    }

    fun peerModelsFor(caller: String, listed: Set<String>): List<String> =
        if (rt.activeFor(caller)) rt.peerModels(caller).distinct().sorted().filter { it !in listed } else emptyList()

    // ------------------------------------------------------------------------------------------------------------------------------------ the response

    suspend fun respond(call: ApplicationCall, caller: String, requestedModel: String, body: JsonObject, upstreamBody: JsonObject, stream: Boolean, markCommitted: () -> Unit) {
        val q = server.routeQuery(call, requestedModel)
        val bytes = upstreamBody.toString().toByteArray(Charsets.UTF_8)
        val maxTokens = (body["max_tokens"] ?: body["max_completion_tokens"])?.jsonPrimitive?.intOrNull
        val req = MeshRequest(
            callerPkg = caller, requestedModel = requestedModel, op = "chat", stream = stream, body = bytes, promptTokens = estimateTokens(upstreamBody).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            promptBytes = bytes.size.toLong(), maxTokens = maxTokens, policyHeader = q.policyHeader, fallback = q.fallback, noTrain = q.noTrain, peerEligible = !PeerBody.needsUnsupported(body),
        )
        if (!stream) {
            val res = pipeline.handle(req)
            markCommitted()
            writeResult(call, res)
            return
        }
        coroutineScope {
            val committed = CompletableDeferred<Map<String, String>>()
            val chunks = Channel<ByteArray>(Channel.UNLIMITED)
            val client = object : ClientChannel {
                override fun commit(headers: Map<String, String>) { committed.complete(headers) }
                override fun chunk(bytes: ByteArray) { chunks.trySend(bytes) }
                override fun interrupted() { chunks.trySend(INTERRUPTED_EVENT) }
            }
            val job = async(Dispatchers.IO) {
                try { pipeline.handle(req, client) } finally { chunks.close() }
            }
            try {
                val first = select<Any> {
                    committed.onAwait { it }
                    job.onAwait { it }
                }
                markCommitted()
                if (first is MeshResult) {
                    writeResult(call, first)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    (first as Map<String, String>).forEach { (k, v) -> call.response.header(k, v) }
                    call.response.header("Cache-Control", "no-cache")
                    call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                        for (b in chunks) {
                            writeFully(b)
                            flush()
                        }
                    }
                    job.await()
                }
            } catch (e: Throwable) {
                // the caller hung up (or the write failed): the attempt is cancelled, and the pipeline catches that cancellation and writes the attempt's outcome row and the one terminal row (status 499) under NonCancellable before it continues
                withContext(NonCancellable) { job.cancel(); runCatching { job.join() } }
                throw e
            }
        }
    }

    private suspend fun writeResult(call: ApplicationCall, res: MeshResult) {
        res.headers.forEach { (k, v) -> call.response.header(k, v) }
        val code = res.errorCode
        val rbody = res.body
        when {
            code != null -> server.respondError(call, code, res.errorMessage ?: code.name)
            res.status >= 400 && rbody != null -> call.respondText(rbody, ContentType.Application.Json, HttpStatusCode.fromValue(res.status))
            res.status >= 400 -> {
                // D42(b) (OD-S3-5): no new code. An envelope with no `code` member, status 502.
                val env = ErrorEnvelope(ErrorBody(message = res.errorMessage ?: "no candidate could serve the request", type = "server_error"))
                call.respondText(json.encodeToString(ErrorEnvelope.serializer(), env), ContentType.Application.Json, HttpStatusCode.fromValue(res.status))
            }
            else -> call.respondText(rbody ?: "{}", ContentType.Application.Json, HttpStatusCode.OK)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ cloud executor

    private fun cancelledRow(ctx: AttemptCtx, started: Long, bytesOut: Long, usage: Usage?, outChars: Long, upstream: JsonObject): RouteRecord {
        val cand = ctx.planned.cloud!!
        return server.completedRecord(
            started, ctx.request.callerPkg, ctx.request.requestedModel, cand.provider.id, cand.modelId, bytesOut, usage, cand.pricing?.let { p -> usage?.let { usageCost(p, it) } },
            heuristicIn = estimateTokens(upstream), status = AsomServer.CLIENT_CLOSED_REQUEST, usagePresent = usage != null, pricing = cand,
            heuristicOut = (outChars / 4).coerceAtLeast(if (outChars > 0) 1 else 0),
        )
    }

    /** One cloud attempt exactly as the S2 [RoutePipeline] makes it: the same driver, key, cooldown and EWMA, the same retryable/fatal split, the same v1 rows. */
    inner class CloudExecutorImpl : CloudExecutor {
        override suspend fun execute(ctx: AttemptCtx): ExecResult {
            val cand = ctx.planned.cloud!!
            val apiKey = config.keys.keyFor(cand.provider.id) ?: return ExecResult.Failed("NO_PROVIDER_KEY", AsomErrorCode.NO_PROVIDER_KEY.httpStatus, contentLeft = false, breaker = false)
            val driver = config.drivers(cand.provider.kind)
            val req = ctx.request
            val upstream = server.withModel(Json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject, cand.modelId)
            val bytesOut = upstream.toString().toByteArray().size.toLong()
            val started = config.clock()
            val outcome = try {
                driver.chat(cand.provider, apiKey, upstream, req.stream)
            } catch (e: CancellationException) {
                // the request bytes may already be at the provider: hand the pipeline the v1 row it owes (no usage is known yet)
                ctx.partialRow = cancelledRow(ctx, started, bytesOut, null, 0, upstream)
                throw e
            } catch (e: AsomException) {
                return ExecResult.Failed(e.code.name, e.code.httpStatus, contentLeft = false, breaker = false)
            } catch (e: IOException) {
                DriverOutcome.Error(599, e.message ?: "upstream I/O failure", retryable = true)
            } catch (e: Exception) {
                DriverOutcome.Error(502, """{"error":{"message":"upstream returned a response this driver could not read","type":"server_error"}}""", retryable = true)
            }
            return when (outcome) {
                is DriverOutcome.Json -> {
                    config.cooldowns.recordSuccess(cand.provider.id)
                    config.latency.record(cand.provider.id, config.clock() - started)
                    val usage = outcome.usage ?: usageFrom(outcome.body)
                    val record = server.completedRecord(
                        started, req.callerPkg, req.requestedModel, cand.provider.id, cand.modelId, bytesOut, usage, cand.pricing?.let { usageCost(it, usage ?: Usage()) },
                        heuristicIn = estimateTokens(upstream), status = 200, usagePresent = usage != null, pricing = cand,
                    )
                    ExecResult.Served(record, body = outcome.body.toString(), tokensOut = usage?.completionTokens)
                }
                is DriverOutcome.Stream -> {
                    config.cooldowns.recordSuccess(cand.provider.id)
                    config.latency.record(cand.provider.id, config.clock() - started)
                    var tail: Usage? = null
                    var outChars = 0L
                    try {
                        server.reframeSse(outcome.events).collect { b ->
                            val seen = server.scanEvents(b)
                            seen.usage?.let { tail = it }
                            outChars += seen.outChars
                            ctx.out.chunk(b)
                        }
                    } catch (e: CancellationException) {
                        ctx.partialRow = cancelledRow(ctx, started, bytesOut, tail, outChars, upstream)
                        throw e
                    } catch (e: Exception) {
                        return ExecResult.Failed("UPSTREAM_STREAM", 502, contentLeft = true, outcomeObserved = true)
                    }
                    val usage = tail
                    val record = server.completedRecord(
                        started, req.callerPkg, req.requestedModel, cand.provider.id, cand.modelId, bytesOut, usage, cand.pricing?.let { p -> usage?.let { usageCost(p, it) } },
                        heuristicIn = estimateTokens(upstream), status = 200, usagePresent = usage != null, pricing = cand, heuristicOut = (outChars / 4).coerceAtLeast(if (outChars > 0) 1 else 0),
                    )
                    ExecResult.Served(record, body = null, tokensOut = usage?.completionTokens)
                }
                is DriverOutcome.Error ->
                    if (outcome.retryable) {
                        config.cooldowns.recordFailure(cand.provider.id)
                        ExecResult.Failed(
                            "UPSTREAM_${outcome.status}", outcome.status, contentLeft = true,
                            row = RouteRecord(
                                ts = config.clock(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = cand.provider.id, servedModel = cand.modelId,
                                egress = xyz.mdhv.asom.contract.Egress.CLOUD, bytesOut = bytesOut, latencyMs = config.clock() - started, status = outcome.status,
                            ),
                        )
                    } else {
                        ExecResult.Relayed(
                            RouteRecord(
                                ts = config.clock(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = cand.provider.id, servedModel = cand.modelId,
                                egress = xyz.mdhv.asom.contract.Egress.CLOUD, bytesOut = bytesOut, latencyMs = config.clock() - started, status = outcome.status,
                            ),
                            outcome.status, outcome.bodyText,
                        )
                    }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ local executor

    /** This device's engine, as the S2 path serves it (egress `local`, bytesOut 0, no cost); a stream is the cloud chunk shape ending in `[DONE]`. */
    inner class LocalExecutorImpl : LocalExecutor {
        override suspend fun execute(ctx: AttemptCtx): ExecResult {
            val modelId = ctx.planned.file!!.modelId
            val req = ctx.request
            val body = server.withModel(Json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject, modelId)
            val started = config.clock()
            return try {
                if (!req.stream) {
                    val resp = config.engine.chatCompletion(body)
                    ExecResult.Served(server.localServedRecord(started, req.callerPkg, req.requestedModel, modelId, usageFrom(resp), estimateTokens(body), 200), body = resp.toString())
                } else {
                    var usage: Usage? = null
                    var outChars = 0L
                    config.engine.streamChatCompletion(body).collect { chunk ->
                        usageFrom(chunk)?.let { usage = it }
                        outChars += server.scanEvents("data: $chunk\n\n".toByteArray()).outChars
                        ctx.out.chunk("data: $chunk\n\n".toByteArray())
                    }
                    ctx.out.chunk("data: [DONE]\n\n".toByteArray())
                    ExecResult.Served(
                        server.localServedRecord(started, req.callerPkg, req.requestedModel, modelId, usage, estimateTokens(body), 200, (outChars / 4).coerceAtLeast(if (outChars > 0) 1 else 0)),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AsomException) {
                ExecResult.Failed(e.code.name, e.code.httpStatus, contentLeft = false, breaker = false)
            }
        }
    }

    private companion object {
        /** A5: the in-band event. No `[DONE]` follows it and no new HTTP status exists. */
        val INTERRUPTED_EVENT: ByteArray = ("data: {\"error\":{\"message\":\"the peer stream was interrupted\",\"type\":\"server_error\",\"code\":\"" + SseErrorCodes.MESH_STREAM_INTERRUPTED + "\"}}\n\n").toByteArray()
    }
}
