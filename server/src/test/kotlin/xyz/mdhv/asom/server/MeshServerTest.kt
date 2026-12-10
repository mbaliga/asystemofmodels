package xyz.mdhv.asom.server

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.StateDoc
import xyz.mdhv.asom.meshrouter.AppPolicy
import xyz.mdhv.asom.meshrouter.AttemptCtx
import xyz.mdhv.asom.meshrouter.BreakerView
import xyz.mdhv.asom.meshrouter.CapCounter
import xyz.mdhv.asom.meshrouter.ClaimKey
import xyz.mdhv.asom.meshrouter.DeviceClass
import xyz.mdhv.asom.meshrouter.ExecResult
import xyz.mdhv.asom.meshrouter.FileKey
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.meshrouter.LinkStats
import xyz.mdhv.asom.meshrouter.MeshConfig
import xyz.mdhv.asom.meshrouter.MeshSnapshot
import xyz.mdhv.asom.meshrouter.NodeView
import xyz.mdhv.asom.meshrouter.PeerExecutor
import xyz.mdhv.asom.meshrouter.PeerInfo
import xyz.mdhv.asom.meshrouter.PeerLimits
import xyz.mdhv.asom.meshrouter.PeerRowView
import xyz.mdhv.asom.meshrouter.PerfPrior
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.meshrouter.Tier
import xyz.mdhv.asom.server.auth.InMemoryTokenRegistry
import xyz.mdhv.asom.server.driver.FakeDriver
import xyz.mdhv.asom.server.keys.InMemoryKeyProvider
import xyz.mdhv.asom.server.ledger.InMemoryLedger

/** The server with a [MeshRuntime]: headers, rows, the in-band interruption, LEDGER_UNAVAILABLE, the `asom-peer` models; and the S2 behaviour with the runtime null or the toggle off. */
class MeshServerTest {
    private val catalogue = CatalogueParser.parse(File("../fixtures/catalogue.v1.json").readText())
    private val tokens = InMemoryTokenRegistry().apply { issue("tok", "app.mesh"); issue("tok-off", "app.nomesh") }
    private val http = HttpClient.newHttpClient()
    private val model = "llama-3.3-70b"
    private val sha = "a1".repeat(32)
    private val t0 = System.nanoTime()
    private val clock = Clock { 1_000_500L + (System.nanoTime() - t0) / 1_000_000 }

    private fun peer(id: String, rx: Long = 1_000_000): NodeView {
        val file = FileKey(model, sha, "Q4_K_M", 5_027_784_832, null, xyz.mdhv.asom.meshrouter.FileKind.CHAT, 32_768)
        val prior = PerfPrior(listOf(512 to 12_000L), 60_000, 300, 12_000, null, null, 100_000, 6_000_000_000, emptySet())
        val st = StateDoc(10, 0, Fsm.SERVING, "ac", false, BatteryBand.GE80, 0, Governor.RUN, "metal", "0123abc", "0.2.0", listOf(sha), 0, null, null)
        return NodeView(
            nodeId = id, nodeTag = id.take(8), tier = Tier.PEER, deviceClass = DeviceClass.DESKTOP, peer = PeerRowView(true, true, true, false, PeerLimits(1, 8_388_608, 4096, 30, 300_000)),
            files = listOf(file), priors = mapOf(ClaimKey(id, sha, "metal") to prior), self = null, state = st, stateRxMonoMs = rx, sessionOpen = true, goawaySeen = false,
            link = LinkStats(10, 100_000, xyz.mdhv.asom.mesh.ledger.PeerPath.LAN, false, true, 5), breaker = BreakerView(null, null), lastSameFileMonoMs = mapOf(sha to 1_000_000L), ownReservationsMs = 0,
        )
    }

    private fun selfView(): NodeView = NodeView(
        nodeId = "self-node", nodeTag = "self", tier = Tier.SELF, deviceClass = DeviceClass.DESKTOP, peer = null, files = emptyList(), priors = emptyMap(),
        self = SelfSituation(900, true, false, false, null, 0, Governor.RUN, 20_000_000_000, emptySet(), false, 0, hasEngine = false), state = null, stateRxMonoMs = null,
        sessionOpen = false, goawaySeen = false, link = null, breaker = BreakerView(null, null), lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
    )

