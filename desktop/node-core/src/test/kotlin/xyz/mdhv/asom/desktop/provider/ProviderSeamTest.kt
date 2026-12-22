package xyz.mdhv.asom.desktop.provider

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.Report
import xyz.mdhv.asom.desktop.mesh.MeshKit
import xyz.mdhv.asom.desktop.vault.DesktopKeyVault
import xyz.mdhv.asom.desktop.vault.FileKeyVault
import xyz.mdhv.asom.desktop.vault.VaultException

/**
 * The provider seam (owner directive 2026-12-08, item 3): a node with its own BYOK key serves cloud attempts through the `:server` drivers; every provider call is a ledger
 * row; the key reaches the mock provider's header log and NOWHERE else (the canary scan is the positive control of the fleet's key-leak check).
 */
class ProviderSeamTest {
    private val canary = "sk-canary-" + "zq9x7w3k5m2p8v4n6b1c"
    private val model = "llama-3.3-70b" // served by the catalogue's openrouter and groq entries; no local file on any test machine

    private fun body(stream: Boolean) = buildJsonObject {
        put("model", model); put("stream", stream); put("max_tokens", 8)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "hello cloud") }) })
    }

    private fun keyedVault(dir: Path, provider: String = "openrouter", key: String = canary): FileKeyVault {
        val v = FileKeyVault(dir.resolve("data/keys.vault"))
        v.create("test passphrase".toCharArray())
        v.add(provider, key.toCharArray())
        return v
    }

    private fun allFiles(root: Path): List<Path> = Files.walk(root).use { s -> s.filter { Files.isRegularFile(it) }.toList() }

    private fun assertNowhere(root: Path, needle: String, what: String) {
        val hits = allFiles(root).filter {
            // The live service holds node.lock under a mandatory byte-range lock on Windows, so reading its bytes throws IOException there (hosted Windows runs 156298291896,
            // 156298292474). The file only carries the lock and is empty: judge it by its size, which the lock does not block, rather than skip it unchecked.
            if (it.fileName.toString() == "node.lock") {
                assertEquals(0L, Files.size(it), "the instance lock file carries no data: $it")
                false
            } else {
                String(Files.readAllBytes(it), Charsets.ISO_8859_1).contains(needle)
            }
        }
        assertTrue(hits.isEmpty(), "$what: the key is in $hits")
    }

    // ------------------------------------------------------------------------------------------------------------------------------ override rules

    @Test
    fun `the test-only override is refused without the test kit and for any host but a literal loopback or fleet-internal address`() {
        val known = ProviderTable.load().map { it.id }.toSet()
        assertTrue("openrouter" in known)
        assertFailsWith<ProviderOverrideRefused>("no test kit") { ProviderOverride.parse("openrouter=http://127.0.0.1:9/v1", false, known) }
        assertEquals("http://127.0.0.1:9/v1", ProviderOverride.parse("openrouter=http://127.0.0.1:9/v1", true, known).urlFor("openrouter"))
        assertEquals("http://172.30.0.40:8080/v1", ProviderOverride.parse("openrouter=http://172.30.0.40:8080/v1", true, known).urlFor("openrouter"))
        assertEquals("http://[::1]:9/v1", ProviderOverride.parse("openrouter=http://[::1]:9/v1", true, known).urlFor("openrouter"))
        for (bad in listOf(
            "http://localhost:9/v1", "http://example.com/v1", "https://openrouter.ai/api/v1", "http://8.8.8.8/v1", "http://10.0.0.5/v1", "http://172.30.1.5/v1", "http://172.31.0.5/v1",
            "http://127.0.0.1.evil.test/v1", "http://172.30.0.300/v1", "http://u:p@127.0.0.1/v1", "ftp://127.0.0.1/v1", "http://0.0.0.0/v1",
        )) assertFailsWith<ProviderOverrideRefused>(bad) { ProviderOverride.parse("openrouter=$bad", true, known) }
        assertFailsWith<ProviderOverrideRefused>("unknown provider") { ProviderOverride.parse("nobody=http://127.0.0.1:9/v1", true, known) }
        assertTrue(ProviderOverride.NONE.isEmpty)
        assertTrue(ProviderOverride.parse("openrouter=http://127.0.0.1:9/v1", true, known).banner().startsWith("provider-override=TEST ONLY "))
    }

    @Test
    fun `without the override the endpoints are the providers' own https hosts, and a cleartext endpoint is never allowed`() {
        val v = FileKeyVault(Files.createTempDirectory("seam").resolve("k.vault"))
        val seam = ProviderSeam(v, { xyz.mdhv.asom.catalogue.StarterCatalogue.load() })
        val ps = seam.providers()
        assertTrue(ps.isNotEmpty() && ps.all { it.baseUrl.startsWith("https://") }, ps.map { it.baseUrl }.toString())
        assertTrue(ps.none { it.baseUrl.contains(".example") }, "placeholder hosts of the fixture are not providers")
        assertTrue(ps.all { seam.endpointAllowed(it) })
        assertFalse(seam.endpointAllowed(ps.first().copy(baseUrl = "http://127.0.0.1:9/v1")), "cleartext is refused unless the override approved exactly that URL")
        assertFalse(seam.endpointAllowed(ps.first().copy(baseUrl = "http://api.example.org/v1")))
    }

    @Test
    fun `an environment override on a node without the test kit makes the node refuse to start`() {
        val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
        val env = xyz.mdhv.asom.desktop.NodeEnv("tester", mapOf(ProviderOverride.ENV to "openrouter=http://127.0.0.1:9/v1"), PrintStream(out), PrintStream(err))
        val code = xyz.mdhv.asom.desktop.NodeMain.runWith(listOf("--foreground"), env, xyz.mdhv.asom.desktop.HostLookup.Found(xyz.mdhv.asom.desktop.FakePlatform()), xyz.mdhv.asom.desktop.mesh.MeshHooks()) { }
        assertEquals(xyz.mdhv.asom.desktop.ExitCodes.REFUSED, code, String(err.toByteArray()))
        assertTrue(String(err.toByteArray()).contains("TEST ONLY"), String(err.toByteArray()))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ members

    @Test
    fun `cloud members are the providers keyed in this node's own vault, with class and models and no key material`() {
        val dir = Files.createTempDirectory("members")
        val v = keyedVault(dir)
        val seam = ProviderSeam(v, { xyz.mdhv.asom.catalogue.StarterCatalogue.load() })
        val ms = seam.members()
        assertEquals(listOf("openrouter"), ms.map { it.providerId })
        assertEquals("cloud", ms.single().cls)
        assertTrue(model in ms.single().models)
        assertFalse(ms.toString().contains(canary), "a member carries no key")
        assertEquals(setOf("openrouter"), seam.frozenCloud().keysPresent)
        v.lock()
        assertTrue(seam.members().isEmpty(), "a locked vault offers no member")
        assertTrue(seam.frozenCloud().keysPresent.isEmpty())
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the borrow path

    private fun cloudMachine(mock: MockProvider, dir: Path = Files.createTempDirectory("asom-cloud-")): MeshKit.Machine {
        val known = ProviderTable.load().map { it.id }.toSet()
        return MeshKit.machine("A", null, dir = dir, vault = keyedVault(dir), providerOverride = ProviderOverride.parse("openrouter=${mock.baseUrl}", true, known)).also { enable(it) }
    }

    private fun enable(m: MeshKit.Machine) { m.svc.meshEnable(); m.svc.confirmNetwork("ifindex:1") }

    @Test
    fun `a request for a cloud model is answered by the provider with this node's key, and the canary is in the mock's header log and nowhere else`() {
        MockProvider().use { mock ->
            val m = cloudMachine(mock)
            val stdout = ByteArrayOutputStream()
            try {
                m.svc.borrow.traceOn()
                for (stream in listOf(false, true)) {
                    val got = StringBuilder()
                    val res = m.svc.borrow.infer("local-uid:tester", body(stream)) { got.append(String(it, Charsets.UTF_8)) }
                    assertEquals(200, res.status, "stream=$stream: ${res.errorMessage} ${m.svc.borrow.traceLines().takeLast(5)}")
                    assertEquals("cloud", res.record.egress.wire, "the echo class says the truth")
                    assertEquals("openrouter", res.record.servedProvider)
                    assertEquals(model, res.record.servedModel)
                    assertTrue(got.contains("canned"), "the provider's answer reached the caller: $got")
                    assertEquals("cloud", res.headers["X-Asom-Egress"], res.headers.toString())
                }
                // positive control: the key demonstrably reached the mock provider, in the Authorization header, and only there
                assertEquals(2, mock.seen.size)
                assertTrue(mock.seen.all { it.headers["authorization"] == "Bearer $canary" && it.path == "/v1/chat/completions" }, mock.headerLog())
                assertTrue(mock.seen.all { !it.body.contains(canary) }, "the key is not in the request body either")
                assertTrue(mock.seen.all { it.body.contains("hello cloud") }, "the prompt is what the provider got")
                // the ledger: intent (durable before the call), outcome and the one terminal row per request, all CLOUD
                val rows = Files.readAllLines(m.ledgerFile).filter { it.contains("\"egress\":\"CLOUD\"") }
                assertTrue(rows.any { it.contains("\"phase\":\"INTENT\"") }, "a cloud intent row exists:\n" + rows.joinToString("\n"))
                assertEquals(2, rows.count { it.contains("\"terminal\":true") }, rows.joinToString("\n"))
                assertTrue(rows.none { it.contains("hello cloud") }, "no prompt text in a row")
                // the canary appears in no file of the node (ledger, trace, state, identity, the encrypted vault) and not in any status or route-log output
                m.ledger.close()
                assertNowhere(m.dir, canary, "node directory")
                val outputs = listOf(m.svc.status().toString(), m.svc.borrow.routeLog(50).joinToString("\n"), m.svc.borrow.traceLines().joinToString("\n"), m.svc.borrow.explain(model).joinToString("\n"), String(stdout.toByteArray()))
                assertTrue(outputs.none { it.contains(canary) }, "status, route log, trace and explain carry no key")
                // the manifest-side view: the node's status names the member by class and provider only
                assertTrue(m.svc.status().toString().contains("\"class\":\"cloud\"") && m.svc.status().toString().contains("openrouter"))
                Report.line("ProviderSeamTest: canary reached the mock provider's header log (${mock.seen.size} requests), absent from ${allFiles(m.dir).size} node files and the status, route-log, trace and explain outputs")
            } finally { runCatching { m.svc.close() } }
        }
    }

    @Test
    fun `a ledger that cannot take the cloud intent row sends nothing to the provider (fail closed)`() {
        MockProvider().use { mock ->
            val m = cloudMachine(mock)
            try {
                m.ledger.close() // every append now fails
                val res = m.svc.borrow.infer("local-uid:tester", body(false)) { }
                assertTrue(res.status >= 500, "refused: ${res.status} ${res.errorMessage}")
                assertEquals(0, mock.seen.size, "the provider received nothing: the intent row could not be made durable")
            } finally { runCatching { m.svc.close() } }
        }
    }

    @Test
    fun `a node with no key for the provider never contacts it, and says so`() {
        MockProvider().use { mock ->
            val dir = Files.createTempDirectory("asom-nokey-")
            val known = ProviderTable.load().map { it.id }.toSet()
            val v = FileKeyVault(dir.resolve("data/keys.vault")).also { it.create("p".toCharArray()) }
            val m = MeshKit.machine("B", null, dir = dir, vault = v, providerOverride = ProviderOverride.parse("openrouter=${mock.baseUrl}", true, known)).also { enable(it) }
            try {
                assertTrue(m.svc.borrow.providers.members().isEmpty())
                val res = m.svc.borrow.infer("local-uid:tester", body(false)) { }
                assertTrue(res.status >= 400 && res.record.egress.wire != "cloud", "no key, no cloud: ${res.status} ${res.record.egress}")
                assertEquals(0, mock.seen.size)
                assertNull(Files.readAllLines(m.ledgerFile).firstOrNull { it.contains("\"egress\":\"CLOUD\"") && it.contains("\"phase\":\"INTENT\"") }, "no cloud intent was written")
            } finally { runCatching { m.svc.close() } }
        }
    }

    @Test
    fun `a provider failure is a cloud row with the failure status and the provider enters cooldown`() {
        MockProvider(status = 503).use { mock ->
            val m = cloudMachine(mock)
            try {
                val res = m.svc.borrow.infer("local-uid:tester", body(false)) { }
                assertTrue(res.status >= 500, "${res.status}")
                assertEquals(1, mock.seen.size)
                assertNotNull(m.svc.borrow.providers.cooldowns.coolingUntil("openrouter"), "a retryable failure opens the breaker")
                m.ledger.close()
                val rows = Files.readAllLines(m.ledgerFile).filter { it.contains("\"egress\":\"CLOUD\"") }
                assertTrue(rows.any { it.contains("\"status\":503") }, rows.joinToString("\n"))
                assertNowhere(m.dir, canary, "node directory after a failure")
            } finally { runCatching { m.svc.close() } }
        }
    }

    @Test
    fun `a locked vault is not a member and a vault error is not a crash`() {
        val dir = Files.createTempDirectory("locked")
        val v = object : DesktopKeyVault by keyedVault(dir) {
            override val locked: Boolean get() = false
            override fun names(): List<String> = throw VaultException("boom")
            override fun get(name: String): CharArray? = throw VaultException("boom")
        }
        val seam = ProviderSeam(v, { xyz.mdhv.asom.catalogue.StarterCatalogue.load() })
        assertTrue(seam.keyedProviders().isEmpty())
        assertNull(seam.keyFor("openrouter"))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the tandem: cloud and peer in one router

    @Test
    fun `a keyed node uses its cloud member and a lending peer in tandem, and no mesh frame, peer file or peer row ever holds the key or a cloud row`() {
        MockProvider().use { mock ->
            val known = ProviderTable.load().map { it.id }.toSet()
            val adir = Files.createTempDirectory("asom-tandem-a-")
            val bdir = Files.createTempDirectory("asom-tandem-b-")
            val tapA = xyz.mdhv.asom.mesh.testkit.FrameTap(adir.resolve("frames.jsonl"), "A")
            val tapB = xyz.mdhv.asom.mesh.testkit.FrameTap(bdir.resolve("frames.jsonl"), "B")
            // A holds the key and the cloud member and no model; B holds no key and lends stories15m
            val a = MeshKit.machine("A", null, dir = adir, vault = keyedVault(adir), providerOverride = ProviderOverride.parse("openrouter=${mock.baseUrl}", true, known), decorate = { c, l -> tapA.wrap(c, l) })
            val b = MeshKit.machine("B", MeshKit.CatalogueScripted(), dir = bdir, decorate = { c, l -> tapB.wrap(c, l) })
            try {
                a.svc.meshEnable(); b.svc.meshEnable()
                a.svc.confirmNetwork("ifindex:1"); b.svc.confirmNetwork("ifindex:1")
                val w = b.svc.openPairing()
                val h = a.svc.joinPairing(w.qr)
                assertTrue(h.awaitState("SHOW_SAS", 20_000), "${h.state} ${h.detail}")
                val hb = b.svc.pairingHandle!!
                MeshKit.await(10_000, "B asks for the typed code") { hb.state == "AWAIT_TYPED_CODE" }
                b.svc.approvePairing(h.sas, true); a.svc.approvePairing(null, true)
                assertEquals("DONE", hb.await(20_000)); assertEquals("DONE", h.await(20_000))
                b.svc.grant(b.svc.peers().single().pin.nodeTag, setOf(xyz.mdhv.asom.mesh.trust.Scope.INFER, xyz.mdhv.asom.mesh.trust.Scope.STATE), null)
                a.svc.grant(a.svc.peers().single().pin.nodeTag, emptySet(), true)
                b.svc.setLending(true)
                MeshKit.await(15_000, "B is SERVING") { b.rt.fsm.state == xyz.mdhv.asom.desktop.governor.LenderState.SERVING }

                val peerRes = a.svc.borrow.infer("local-uid:tester", buildJsonObject {
                    put("model", MeshKit.MODEL); put("stream", true); put("max_tokens", 6)
                    put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "hello peer") }) })
                }) { }
                assertEquals(200, peerRes.status, peerRes.errorMessage)
                assertEquals("peer", peerRes.record.egress.wire, "the local model is borrowed from B")
                val cloudRes = a.svc.borrow.infer("local-uid:tester", body(false)) { }
                assertEquals(200, cloudRes.status, cloudRes.errorMessage)
                assertEquals("cloud", cloudRes.record.egress.wire, "the cloud model is answered by A's own member")
                assertEquals(1, mock.seen.size)
                assertEquals("Bearer $canary", mock.seen.single().headers["authorization"], "positive control: the key reached the provider")

                // negative: B never saw the key or the cloud request: no CLOUD row, no canary in any file, in any frame of either node, in B's route log or status
                a.ledger.close(); b.ledger.close()
                assertNowhere(a.dir, canary, "A")
                assertNowhere(b.dir, canary, "B")
                assertTrue(Files.readAllLines(b.ledgerFile).none { it.contains("\"egress\":\"CLOUD\"") || it.contains("openrouter") }, "B holds no cloud row and never heard of the provider")
                assertTrue(Files.readAllLines(a.ledgerFile).any { it.contains("\"egress\":\"PEER\"") }, "A's requester rows for the peer attempt say PEER")
                for (tap in listOf(adir, bdir)) {
                    val lines = Files.readAllLines(tap.resolve("frames.jsonl"))
                    assertTrue(lines.size > 5, "the frame tap saw frames (non-vacuous): ${lines.size}")
                    val decoded = lines.map { l -> Regex("\"payloadB64\":\"([^\"]*)\"").find(l)?.groupValues?.get(1)?.let { String(java.util.Base64.getDecoder().decode(it), Charsets.ISO_8859_1) } ?: "" }
                    assertTrue(decoded.none { it.contains(canary) } && lines.none { it.contains(canary) }, "no frame carries the key")
                    assertTrue(decoded.none { it.contains("openrouter") && it.contains("llama-3.3-70b") }, "no frame names the cloud request")
                }
                assertFalse(b.svc.status().toString().contains("cloudMembers\":[{"), "B has no cloud member")
                Report.line("ProviderSeamTest tandem: peer attempt PEER + cloud attempt CLOUD on A; canary only in the mock's header log; frames A=${Files.readAllLines(adir.resolve("frames.jsonl")).size} B=${Files.readAllLines(bdir.resolve("frames.jsonl")).size} scanned")
            } finally { runCatching { a.svc.close() }; runCatching { b.svc.close() } }
        }
    }
}
