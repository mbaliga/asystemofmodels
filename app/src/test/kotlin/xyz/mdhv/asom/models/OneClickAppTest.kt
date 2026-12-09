package xyz.mdhv.asom.models

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.CiGate
import xyz.mdhv.asom.catalogue.CatalogueMerge
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.device.AndroidDevice
import xyz.mdhv.asom.engine.EngineHost
import xyz.mdhv.asom.engine.EngineUnavailable
import xyz.mdhv.asom.engine.LlamaLocalEngine
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.engine.MemoryProbe
import xyz.mdhv.asom.inference.NoopEngine
import xyz.mdhv.asom.inference.conformance.CheckResult
import xyz.mdhv.asom.inference.conformance.CheckStatus

/** JVM tests of the S2 app logic that needs no device: engine selection, device classes, consent wording, CI gating. */
class OneClickAppTest {
    private fun fixture(): File =
        listOf("src/main/assets/catalogue.v1.json", "app/src/main/assets/catalogue.v1.json", "../fixtures/catalogue.v1.json", "fixtures/catalogue.v1.json")
            .map(::File).first { it.isFile }

    private val merged by lazy {
        CatalogueMerge.withStarter(CatalogueParser.parse(fixture().readText()), StarterCatalogue.load())
    }

    private fun phone(totalGb: Long = 8, freeGb: Long = 20) = DeviceProfile(
        deviceClass = "phone", os = "android", arch = "aarch64",
        totalRamBytes = totalGb shl 30, freeStorageBytes = freeGb shl 30, availableAppBytes = (totalGb shl 30) / 2,
    )

    @Test
    fun `a build without the native library runs NoopEngine and says so`() {
        // The real constructor path: no libasom_engine.so on this classpath, so the loader fails and the app degrades.
        val sel = EngineHost.select {
            LlamaLocalEngine(ModelLayout(File("build/none")), { merged }, MemoryProbe { 1L shl 30 })
        }
        assertEquals(NoopEngine, sel.engine)
        assertFalse(sel.native)
        assertEquals("No local engine in this build", sel.status)
        assertNotNull(sel.reason)
    }

    @Test
    fun `a loader failure of any kind selects NoopEngine`() {
        assertEquals(NoopEngine, EngineHost.select { throw EngineUnavailable("no CPU backend") }.engine)
        assertEquals(NoopEngine, EngineHost.select { throw UnsatisfiedLinkError("asom_engine") }.engine)
    }

    @Test
    fun `the merged catalogue has no id clash and lists the starter on a phone`() {
        val items = OneClickCatalogue.list(merged, phone())
        assertTrue(items.isNotEmpty())
        assertEquals("qwen3-1.7b", items.single { it.isStarter }.entry.id)
    }

    @Test
    fun `CI-only models are listed only when allowed`() {
        assertTrue(OneClickCatalogue.list(merged, phone()).none { it.entry.ciOnly })
        val withCi = OneClickCatalogue.list(merged, phone(), includeCiOnly = true)
        assertTrue(withCi.any { it.entry.id == "stories15m" })
        assertTrue(withCi.none { it.isStarter && it.entry.ciOnly })
    }

    @Test
    fun `the CI-only gate is never open in a release build`() {
        assertTrue(CiGate.allowCiOnly(debugBuild = true, argument = "true"))
        assertFalse(CiGate.allowCiOnly(debugBuild = true, argument = "false"))
        assertFalse(CiGate.allowCiOnly(debugBuild = true, argument = null))
        assertFalse(CiGate.allowCiOnly(debugBuild = false, argument = "true"))
    }

    @Test
    fun `phone versus tablet is the 600 dp smallest width`() {
        assertEquals("phone", AndroidDevice.deviceClass(599))
        assertEquals("tablet", AndroidDevice.deviceClass(600))
        assertEquals("aarch64", AndroidDevice.arch("arm64-v8a"))
        assertEquals("x86_64", AndroidDevice.arch("x86_64"))
        assertEquals("armv7", AndroidDevice.arch("armeabi-v7a"))
    }