    private class FakePeerExec(val behave: suspend (String, AttemptCtx) -> ExecResult) : PeerExecutor {
        val calls = CopyOnWriteArrayList<String>()
        override fun describe(nodeId: String, callerPkg: String) = PeerInfo(nodeId.take(8), "al-" + nodeId.take(6))
        override suspend fun execute(ctx: AttemptCtx): ExecResult { val nid = ctx.planned.nodeId!!; calls += nid; return behave(nid, ctx) }
    }

    private fun served(ctx: AttemptCtx, body: String = "{\"id\":\"p\",\"choices\":[{\"message\":{\"content\":\"hi from peer\"}}]}"): ExecResult.Served {
        val nid = ctx.planned.nodeId!!
        val info = PeerInfo(nid.take(8), "al-" + nid.take(6))
        return ExecResult.Served(
            RouteRecord(ts = 1, callerPkg = ctx.request.callerPkg, requestedModel = ctx.request.requestedModel, servedProvider = "peer:" + info.nodeTag, servedModel = model, egress = Egress.PEER, bytesOut = 10, latencyMs = 3, status = 200),
            body = body, peer = info, headModel = model,
        )
    }

    private fun runtime(peers: List<NodeView>, exec: PeerExecutor, off: Set<String> = setOf("app.nomesh")) = MeshRuntime(
        peerExecutor = exec,
        nodeSnapshot = { cloud: FrozenCloudView, _ ->
            MeshSnapshot(clock.nowMs(), 1_790_000_000_000, true, selfView(), peers, cloud, emptyMap<ClaimKey, xyz.mdhv.asom.meshrouter.TrackerState>(), emptyMap<ClaimKey, CapCounter>(), emptyMap(), MeshConfig())
        },
        apps = { pkg -> AppPolicy(pkg, meshAllowed = pkg !in off, cloudBanned = false, deviceOnly = false, allowMeshOnMetered = false, neverCloudWhenDevicesCanAnswer = false) },
        clock = clock, peerModels = { listOf(model, "peer-only-model") },
    )

    private fun <T> withServer(mesh: MeshRuntime?, ledger: InMemoryLedger = InMemoryLedger(), keys: Map<String, String> = emptyMap(), block: (port: Int, ledger: InMemoryLedger) -> T): T {
        val server = AsomServer(
            AsomServerConfig(port = 0, catalogue = { catalogue }, tokens = tokens, keys = InMemoryKeyProvider(keys), drivers = { _: ProviderKind -> FakeDriver() }, ledger = ledger, clock = { clock.nowMs() }, meshRuntime = mesh),
        )
        server.start()
        return try {
            block(runBlockingPort(server), ledger)
        } finally {
            server.stop()
        }
    }

    private fun runBlockingPort(server: AsomServer): Int = kotlinx.coroutines.runBlocking { server.resolvedPort() }

    private fun post(port: Int, token: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/chat/completions")).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
        headers.forEach { (k, v) -> b.header(k, v) }
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun get(port: Int, token: String, path: String) = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization", "Bearer $token").GET().build(), HttpResponse.BodyHandlers.ofString())

    private val chat = "{\"model\":\"$model\",\"max_tokens\":8,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"

    @Test fun `a peer serve carries peer reach, the peer Served-By, one terminal row, and the headers come from that row`() {
        val exec = FakePeerExec { _, ctx -> served(ctx) }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, ledger ->
            val r = post(port, "tok", chat)
            assertEquals(200, r.statusCode())
            assertEquals("peer", r.headers().firstValue("X-Asom-Egress").get())
            assertEquals("peer:al-peer-a/$model", r.headers().firstValue("X-Asom-Served-By").get())
            assertTrue(r.body().contains("hi from peer"))
            val terminal = ledger.all().filter { it.terminal == true }
            assertEquals(1, terminal.size)
            assertEquals(Egress.PEER, terminal.single().egress)
            assertEquals(Egress.PEER, terminal.single().servedClass)
            assertNotNull(terminal.single().requestId)
        }
    }

