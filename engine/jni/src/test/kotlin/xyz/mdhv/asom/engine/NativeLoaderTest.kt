package xyz.mdhv.asom.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class NativeLoaderTest {
    private lateinit var tmp: File

    @BeforeTest
    fun setUp() {
        tmp = Files.createTempDirectory("loader-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private class FakeEnv(
        val props: MutableMap<String, String> = mutableMapOf("os.name" to "Linux", "os.arch" to "amd64", "user.home" to "/home/u"),
        val env: Map<String, String> = emptyMap(),
        val resources: Map<String, ByteArray> = emptyMap(),
        var info: String = "backends=CPU;features=AVX2=1",
    ) : LoaderEnv {
        val loaded = mutableListOf<String>()
        val libs = mutableListOf<String>()
        var backendDirSeen: String? = null
        var failOn: String? = null
        override fun property(name: String) = props[name]
        override fun getenv(name: String) = env[name]
        override fun loadAbsolute(path: String) {
            if (failOn != null && path.endsWith(failOn!!)) throw UnsatisfiedLinkError("boom $path")
            loaded += File(path).name
        }
        override fun loadLibrary(name: String) { libs += name }
        override fun resource(path: String): InputStream? = resources[path]?.let { ByteArrayInputStream(it) }
        override fun loadBackends(dir: String?): Int { backendDirSeen = dir; return 1 }
        override fun backendInfo() = info
    }

    private val order = listOf("libggml-base.so", "libggml.so", "libllama.so", "libasom_engine.so")

    /** Writes fake library files and a manifest into [dir]. */
    private fun stage(dir: File, names: List<String> = order + "libggml-cpu-x64.so", loadOrder: List<String> = order): NativeManifest {
        dir.mkdirs()
        val files = names.map { n ->
            val bytes = "content-of-$n".toByteArray()
            File(dir, n).writeBytes(bytes)
            NativeFile(n, NativeManifest.sha256(bytes))
        }
        val m = NativeManifest(lockCommit = "c".repeat(40), lockTree = "t".repeat(40), os = "linux", arch = "x86_64", files = files, loadOrder = loadOrder, backendDl = true)
        File(dir, NativeManifest.FILE_NAME).writeText(Json.encodeToString(NativeManifest.serializer(), m))
        return m
    }

    // ------------------------------------------------------------ plan decisions

    @Test
    fun `plan picks Android mode from the flag or java vendor`() {
        assertIs<LoadPlan.Android>(NativeLoaderCore(FakeEnv(), androidMode = true, backendDir = "/d").plan())
        val env = FakeEnv(); env.props["java.vendor"] = "The Android Project"
        assertIs<LoadPlan.Android>(NativeLoaderCore(env, false, "/d").plan())
    }

    @Test
    fun `plan prefers the lib dir property over the classpath`() {
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = "/some/dir"
        assertEquals(File("/some/dir"), assertIs<LoadPlan.Directory>(NativeLoaderCore(env, false, null).plan()).dir)
    }

    @Test
    fun `plan names the classpath platform from os and arch`() {
        fun plan(os: String, arch: String): String {
            val env = FakeEnv(); env.props["os.name"] = os; env.props["os.arch"] = arch
            return assertIs<LoadPlan.Classpath>(NativeLoaderCore(env, false, null).plan()).platform
        }
        assertEquals("linux-x86_64", plan("Linux", "amd64"))
        assertEquals("linux-aarch64", plan("Linux", "aarch64"))
        assertEquals("windows-x86_64", plan("Windows 11", "amd64"))
        assertEquals("windows-aarch64", plan("Windows 11", "aarch64"))
        assertEquals("macos-aarch64", plan("Mac OS X", "aarch64"))
        assertEquals("macos-x86_64", plan("Mac OS X", "x86_64"))
        val env = FakeEnv(); env.props["os.name"] = "Plan9"
        assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).plan() }
        val env2 = FakeEnv(); env2.props["os.arch"] = "riscv64"
        assertFailsWith<EngineUnavailable> { NativeLoaderCore(env2, false, null).plan() }
    }

    // ------------------------------------------------------------ directory loading

    @Test
    fun `directory mode verifies every file and loads in loadOrder only`() {
        stage(File(tmp, "lib"))
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        val r = NativeLoaderCore(env, false, null).load()
        assertEquals(order, env.loaded, "System.load in manifest loadOrder; the DL variant is not pre-loaded")
        assertEquals(File(tmp, "lib").absolutePath, env.backendDirSeen)
        assertNotNull(r.manifest)
    }

    @Test
    fun `loadOrder is honoured even when it differs from the files order`() {
        val reordered = listOf("libasom_engine.so", "libllama.so")
        stage(File(tmp, "lib"), names = listOf("libllama.so", "libasom_engine.so"), loadOrder = reordered)
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        NativeLoaderCore(env, false, null).load()
        assertEquals(reordered, env.loaded)
    }

    @Test
    fun `a tampered file fails verification before anything is loaded`() {
        stage(File(tmp, "lib"))
        File(tmp, "lib/libggml-cpu-x64.so").writeText("tampered") // a variant that is never pre-loaded still counts
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        val ex = assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }
        assertTrue("sha256 mismatch" in ex.reason, ex.reason)
        assertTrue(env.loaded.isEmpty())
    }

    @Test
    fun `a missing file, a missing manifest and a bad loadOrder are EngineUnavailable`() {
        val dir = File(tmp, "lib")
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = dir.path
        assertTrue("no native-manifest.json" in assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }.reason)
        stage(dir)
        File(dir, "libllama.so").delete()
        assertTrue("missing native file" in assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }.reason)
        stage(dir, loadOrder = listOf("not-listed.so"))
        assertTrue("loadOrder entry" in assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }.reason)
    }

    @Test
    fun `no CPU backend after loading is EngineUnavailable`() {
        stage(File(tmp, "lib"))
        val env = FakeEnv(info = "backends=;features="); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        assertEquals("no CPU backend", assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }.reason)
        val env2 = FakeEnv(info = "backends=CPUX;features="); env2.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        assertFailsWith<EngineUnavailable> { NativeLoaderCore(env2, false, null).load() }
        val env3 = FakeEnv(info = "backends=Metal,CPU;features="); env3.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path
        NativeLoaderCore(env3, false, null).load()
    }

    @Test
    fun `an UnsatisfiedLinkError becomes EngineUnavailable`() {
        stage(File(tmp, "lib"))
        val env = FakeEnv(); env.props[NativeLoaderCore.LIB_DIR_PROPERTY] = File(tmp, "lib").path; env.failOn = "libllama.so"
        val ex = assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }
        assertTrue("did not load" in ex.reason)
    }

    // ------------------------------------------------------------ Android

    @Test
    fun `Android mode loads the library by name then the backends from nativeLibraryDir`() {
        val env = FakeEnv()
        val r = NativeLoaderCore(env, androidMode = true, backendDir = "/data/app/lib/arm64").load()
        assertEquals(listOf("asom_engine"), env.libs)
        assertEquals("/data/app/lib/arm64", env.backendDirSeen)
        assertNull(r.libDir)
    }

    @Test
    fun `Android mode without backendDir is EngineUnavailable`() {
        assertTrue("backendDir" in assertFailsWith<EngineUnavailable> { NativeLoaderCore(FakeEnv(), true, null).load() }.reason)
    }

    // ------------------------------------------------------------ classpath extraction

    private fun resourcesFor(platform: String, names: List<String> = order + "libggml-cpu-x64.so", corrupt: String? = null): Map<String, ByteArray> {
        val prefix = "xyz/mdhv/asom/engine/native/$platform/"
        val stagedDir = File(tmp, "stage"); val m = stage(stagedDir, names)
        val out = mutableMapOf<String, ByteArray>()
        out[prefix + NativeManifest.FILE_NAME] = File(stagedDir, NativeManifest.FILE_NAME).readBytes()
        for (f in m.files) out[prefix + f.name] = if (f.name == corrupt) "evil".toByteArray() else File(stagedDir, f.name).readBytes()
        return out
    }

    @Test
    fun `classpath mode extracts to a cache dir keyed by the manifest and reuses it`() {
        val cache = File(tmp, "cache")
        val env = FakeEnv(resources = resourcesFor("linux-x86_64")); env.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = cache.path
        val r1 = NativeLoaderCore(env, false, null).load()
        assertEquals(order, env.loaded)
        val libDir = assertNotNull(r1.libDir)
        assertEquals(cache.absoluteFile, libDir.parentFile.absoluteFile)
        assertEquals(r1.manifest!!.cacheKey(), libDir.name)
        assertTrue(File(libDir, "libggml-cpu-x64.so").isFile)
        // second load reuses the verified directory (no temp dirs left behind)
        val stamp = File(libDir, "libllama.so").lastModified()
        val env2 = FakeEnv(resources = env.resources); env2.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = cache.path
        NativeLoaderCore(env2, false, null).load()
        assertEquals(stamp, File(libDir, "libllama.so").lastModified())
        assertEquals(listOf(libDir.name), cache.list()!!.toList())
    }

    @Test
    fun `classpath mode refuses a resource whose sha does not match the manifest`() {
        val cache = File(tmp, "cache")
        val env = FakeEnv(resources = resourcesFor("linux-x86_64", corrupt = "libllama.so")); env.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = cache.path
        val ex = assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }
        assertTrue("sha256 mismatch" in ex.reason)
        assertTrue(env.loaded.isEmpty())
        assertTrue(cache.list().orEmpty().isEmpty(), "no half-extracted directory remains")
    }

    @Test
    fun `classpath mode without resources for this platform says so`() {
        val env = FakeEnv(); env.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = File(tmp, "c").path
        assertTrue("no native engine for linux-x86_64" in assertFailsWith<EngineUnavailable> { NativeLoaderCore(env, false, null).load() }.reason)
    }

    @Test
    fun `a poisoned cache directory is replaced after verification fails`() {
        val cache = File(tmp, "cache")
        val resources = resourcesFor("linux-x86_64")
        val env = FakeEnv(resources = resources); env.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = cache.path
        val libDir = NativeLoaderCore(env, false, null).load().libDir!!
        File(libDir, "libllama.so").writeText("poison")
        // The poisoned dir fails verify and is replaced by a fresh verified extraction; the poisoned copy is never loaded.
        val env2 = FakeEnv(resources = resources); env2.props[NativeLoaderCore.CACHE_DIR_PROPERTY] = cache.path
        val again = NativeLoaderCore(env2, false, null).load().libDir!!
        assertEquals(libDir, again)
        assertTrue("content-of-libllama.so" == File(again, "libllama.so").readText())
        assertEquals(order, env2.loaded)
    }

    @Test
    fun `cache root follows the per-OS convention`() {
        fun root(os: String, env: Map<String, String> = emptyMap()): String {
            val e = FakeEnv(env = env); e.props["os.name"] = os
            return NativeLoaderCore(e, false, null).cacheRoot().path.replace('\\', '/')
        }
        assertEquals("/home/u/.cache/asom/engine", root("Linux"))
        assertEquals("/x/asom/engine", root("Linux", mapOf("XDG_CACHE_HOME" to "/x")))
        assertEquals("/home/u/Library/Caches/asom/engine", root("Mac OS X"))
        assertEquals("C:/L/asom/engine", root("Windows 11", mapOf("LOCALAPPDATA" to "C:/L")))
    }

    // ------------------------------------------------------------ manifest

    @Test
    fun `manifest problems are reported`() {
        val good = NativeManifest(lockCommit = "c", lockTree = "t", files = listOf(NativeFile("a.so", "0".repeat(64))), loadOrder = listOf("a.so"), backendDl = false)
        assertTrue(good.problems().isEmpty())
        assertTrue(good.copy(files = listOf(NativeFile("../a.so", "0".repeat(64))), loadOrder = listOf("../a.so")).problems().isNotEmpty())
        assertTrue(good.copy(files = listOf(NativeFile("a.so", "xyz"))).problems().isNotEmpty())
        assertTrue(good.copy(loadOrder = emptyList()).problems().isNotEmpty())
        assertTrue(good.copy(schema = "other").problems().isNotEmpty())
    }
}
