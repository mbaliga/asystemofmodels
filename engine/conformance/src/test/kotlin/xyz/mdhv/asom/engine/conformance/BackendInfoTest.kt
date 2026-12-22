package xyz.mdhv.asom.engine.conformance

import kotlin.test.Test
import kotlin.test.assertTrue
import xyz.mdhv.asom.engine.NativeLoader

/**
 * Prints what the loaded native engine reports (backends, CPU features, version). With -Pasom.expect.avx2=true (the
 * macos-15-intel runner) it also asserts that asom_backend_info reports AVX2: the explicit SSE42/AVX/AVX2/BMI2/FMA/F16C build
 * of the macos-x86_64-avx2 profile must really have AVX2 kernels, not a silent baseline.
 */
class BackendInfoTest {
    @Test
    fun `the engine reports a CPU backend and, when asked, AVX2`() {
        val loaded = NativeLoader.ensureLoaded()
        val info = loaded.backendInfo
        println("backend info (E4, VIRTUALIZED - NOT DEVICE EVIDENCE): $info")
        loaded.manifest?.let { println("native manifest: profile=${it.profile} backendDl=${it.backendDl} compiler=${it.compiler} files=${it.files.size} loadOrder=${it.loadOrder}") }
        assertTrue(Regex("backends=([^;]*,)?CPU(,[^;]*)?;").containsMatchIn(info), "no CPU backend in: $info")
        if (System.getProperty("asom.expect.avx2") == "true") {
            assertTrue("AVX2=1" in info, "AVX2 expected but not reported: $info")
        }
    }
}
