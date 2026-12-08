package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import java.io.File
import kotlin.system.exitProcess
import org.jetbrains.skia.EncodedImageFormat

const val UI_VERSION = "asom-ui 0.0.0-scaffold (UNSIGNED, not for release)"

/** Renders every screen offscreen into <dir>/<name>.png at 1280x800. Proves the Skiko natives load on this OS and arch. */
fun renderScreens(dir: File): Int {
    dir.mkdirs()
    for (s in Screen.entries) {
        val scene = ImageComposeScene(width = 1280, height = 800, density = Density(1f)) { AsomApp(initial = s) }
        try {
            // The first frames settle layout and font loading; render a few times and keep the last.
            var image = scene.render(0L)
            for (i in 1..3) image = scene.render(i * 16_000_000L)
            val data = image.encodeToData(EncodedImageFormat.PNG) ?: run {
                System.err.println("asom-ui: PNG encode failed for ${s.title}")
                return 1
            }
            val out = File(dir, "${s.name.lowercase()}.png")
            out.writeBytes(data.bytes)
            println("rendered ${out.path} (${out.length()} bytes)")
        } finally {
            scene.close()
        }
    }
    return 0
}

fun main(args: Array<String>) {
    when {
        args.contains("--version") -> { println(UI_VERSION); return }
        args.contains("--render-screens") -> {
            val i = args.indexOf("--render-screens")
            val dir = args.getOrNull(i + 1)
            if (dir == null) { System.err.println("usage: asom-ui --render-screens <dir>"); exitProcess(2) }
            exitProcess(renderScreens(File(dir)))
        }
        args.isNotEmpty() -> { System.err.println("asom-ui: unknown argument: ${args[0]}"); exitProcess(2) }
    }
    application {
        Window(onCloseRequest = ::exitApplication, title = "asom") { AsomApp() }
    }
}
