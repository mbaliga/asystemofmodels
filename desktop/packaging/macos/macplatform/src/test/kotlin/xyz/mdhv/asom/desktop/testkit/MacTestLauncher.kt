package xyz.mdhv.asom.desktop.testkit

import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.PartiallyImplemented
import xyz.mdhv.asom.desktop.governor.HostRules
import xyz.mdhv.asom.desktop.governor.HostRulesProvider
import xyz.mdhv.asom.desktop.governor.SettlesBeforeServing
import xyz.mdhv.asom.desktop.mac.MacOptions
import xyz.mdhv.asom.desktop.mac.MacPlatform
import xyz.mdhv.asom.desktop.mac.keys.KeyTierRequest
import xyz.mdhv.asom.desktop.mac.presence.MacPresenceVerdict
import xyz.mdhv.asom.desktop.mac.presence.MacRules

/**
 * TEST ONLY. The real macOS rules (battery, Low Power Mode) with one change: the user-presence reader is replaced by "nobody at the keyboard". The product rule lends only after 10
 * minutes of HID idle time or a locked screen (macos.md 2.1, MAC-PRES-1) and holds down 10 minutes after any presence signal (LP-2, not configurable below 600 s); in the foreground mode
 * the node also needs an explicit start after a presence signal. A hosted runner has a console session and a boot younger than that, so the scenario could never leave ARMED on presence
 * alone (CI 2026-12-17: `waiting for: user-active; explicit-start; hold-down 600 s`). The real verdict is printed to stderr so a run says what the product rule saw; the rule itself is
 * proven by `PresenceLawsTest`. The substitution exists only here (constructor injection, like the file key tier): no property, variable or launcher option reaches it in a package.
 */
internal class PresenceAbsentPlatform(private val real: MacPlatform) : DesktopPlatform by real, PartiallyImplemented by real, SettlesBeforeServing, HostRulesProvider {
    override fun hostRules(config: NodeConfig, mode: HostMode): HostRules {
        System.err.println("MacTestLauncher: real presence verdict at startup (replaced by 'absent' for the two-process scenario): ${real.presenceVerdict().blocks}")
        return MacRules(config) { MacPresenceVerdict(emptyList()) }
    }
}

/**
 * TEST ONLY. The macOS host for the two-process mesh test on a hosted runner: the same `NodeMain` wiring as production (`NodeTestLauncher.launch`), with the file key tier
 * injected through the constructor (a hosted virtual machine has no usable Secure Enclave; no property, variable or launcher option can select this tier in a package), the
 * unsigned dev state directory, and the presence rule replaced by [PresenceAbsentPlatform]. It exists only in the test output of `:packaging:macos:macplatform`, never in a
 * package (`check-no-testkit.py`).
 */
object MacTestLauncher {
    @JvmStatic fun main(args: Array<String>) {
        val platform = MacPlatform(options = MacOptions(teamId = null, keyTier = KeyTierRequest.FILE))
        exitProcess(NodeTestLauncher.launch(args, HostLookup.Found(PresenceAbsentPlatform(platform))))
    }
}
