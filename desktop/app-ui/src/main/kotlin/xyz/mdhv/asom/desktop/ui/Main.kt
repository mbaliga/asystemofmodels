package xyz.mdhv.asom.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import java.io.File
import java.io.PrintStream
import kotlin.system.exitProcess
import org.jetbrains.skia.EncodedImageFormat
import xyz.mdhv.asom.desktop.NodeEnv

const val UI_VERSION = "asom-ui 0.0.0-scaffold (UNSIGNED, not for release)"

/** Renders [content] offscreen to a 1280x800 PNG. The first frames settle layout and font loading; the last is kept. */
internal fun renderPng(file: File, out: PrintStream, err: PrintStream, height: Int = 800, content: @Composable () -> Unit): Boolean {
    val scene = ImageComposeScene(width = 1280, height = height, density = Density(1f)) { content() }
    try {
        var image = scene.render(0L)
        for (i in 1..3) image = scene.render(i * 16_000_000L)
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: run {
            err.println("asom-ui: PNG encode failed for ${file.name}")
            return false
        }
        file.writeBytes(data.bytes)
        out.println("rendered ${file.path} (${file.length()} bytes)")
        return true
    } finally {
        scene.close()
    }
}

/**
 * Renders the six S1 screens into <dir>/<name>.png (exactly six: the S1 workflow counts them). Proves the Skiko natives load on
 * this OS and arch. Uses throw-away services in a temp dir, so nothing of the owner's is read or written.
 */
fun renderScreens(dir: File, out: PrintStream, err: PrintStream, services: AppServices = AppServices.temporary()): Int {
    dir.mkdirs()
    for (s in Screen.S1) {
        if (!renderPng(File(dir, "${s.name.lowercase()}.png"), out, err) { AsomApp(services, initial = s) }) return 1
    }
    return 0
}

/**
 * S3 screens over SYNTHETIC data (a `DemoMeshPort`; the screens print the banner): devices.png (the pairing window open), keys.png, status.png and, with a second model,
 * devices-windows.png (the host gate closed) and keys-macos.png (the D-S3-13 copy). Nothing is paired and no socket is opened.
 */
fun renderS3Screens(dir: File, out: PrintStream, err: PrintStream): Int {
    dir.mkdirs()
    run {
        fun services(platform: String): AppServices = AppServices.temporary(meshFactory = { s ->
            val port = DemoMeshPort(platform)
            MeshViewModel.of(port, s.scope, demo = true).also { it.shown = port.shownDemo() }
        })
        // Devices is long: it is rendered tall so the pairing card, the peer with its boxes, the advisor and the decisions are all in the picture
        val shots = listOf(
            Triple("devices", Screen.DEVICES, "linux"), Triple("keys", Screen.KEYS, "linux"), Triple("status", Screen.STATUS, "linux"),
            Triple("devices-windows", Screen.DEVICES, "windows"), Triple("keys-macos", Screen.KEYS, "macos"),
        )
        for ((name, screen, platform) in shots) {
            val s = services(platform)
            try {
                if (!renderPng(File(dir, "$name.png"), out, err, if (screen == Screen.DEVICES) 3200 else 800) { AsomApp(s, initial = screen) }) return 1
            } finally {
                s.close()
            }
        }
        return 0
    }
}

/** S2 screens: models.png, consent.png (the consent panel open), try.png, ledger.png, status.png. */
fun renderS2Screens(dir: File, out: PrintStream, err: PrintStream, services: AppServices): Int {
    dir.mkdirs()
    val consentId = services.models.items.firstOrNull { it.fit.ok }?.entry?.id
    val shots: List<Triple<String, Screen, String?>> = listOf(
        Triple("models", Screen.MODELS, null),
        Triple("consent", Screen.MODELS, consentId),
        Triple("try", Screen.TRY, null),
        Triple("ledger", Screen.LEDGER, null),
        Triple("status", Screen.STATUS, null),
    )
    for ((name, screen, consent) in shots) {
        services.models.decline()
        if (!renderPng(File(dir, "$name.png"), out, err) { AsomApp(services, initial = screen, initialConsent = consent) }) return 1
    }
    services.models.decline()
    return 0
}

fun engineStatusLine(services: AppServices): String {
    val w = services.wiring
    return if (w.engine.hasLocalEngine) "engine: ${w.info.name} ${w.info.engineCommit} ${w.info.backend}"
    else "engine: none (${ModelsController.NO_ENGINE})" + (w.unavailableReason?.let { ": $it" } ?: "")
}

fun main(args: Array<String>) {
    // the only process streams are NodeEnv's (desktop law T17(c))
    val env = NodeEnv.system()
    when {
        args.contains("--version") -> { env.out.println(UI_VERSION); return }
        args.contains("--engine-status") -> {
            val services = AppServices.temporary()
            env.out.println(engineStatusLine(services))
            services.close()
            exitProcess(0)
        }
        args.contains("--render-screens") -> {
            val i = args.indexOf("--render-screens")
            val dir = args.getOrNull(i + 1)
            if (dir == null) { env.err.println("usage: asom-ui --render-screens <dir> [--s2]"); exitProcess(2) }
            val services = AppServices.temporary()
            val code = when {
                args.contains("--s3") -> renderS3Screens(File(dir), env.out, env.err)
                args.contains("--s2") -> renderS2Screens(File(dir), env.out, env.err, services)
                else -> renderScreens(File(dir), env.out, env.err, services)
            }
            services.close()
            exitProcess(code)
        }
        args.isNotEmpty() -> { env.err.println("asom-ui: unknown argument: ${args[0]}"); exitProcess(2) }
    }
    val services = AppServices.create(AppDirs.resolve())
    services.meshModel.ensureOpenAsync()
    application {
        Window(onCloseRequest = { services.close(); exitApplication() }, title = "asom") { AsomApp(services) }
    }
}