    @Test fun `X-Asom-Failover peer-unavailable is emitted when the first peer fails and the second serves`() {
        val exec = FakePeerExec { node, ctx -> if (node == "peer-aaa") ExecResult.Failed("PEER_UNREACHABLE", 502, contentLeft = false) else served(ctx) }
        withServer(runtime(listOf(peer("peer-aaa"), peer("peer-bbb")), exec)) { port, ledger ->
            val r = post(port, "tok", chat)
            assertEquals(200, r.statusCode())
            assertEquals("peer-unavailable", r.headers().firstValue("X-Asom-Failover").get())
            assertEquals(2, exec.calls.size)
            assertEquals("peer-unavailable", ledger.all().single { it.terminal == true }.failover!!.wire)
        }
    }

    @Test fun `a stream interrupted after its headers committed ends in band with MESH_STREAM_INTERRUPTED, no DONE, status 200`() {
        val exec = FakePeerExec { _, ctx ->
            ctx.out.chunk("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n".toByteArray())
            delay(20)
            ExecResult.Failed("PEER_LOST", 502, contentLeft = true, outcomeObserved = false)
        }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, ledger ->
            val r = post(port, "tok", chat.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\""))
            assertEquals(200, r.statusCode(), "no new HTTP status after the commit")
            assertEquals("peer", r.headers().firstValue("X-Asom-Egress").get())
            assertTrue(r.body().contains("\"a\""))
            assertTrue(r.body().contains("MESH_STREAM_INTERRUPTED"))
            assertFalse(r.body().contains("[DONE]"), "no [DONE] after the interruption event")
            val t = ledger.all().single { it.terminal == true }
            assertEquals(502, t.status)
            assertEquals("peer-lost", t.failover!!.wire)
        }
    }

    @Test fun `a caller that hangs up mid-stream leaves exactly one terminal row with status 499 and peer reach`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val exec = FakePeerExec { _, ctx ->
            ctx.out.chunk("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n".toByteArray())
            started.countDown()
            repeat(200) { delay(25); ctx.out.chunk("data: {\"choices\":[{\"delta\":{\"content\":\"b\"}}]}\n\n".toByteArray()) }
            served(ctx)
        }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, ledger ->
            val payload = chat.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\"")
            java.net.Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer tok\r\nContent-Type: application/json\r\nContent-Length: ${payload.toByteArray().size}\r\n\r\n$payload").toByteArray())
                out.flush()
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val buf = ByteArray(256)
                assertTrue(sock.getInputStream().read(buf) > 0, "the headers reached the caller before it hung up")
            }
            val deadline = System.currentTimeMillis() + 10_000
            while (ledger.all().none { it.terminal == true } && System.currentTimeMillis() < deadline) Thread.sleep(25)
            Thread.sleep(200)
            val terminals = ledger.all().filter { it.terminal == true }
            assertEquals(1, terminals.size, "exactly one terminal row: ${ledger.all()}")
            assertEquals(499, terminals.single().status)
            assertEquals("client-closed", terminals.single().meshCode)
            assertEquals(Egress.PEER, terminals.single().reach)
        }
    }

    @Test fun `a completed stream is written as SSE with the committed headers`() {
        val exec = FakePeerExec { _, ctx ->
            ctx.out.chunk("data: {\"x\":1}\n\n".toByteArray()); ctx.out.chunk("data: [DONE]\n\n".toByteArray())
            served(ctx, body = "")
        }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, _ ->
            val r = post(port, "tok", chat.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\""))
            assertEquals(200, r.statusCode())
            assertTrue(r.headers().firstValue("Content-Type").get().startsWith("text/event-stream"))
            assertEquals("peer", r.headers().firstValue("X-Asom-Egress").get())
            assertTrue(r.body().contains("data: {\"x\":1}") && r.body().contains("[DONE]"))
        }
    }

    @Test fun `LEDGER_UNAVAILABLE comes back as 503 when a peer attempt's intent cannot be made durable and nothing else remains`() {
        val exec = FakePeerExec { _, _ -> ExecResult.LedgerUnavailable }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, _ ->
            val r = post(port, "tok", chat)
            assertEquals(503, r.statusCode())
            val err = Json.parseToJsonElement(r.body()).jsonObject["error"]!!.jsonObject
            assertEquals("LEDGER_UNAVAILABLE", err["code"]!!.jsonPrimitive.content)
            assertEquals("server_error", err["type"]!!.jsonPrimitive.content)
        }
    }

    @Test fun `D42(b) every peer failed and no cloud gives 502 with an envelope that carries no code`() {
        val exec = FakePeerExec { _, _ -> ExecResult.Failed("PEER_BUSY", 503, contentLeft = false) }
        withServer(runtime(listOf(peer("peer-aaa")), exec)) { port, ledger ->
            val r = post(port, "tok", chat)
            assertEquals(502, r.statusCode())
            val err = Json.parseToJsonElement(r.body()).jsonObject["error"]!!.jsonObject
            assertNull(err["code"]?.takeIf { it !is kotlinx.serialization.json.JsonNull })
            assertEquals("all-attempts-failed", ledger.all().single { it.terminal == true }.meshCode)
        }
    }

    @Test fun `the cloud tier of a mesh plan is the v1 attempt with its intent row first and a terminal row of egress cloud`() {
        val exec = FakePeerExec { _, _ -> error("no peer in this plan") }
        withServer(runtime(emptyList(), exec), keys = mapOf("openrouter" to "sk-x")) { port, ledger ->
            val r = post(port, "tok", chat)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("cloud", r.headers().firstValue("X-Asom-Egress").get())
            val rows = ledger.all()
            assertEquals(2, rows.size)
            assertEquals(Phase.INTENT, rows[0].phase)
            assertEquals(0, rows[0].status)
            assertEquals(Egress.CLOUD, rows[0].egress)
            assertEquals(true, rows[1].terminal)
            assertEquals(Egress.CLOUD, rows[1].servedClass)
            assertEquals("openrouter", rows[1].servedProvider)
            assertEquals(rows[0].attemptId, rows[1].attemptId)
        }
    }

    @Test fun `an app whose mesh toggle is off, and a server with no runtime, take the S2 path and write the S2 row, byte for byte`() {
        val keys = mapOf("openrouter" to "sk-x")
        val s2 = withServer(null, keys = keys) { port, ledger -> post(port, "tok", chat).also { assertEquals(200, it.statusCode()) }; ledger.all().single() }
        val exec = FakePeerExec { _, ctx -> served(ctx) }
        val off = withServer(runtime(listOf(peer("peer-aaa")), exec), keys = keys) { port, ledger -> post(port, "tok-off", chat).also { assertEquals(200, it.statusCode()); assertEquals("cloud", it.headers().firstValue("X-Asom-Egress").get()) }; ledger.all().single() }
        assertTrue(exec.calls.isEmpty(), "an app with the toggle off never reaches a peer")
        fun enc(r: RouteRecord) = Json { encodeDefaults = true }.encodeToString(RouteRecord.serializer(), r.copy(ts = 0, latencyMs = 0, callerPkg = "x"))
        assertEquals(enc(s2), enc(off))
        for (r in listOf(s2, off)) assertTrue(r.requestId == null && r.attemptId == null && r.phase == null && r.reach == null && r.terminal == null && r.adviceCode == null && r.failover == null)
    }

    @Test fun `v1 models lists asom-peer entries only for apps whose mesh toggle is on and not already listed`() {
        val exec = FakePeerExec { _, ctx -> served(ctx) }
        withServer(runtime(listOf(peer("peer-aaa")), exec), keys = mapOf("openrouter" to "sk-x")) { port, _ ->
            val on = Json.parseToJsonElement(get(port, "tok", "/v1/models").body()).jsonObject["data"]!!.jsonArray.map { it.jsonObject }
            val peers = on.filter { it["owned_by"]!!.jsonPrimitive.content == "asom-peer" }.map { it["id"]!!.jsonPrimitive.content }
            assertEquals(listOf("peer-only-model"), peers, "$model is already listed (a keyed provider offers it)")
            val off = Json.parseToJsonElement(get(port, "tok-off", "/v1/models").body()).jsonObject["data"]!!.jsonArray.map { it.jsonObject }
            assertTrue(off.none { it["owned_by"]!!.jsonPrimitive.content == "asom-peer" })
        }
        withServer(null) { port, _ ->
            val none = Json.parseToJsonElement(get(port, "tok", "/v1/models").body()).jsonObject["data"]!!.jsonArray.map { it.jsonObject }
            assertTrue(none.none { it["owned_by"]!!.jsonPrimitive.content == "asom-peer" })
        }
    }
}
