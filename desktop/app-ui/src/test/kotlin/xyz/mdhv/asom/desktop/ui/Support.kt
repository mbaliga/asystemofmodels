package xyz.mdhv.asom.desktop.ui

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.catalogue.download.TransportResponse
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.mesh.MeshPort
import xyz.mdhv.asom.inference.NoopEngine

internal object Support {
    val moduleDir: File = File(System.getProperty("asom.moduleDir") ?: error("asom.moduleDir not set"))
    val mainSrc: File = File(moduleDir, "src/main")

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun kotlinMainFiles(): List<File> = mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Files under the vendored Hyle packages: tokens, Argb. */
    fun isVendored(f: File): Boolean = f.invariantSeparatorsPath.contains("/com/asystemofcells/hyle/")

    /** A transport that fails the test if anything tries to touch the network. */
    class ExplodingTransport : Transport {
        @Volatile var calls = 0
        override fun get(url: java.net.URL, headers: Map<String, String>): TransportResponse {
            calls++
            throw java.io.IOException("the test forbids network access: ${url.host}")
        }
    }

    /** Services with a chosen device profile, NoopEngine and a transport that explodes on use. */
    fun servicesWith(profile: DeviceProfile, transport: Transport = ExplodingTransport(), allowCiOnly: Boolean = false): AppServices {
        val dirs = AppDirs(Files.createTempDirectory("asom-ui-test"))
        return AppServices(
            dirs = dirs,
            catalogue = StarterCatalogue.load(),
            profile = profile,
            wiring = EngineWiring(NoopEngine, "test: no native library"),
            ledger = JsonlLedgerSink.open(dirs.ledgerFile),
            transport = transport,
            allowCiOnly = allowCiOnly,
        )
    }

    /** Services over a fresh temp dir with NoopEngine: no native library, no network. */
    fun noopServices(allowCiOnly: Boolean = false): AppServices = AppServices.create(
        AppDirs(Files.createTempDirectory("asom-ui-test")),
        wiring = { EngineWiring(NoopEngine, "test: no native library") },
        allowCiOnly = allowCiOnly,
    )

    /** Services whose mesh model sits over [port] (null: the mesh is unavailable for [unavailable]). Polling is off; tests refresh the model themselves. */
    fun meshServices(port: MeshPort?, unavailable: String? = null, demo: Boolean = true, allowCiOnly: Boolean = false): AppServices {
        val dirs = AppDirs(Files.createTempDirectory("asom-ui-test"))
        return AppServices(
            dirs = dirs,
            catalogue = StarterCatalogue.load(),
            profile = DeviceProfile("desktop", "linux", "x86_64", 32L shl 30, 500L shl 30),
            wiring = EngineWiring(NoopEngine, "test: no native library"),
            ledger = JsonlLedgerSink.open(dirs.ledgerFile),
            transport = ExplodingTransport(),
            allowCiOnly = allowCiOnly,
            meshFactory = { s -> MeshViewModel.of(port, s.scope, unavailable, demo) },
        )
    }
}
