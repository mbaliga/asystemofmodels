package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.NodeVersion

/** Facts available in-process. Reading them starts nothing: no server, no socket, no network connection. */
data class StatusFacts(
    val os: String,
    val arch: String,
    val jvm: String,
    val hostModule: String,
    val nodeVersion: String,
) {
    companion object {
        fun read(): StatusFacts {
            val host = when (val l = HostFinder.find()) {
                is HostLookup.Found -> "found (${l.platform.id})"
                HostLookup.None -> "none on the classpath"
                is HostLookup.Ambiguous -> "ambiguous (${l.ids.joinToString()})"
            }
            return StatusFacts(
                os = "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
                arch = System.getProperty("os.arch") ?: "unknown",
                jvm = "${System.getProperty("java.vendor")} ${System.getProperty("java.version")}",
                hostModule = host,
                nodeVersion = NodeVersion.STRING,
            )
        }
    }
}

@Composable
private fun ScreenFrame(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(HyleSeam.space6).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(HyleSeam.space4),
    ) {
        Text(title, style = HyleSeam.title, modifier = Modifier.testTag("title"))
        content()
    }
}

@Composable
private fun Fact(name: String, value: String) {
    Column {
        Text(name, style = HyleSeam.label)
        Text(value, style = HyleSeam.body)
    }
}

@Composable
fun StatusScreen(facts: StatusFacts = StatusFacts.read()) = ScreenFrame("Status") {
    Fact("Operating system", facts.os)
    Fact("Architecture", facts.arch)
    Fact("JVM", facts.jvm)
    Fact("Host module", facts.hostModule)
    Fact("Node core", facts.nodeVersion)
    Text("No local engine yet", style = HyleSeam.heading, modifier = Modifier.testTag("no-engine"))
}

@Composable
fun ModelsScreen() = ScreenFrame("Models") {
    Text("One-click models arrive in step 2", style = HyleSeam.body)
}

@Composable
fun DevicesScreen() = ScreenFrame("Devices") {
    Text("Pairing and the mesh arrive in step 3", style = HyleSeam.body)
    Text("Where a model runs", style = HyleSeam.label)
    ProvenanceKind.entries.forEach { ProvenanceBadge(it) }
}

@Composable
fun BenchScreen() = ScreenFrame("Bench") {
    Text("The benchmark arrives in step 4", style = HyleSeam.body)
}

@Composable
fun LedgerScreen() = ScreenFrame("Ledger") {
    // node-core exposes no side-effect-free ledger read API, so there is nothing to show yet.
    Text("No network events yet", style = HyleSeam.body)
}

private fun resourceText(path: String): String? =
    object {}.javaClass.classLoader.getResourceAsStream(path)?.use { String(it.readBytes(), Charsets.UTF_8) }

@Composable
fun AboutScreen() = ScreenFrame("About") {
    Fact("Hyle design system commit", "f2d9d47")
    Fact("Build", resourceText("asom-ui-build.txt")?.trim()?.ifEmpty { null } ?: "unknown")
    Text("Hyle Grotesk Classic", style = HyleSeam.heading)
    listOf(
        "Light" to FontWeight.Light,
        "Regular" to FontWeight.Normal,
        "Medium" to FontWeight.Medium,
        "Bold" to FontWeight.Bold,
    ).forEach { (name, weight) ->
        Text("$name: The quick brown fox jumps over the lazy dog 0123456789", style = HyleSeam.body.copy(fontWeight = weight))
    }
    Text("SIL Open Font License 1.1", style = HyleSeam.label, modifier = Modifier.testTag("ofl"))
    Text(resourceText("hyle/fonts/LICENSE-NOTE.txt") ?: "LICENSE-NOTE.txt missing", style = HyleSeam.body)
}
