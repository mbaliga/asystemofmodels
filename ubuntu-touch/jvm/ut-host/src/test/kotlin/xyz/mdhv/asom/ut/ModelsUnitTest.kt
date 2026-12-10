package xyz.mdhv.asom.ut

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString

/** The pure parts of the model services: /proc/meminfo, the device profile, the CI-only argument gate and the node-frame codec. */
class ModelsUnitTest {
    private val meminfo = """
        MemTotal:        5906168 kB
        MemFree:          212340 kB
        MemAvailable:    2310004 kB
        HugePages_Total:       0
    """.trimIndent()

    @Test
    fun meminfoIsParsedToBytes() {
        val m = Meminfo.parse(meminfo)
        assertEquals(5906168L * 1024, m["MemTotal"])
        assertEquals(2310004L * 1024, m["MemAvailable"])
        assertEquals(0L, m["HugePages_Total"], "a line without a unit is a count, not kB")
    }

    @Test
    fun theMemoryProbeIsMemAvailableAndFailsClosedWhenUnreadable() {
        assertEquals(2310004L * 1024, UtMemoryProbe { Meminfo.parse(meminfo) }.availableBytes())
        assertEquals(0L, UtMemoryProbe { emptyMap() }.availableBytes(), "an unreadable /proc/meminfo must refuse every load, not guess")
    }

    @Test
    fun theProfileIsAPhoneOnUbuntuTouchWithTheAppsMemoryLimit() {
        val p = UtDeviceProfile.detect(Meminfo.parse(meminfo), "aarch64", 20_000_000_000L)
        assertEquals("phone", p.deviceClass)
        assertEquals("ubuntu-touch", p.os)
        assertEquals("aarch64", p.arch)
        assertEquals(5906168L * 1024, p.totalRamBytes)
        assertEquals(2310004L * 1024, p.availableAppBytes)
        assertEquals(20_000_000_000L, p.freeStorageBytes)
        assertEquals("x86_64", UtDeviceProfile.detect(emptyMap(), "amd64", 0).arch, "the lab x86_64 run is labelled x86_64, never aarch64")
        assertEquals("aarch64", UtDeviceProfile.detect(emptyMap(), "arm64", 0).arch)
    }

    @Test
    fun theStarterOfAUbuntuTouchPhoneIsQwen3_0_6bOnA6GbPhone() {
        val items = xyz.mdhv.asom.catalogue.OneClickCatalogue.list(
            xyz.mdhv.asom.catalogue.StarterCatalogue.load(), UtDeviceProfile.detect(Meminfo.parse(meminfo), "aarch64", 20_000_000_000L),
        )
        assertEquals("qwen3-0.6b", items.single { it.isStarter }.entry.id)
        assertTrue(items.none { it.entry.ciOnly }, "CI-only models are never offered by default")
    }

    @Test
    fun onlyTheExactCiFlagOpensTheCiOnlyGate() {
        assertEquals("stories15m", EngineSelfTestArgs.parse(listOf("--selftest-engine", "stories15m")))
        assertNull(EngineSelfTestArgs.parse(listOf("--selftest-engine")))
        assertNull(EngineSelfTestArgs.parse(listOf("--selftest-engine", "../x")))
        assertNull(EngineSelfTestArgs.parse(listOf("--selftest-engine=stories15m")))
        assertNull(EngineSelfTestArgs.parse(listOf("--profile=ut", "stories15m")))
        assertNull(UtArgs.parse(listOf("--selftest-engine", "stories15m")), "the ordinary parser never reaches it")
    }

    @Test
    fun everyNewNodeFrameRoundTripsThroughTheCodec() {
        val record = JObject(listOf("ts" to JInt(1), "provenance" to JString("served by this device/m")))
        val frames = listOf(
            NodeFrame.Catalogue(JObject(listOf("class" to JString("phone"))), listOf(JObject(listOf("id" to JString("m"))))),
            NodeFrame.DownloadProgress("m", 5, 10),
            NodeFrame.DownloadDone("m", DownloadResults.OK, "verified"),
            NodeFrame.EngineStatusReport(JObject(listOf("present" to xyz.mdhv.asom.manifest.json.JBool(true)))),
            NodeFrame.EngineVerified("m", true, listOf(JObject(listOf("id" to JString("C1")))), 123, ""),
            NodeFrame.EngineVerified("m", false, emptyList(), null, "x"),
            NodeFrame.GenerateToken("g1", "tok \"q\" \n"),
            NodeFrame.GenerateEnd("g1", record, 3, 4, 55, "stop"),
        )
        for (f in frames) {
            val line = FrameCodec.encode(f)
            val back = FrameCodec.decodeNode(line)
            assertTrue(back is Decoded.Ok<*>, "$f did not decode: $back")
            assertEquals(f, (back as Decoded.Ok<NodeFrame>).frame)
            assertTrue(line.none { it == '\n'.code.toByte() }, "one line")
        }
    }

    @Test
    fun aDownloadResultOutsideTheClosedVocabularyIsRefused() {
        val bad = """{"t":"download.done","modelId":"m","result":"maybe","detail":""}""".toByteArray()
        assertTrue(FrameCodec.decodeNode(bad) is Decoded.Bad)
    }
}
