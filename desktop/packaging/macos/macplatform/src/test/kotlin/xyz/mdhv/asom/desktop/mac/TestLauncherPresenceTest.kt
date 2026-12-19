package xyz.mdhv.asom.desktop.mac

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.desktop.mac.fakes.FakeHelper
import xyz.mdhv.asom.desktop.mac.helper.Fields
import xyz.mdhv.asom.desktop.mac.helper.HValue
import xyz.mdhv.asom.desktop.mac.helper.Reply
import xyz.mdhv.asom.desktop.mac.presence.CpuLoadSource
import xyz.mdhv.asom.desktop.testkit.PresenceAbsentPlatform

/**
 * The CI two-process drivers need a lender that can leave ARMED on a hosted runner, where the console user was active a moment ago (CI 2026-12-17:
 * `waiting for: user-active; explicit-start; hold-down 600 s`). `MacTestLauncher` substitutes "nobody at the keyboard" by constructor injection. These tests prove the
 * substitution works, that the product rule alone does NOT serve in the same situation, and that nothing in the shipped sources can reach the substitution.
 */
class TestLauncherPresenceTest {
    private val activeUser = FakeHelper(handler = { r ->
        if (r.op == "presence.get") Reply.Success("presence.get", r.id, Fields.of("hidIdleMs" to HValue.I(1_000), "screenLocked" to HValue.B(false), "consoleUserIsSelf" to HValue.B(true))) else null
    })
    private val idleCpu = object : CpuLoadSource {
        override fun systemLoad() = 0.05
        override fun processLoad() = 0.01
    }

    private fun mac() = MacPlatform(helperTransport = activeUser, env = MacEnv("me", "/Users/me", emptyMap(), { "/tmp" }, { 501 }), options = MacOptions(null), cpu = idleCpu)

    /** Foreground mode like the CI drivers, a settled lender, two simulated minutes of 2 s evaluations. */
    private fun run(platform: xyz.mdhv.asom.desktop.DesktopPlatform): LenderState {
        val clock = FakeClock(1_000_000)
        val rt = NodeRuntime(platform, HostMode.FOREGROUND, NodeConfig(eligibleHoldMs = 0), clock)
        rt.enableLending()
        repeat(60) { clock.now += 2_000; rt.tick() }
        return rt.fsm.state
    }

    @Test
    fun `the product rule keeps a lender ARMED while the console user is active`() {
        assertEquals(LenderState.ARMED, run(mac()))
    }

    @Test
    fun `the test launcher's platform lets the same lender serve, and says what the real rule saw`() {
        assertEquals(LenderState.SERVING, run(PresenceAbsentPlatform(mac())))
    }

    @Test
    fun `no shipped source can reach the substitution, and the launcher stays in the test source set`() {
        val main = File(moduleDir(), "src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(main.size >= 22, "found only ${main.size} main sources")
        val hits = main.filter { f -> f.readText().let { "PresenceAbsentPlatform" in it || "MacTestLauncher" in it || "desktop.testkit" in it } }.map { it.name }
        assertTrue(hits.isEmpty(), "production sources reference the test substitution: $hits")
        assertTrue(File(moduleDir(), "src/test/kotlin/xyz/mdhv/asom/desktop/testkit/MacTestLauncher.kt").isFile)
        assertTrue(!File(moduleDir(), "src/main/kotlin/xyz/mdhv/asom/desktop/testkit").exists())
    }
}
