package xyz.mdhv.asom.catalogue

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OneClickTest {
    private val starter = StarterCatalogue.load()

    @Test
    fun `specificity parses dashed os ids and arch suffixes`() {
        val ut = DeviceProfile("phone", "ubuntu-touch", "aarch64", 8L shl 30, 500L shl 30)
        assertEquals(2, OneClickCatalogue.specificity("phone:ubuntu-touch", ut))
        assertEquals(3, OneClickCatalogue.specificity("phone:ubuntu-touch-aarch64", ut))
        assertEquals(0, OneClickCatalogue.specificity("phone:ubuntu-touch-x86_64", ut))
        assertEquals(0, OneClickCatalogue.specificity("phone:ubuntu", ut))
        assertEquals(1, OneClickCatalogue.specificity("phone", ut))
        val mac = DeviceProfile("laptop", "macos", "aarch64", 16L shl 30, 500L shl 30)
        assertEquals(3, OneClickCatalogue.specificity("laptop:macos-aarch64", mac))
        assertEquals(2, OneClickCatalogue.specificity("laptop:macos", mac))
    }

    @Test
    fun `ubuntu touch phones get qwen3-0_6b as starter`() {
        for (gib in listOf(3L, 8L)) {
            val p = DeviceProfile("phone", "ubuntu-touch", "aarch64", gib shl 30, 50L shl 30)
            assertEquals("qwen3-0.6b", OneClickCatalogue.list(starter, p).firstOrNull { it.isStarter }?.entry?.id, "${gib}GiB")
        }
    }

    @Test
    fun `ram rule`() {
        assertEquals(1000L + 2048 * 10 + 300 * 1024 * 1024, RamRule.need(1000, 10, 2048))
        assertEquals(1024, RamRule.classNCtx("watch"))
        for (c in listOf("phone", "tablet", "handheld", "laptop", "desktop")) assertEquals(2048, RamRule.classNCtx(c))
        assertEquals(600, RamRule.permille("watch"))
        assertEquals(700, RamRule.permille("tablet"))
        assertEquals(750, RamRule.permille("laptop"))
        assertEquals(2 * RamRule.MIB, RamRule.roundUpToMiB(RamRule.MIB + 1))
        assertEquals(RamRule.MIB, RamRule.roundUpToMiB(RamRule.MIB))
    }

    @Test
    fun `starter catalogue has 13 rows and every one passes one-click validation`() {
        assertEquals(1, starter.version)
        assertEquals(13, starter.models.size)
        val r = OneClickCatalogue.validate(starter)
        assertEquals(emptyList(), r.rejected, "rejected: ${r.rejected}")
        assertEquals(13, r.valid.size)
    }

    @Test
    fun `starter shaSource split is 9 hashed and 4 hf-reported`() {
        val src = starter.models.groupBy { it.files.single().shaSource }.mapValues { it.value.size }
        assertEquals(mapOf<String?, Int>("hashed" to 9, "hf-reported" to 4), src)
        for (m in starter.models) {
            val f = m.files.single()
            assertEquals(if (f.bytes <= 1_073_741_824L) "hashed" else "hf-reported", f.shaSource, m.id)
            assertTrue(f.url.contains("/resolve/${f.revision}/"))
            assertEquals(listOf("huggingface.co", "*.hf.co"), f.hosts)
        }
    }

    @Test
    fun `ciOnly stories rows have no licence and are not one-click by default`() {
        for (id in listOf("stories260k", "stories15m")) {
            val m = starter.model(id)!!
            assertTrue(m.ciOnly)
            assertNull(m.licence)
        }
        val profile = DeviceProfile("desktop", "linux", "x86_64", 32L shl 30, 500L shl 30)
        assertFalse(OneClickCatalogue.list(starter, profile).any { it.entry.ciOnly })
        assertTrue(OneClickCatalogue.list(starter, profile, includeCiOnly = true).any { it.entry.id == "stories15m" })
    }

    @Test
    fun `starterFor matches the brief`() {
        fun sf(id: String) = starter.model(id)!!.oneClick?.starterFor
        assertEquals(listOf("watch:watchos"), sf("smollm2-135m-instruct-q4km"))
        assertEquals(listOf("watch:wearos"), sf("smollm2-360m-instruct-q8"))
        assertEquals(listOf("phone:ubuntu-touch"), sf("qwen3-0.6b"))
        assertEquals(listOf("phone", "tablet", "laptop:macos-x86_64"), sf("qwen3-1.7b"))
        assertEquals(listOf("handheld", "laptop"), sf("qwen3-4b"))
        assertEquals(listOf("desktop", "laptop:macos-aarch64", "desktop:macos-aarch64"), sf("qwen3-8b"))
        assertEquals(emptyList(), sf("qwen2.5-0.5b-instruct-q4km"))
        assertEquals(emptyList(), sf("smollm2-1.7b-instruct-q4km"))
        assertNull(sf("qwen3-embedding-0.6b"))
        assertEquals(listOf("desktop"), starter.model("qwen3-14b")!!.deviceClasses)
        assertEquals("embedding", starter.model("qwen3-embedding-0.6b")!!.kind)
    }

    @Test
    fun `fake Llama-70B in the v1 fixture is rejected and never one-clickable`() {
        val v1 = CatalogueParser.parse(File("../../fixtures/catalogue.v1.json").readText())
        val r = OneClickCatalogue.validate(v1)
        val rej = r.rejected.single { it.id == "llama-3.3-70b" }
        assertTrue(rej.reasons.any { it.contains("licence") })
        assertTrue(rej.reasons.any { it.contains("resolve") })
        assertTrue(rej.reasons.any { it.contains("kvBytesPerToken") })
        assertTrue(r.valid.isEmpty())
        val profile = DeviceProfile("desktop", "linux", "x86_64", 256L shl 30, 1000L shl 30)
        assertTrue(OneClickCatalogue.list(v1, profile).isEmpty())
    }

    @Test
    fun `v1 fixture still parses unchanged and old json has defaults`() {
        val v1 = CatalogueParser.parse(File("../../fixtures/catalogue.v1.json").readText())
        val m = v1.model("llama-3.3-70b")!!
        assertEquals(false, m.ciOnly)
        assertNull(m.licence)
        assertEquals(emptyList(), m.deviceClasses)
        assertNull(m.files.single().revision)
        assertEquals(emptyList(), m.files.single().hosts)
    }

    @Test
    fun `unknown keys stay ignored and violations never fail the parse`() {
        val raw = """{"version":1,"updatedAt":"x","providers":[],"models":[{"id":"m","family":"f","kind":"chat","future":1,
            "licence":"GPL-3.0-only","oneClick":{"starterFor":["phone"],"order":1,"x":2},
            "files":[{"url":"http://evil/main/x","sha256":"zz","bytes":1,"newField":true}]}]}"""
        val cat = CatalogueParser.parse(raw)
        val r = OneClickCatalogue.validate(cat)
        assertEquals(1, r.rejected.size)
        val reasons = r.rejected.single().reasons
        assertTrue(reasons.any { it.contains("licence") })
        assertTrue(reasons.any { it.contains("https") })
        assertTrue(reasons.any { it.contains("sha256") })
        assertTrue(reasons.any { it.contains("format") })
        assertTrue(reasons.any { it.contains("hosts") })
    }

    private fun mutate(f: (ModelEntry) -> ModelEntry): List<String> {
        val m = f(starter.model("qwen3-0.6b")!!)
        return OneClickCatalogue.reasonsFor(m)
    }

    private fun ModelEntry.withFile(g: (ModelFile) -> ModelFile) = copy(files = listOf(g(files.single())))

    @Test
    fun `each one-click rule rejects independently`() {
        assertTrue(mutate { it.copy(licence = "Llama-3.3") }.any { it.contains("licence") })
        assertTrue(mutate { it.copy(licence = "MIT") }.isEmpty())
        assertTrue(mutate { it.withFile { f -> f.copy(url = f.url.replace("/resolve/${f.revision}/", "/resolve/main/")) } }
            .any { it.contains("resolve") })
        assertTrue(mutate { it.withFile { f -> f.copy(url = f.url.replace("huggingface.co", "example.com")) } }
            .any { it.contains("huggingface.co") })
        assertTrue(mutate { it.withFile { f -> f.copy(url = f.url.replace("https:", "http:")) } }.any { it.contains("https") })
        assertTrue(mutate { it.withFile { f -> f.copy(revision = "A".repeat(40)) } }.isNotEmpty())
        assertTrue(mutate { it.withFile { f -> f.copy(revision = "b".repeat(40)) } }.any { it.contains("resolve") })
        assertTrue(mutate { it.withFile { f -> f.copy(sha256 = f.sha256.uppercase()) } }.any { it.contains("sha256") })
        assertTrue(mutate { it.withFile { f -> f.copy(bytes = 0) } }.any { it.contains("bytes") })
        assertTrue(mutate { it.withFile { f -> f.copy(format = "safetensors") } }.any { it.contains("format") })
        assertTrue(mutate { it.withFile { f -> f.copy(hosts = emptyList()) } }.any { it.contains("hosts") })
        assertTrue(mutate { it.withFile { f -> f.copy(kvBytesPerToken = null) } }.any { it.contains("kvBytesPerToken") })
        assertTrue(mutate { it.copy(minRamBytes = it.minRamBytes!! - RamRule.MIB) }.any { it.contains("minRamBytes") })
    }

    @Test
    fun `host patterns`() {
        val pats = listOf("huggingface.co", "*.hf.co")
        assertTrue(HostPattern.matches("huggingface.co", pats))
        assertTrue(HostPattern.matches("us.aws.cdn.hf.co", pats))
        assertTrue(HostPattern.matches("US.AWS.CDN.HF.CO", pats))
        assertFalse(HostPattern.matches("hf.co", pats))
        assertFalse(HostPattern.matches("evilhf.co", pats))
        assertFalse(HostPattern.matches("hf.co.evil.com", pats))
        assertFalse(HostPattern.matches("huggingface.co.evil.com", pats))
    }

    @Test
    fun `compiled-in resource is byte-equal to the committed fixture`() {
        val file = File("../../fixtures/catalogue.starter.v1.json").readBytes()
        assertContentEquals(file, StarterCatalogue.rawBytes())
    }

    @Test
    fun `merge refuses an id clash and keeps providers`() {
        val v1 = CatalogueParser.parse(File("../../fixtures/catalogue.v1.json").readText())
        val merged = CatalogueMerge.withStarter(v1, starter)
        assertEquals(v1.models.size + 13, merged.models.size)
        assertEquals(v1.providers, merged.providers)
        assertFailsWith<CatalogueValidationException> { CatalogueMerge.withStarter(merged, starter) }
    }

    @Test
    fun `a downloaded file is accepted only on the compiled-in sha256`() {
        val real = starter.model("qwen3-0.6b")!!
        assertEquals(real, StarterCatalogue.requirePinned(real))
        val forged = real.withFile { it.copy(sha256 = "0".repeat(64)) }
        assertFailsWith<IllegalArgumentException> { StarterCatalogue.requirePinned(forged) }
        val remoteOnly = real.copy(id = "remote-only")
        assertNotNull(StarterCatalogue.requirePinned(remoteOnly))
    }
}
