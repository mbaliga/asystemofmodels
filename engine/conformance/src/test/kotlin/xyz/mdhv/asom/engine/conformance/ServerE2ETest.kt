package xyz.mdhv.asom.engine.conformance

import kotlin.test.Test

class ServerE2ETest {
    @Test
    fun `real AsomServer on an ephemeral 127 0 0 1 port serves stories15m with headers equal to the ledger row`() {
        Support.requireModel("stories15m")
        Support.requireModel("stories260k")
        ServerHarness(port = 0).use { runServerStory(it) }
    }
}

/**
 * Opt-in (-Pasom.e2e.port=11435): binds the REAL port, for the explicit 127.0.0.1:11435 proof. CI runs it once per runner in a
 * dedicated step. engine/conformance/build.gradle.kts EXCLUDES this class unless -Pasom.e2e.port is given, so it is never part
 * of the default engineTest run (and a run that does select it without the property fails instead of passing vacuously).
 */
class Port11435E2ETest {
    @Test
    fun `real AsomServer on the real port serves stories15m`() {
        val port = checkNotNull(System.getProperty("asom.e2e.port")?.toIntOrNull()) { "-Pasom.e2e.port is not set" }
        Support.requireModel("stories15m")
        ServerHarness(port = port).use {
            kotlin.test.assertEquals(port, it.boundPort)
            runServerStory(it)
        }
    }
}