    @Test
    fun `emulator detection reads the build properties`() {
        assertTrue(AndroidDevice.looksLikeEmulator("ranchu", "google/sdk_gphone64_x86_64/emu64xa:14/x", "sdk_gphone64_x86_64", "sdk_gphone64_x86_64"))
        assertTrue(AndroidDevice.looksLikeEmulator("goldfish", null, null, null))
        assertFalse(AndroidDevice.looksLikeEmulator("qcom", "google/panther/panther:14/x", "panther", "Pixel 7"))
    }

    @Test
    fun `the consent sheet states bytes licence hosts checksum source and fit numbers`() {
        val items = OneClickCatalogue.list(merged, phone(), includeCiOnly = true)
        val hashed = ModelPresentation.consent(items.single { it.entry.id == "smollm2-360m-instruct-q8" }, phone(), wifiOnly = true)
        assertEquals("verified by asom project", hashed.checksum)
        assertEquals("Apache-2.0", hashed.licence)
        assertEquals("model author", hashed.publisher)
        assertEquals("huggingface.co and its download CDN *.hf.co, e.g. us.aws.cdn.hf.co", hashed.hosts)
        assertTrue(hashed.wifiOnly && hashed.canDownload)
        assertEquals("HF-reported", ModelPresentation.consent(items.single { it.entry.id == "qwen3-1.7b" }, phone(), true).checksum)
        assertEquals("third-party build", ModelPresentation.consent(items.single { it.entry.id == "smollm2-135m-instruct-q4km" }, phone(), true).publisher)
    }

    @Test
    fun `a model that does not fit cannot be downloaded and says why`() {
        val tiny = phone(totalGb = 1, freeGb = 20)
        val item = OneClickCatalogue.list(merged, tiny).single { it.entry.id == "qwen3-1.7b" }
        assertFalse(item.fit.ok)
        assertFalse(ModelPresentation.consent(item, tiny, true).canDownload)
        assertTrue(ModelPresentation.fitLine(item).startsWith("does not fit"))
    }

    @Test
    fun `Load and verify shows C1 to C3 and C7, and C6 only for an instruct model`() {
        fun r(id: String, s: CheckStatus = CheckStatus.PASS) = CheckResult(id, s, "d", 1)
        val all = listOf("C1", "C2", "C3", "C4a", "C4b", "C5", "C6", "C7").map(::r)
        assertEquals(listOf("C1", "C2", "C3", "C7"), ModelPresentation.verifyChecks(all, instruct = false).map { it.id })
        assertEquals(listOf("C1", "C2", "C3", "C6", "C7"), ModelPresentation.verifyChecks(all, instruct = true).map { it.id })
        assertTrue(ModelPresentation.verifyPassed(all, instruct = true))
        assertFalse(ModelPresentation.verifyPassed(all.map { if (it.id == "C3") r("C3", CheckStatus.FAIL) else it }, instruct = false))
        assertEquals("EMULATOR EVIDENCE", ModelPresentation.evidenceLabel(true))
    }

    @Test
    fun `the Try client builds a local-only stream request and reads SSE deltas`() {
        val body = LocalChatClient.requestBody("stories15m", "hi \"there\"")
        assertTrue(body.contains("\"stream\":true") && body.contains("\"model\":\"stories15m\""))
        assertEquals("Hel", LocalChatClient.deltaOf("""data: {"choices":[{"index":0,"delta":{"content":"Hel"},"finish_reason":null}]}"""))
        assertNull(LocalChatClient.deltaOf("data: [DONE]"))
        assertNull(LocalChatClient.deltaOf("""data: {"choices":[{"index":0,"delta":{"role":"assistant","content":""}}]}"""))
        assertNull(LocalChatClient.deltaOf(": keep-alive"))
    }
}
