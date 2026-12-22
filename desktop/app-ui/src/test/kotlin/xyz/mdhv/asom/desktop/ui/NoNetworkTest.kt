package xyz.mdhv.asom.desktop.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** asom-node binds no socket until D23/D25, and the UI must not open one either. */
class NoNetworkTest {
    @Test fun mainSourcesImportNoNetworkApi() {
        val banned = Regex("""import\s+(java\.net\.Socket|java\.net\.http|java\.net\.HttpURLConnection|java\.net\.ServerSocket|java\.net\.URL\b|io\.ktor\.client|io\.ktor\.server|okhttp3)""")
        val bad = Support.kotlinMainFiles().filter { banned.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList<String>(), bad)
    }
}
