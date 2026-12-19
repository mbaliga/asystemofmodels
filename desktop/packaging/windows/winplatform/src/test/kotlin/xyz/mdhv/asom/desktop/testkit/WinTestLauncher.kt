package xyz.mdhv.asom.desktop.testkit

import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.governor.HostRules
import xyz.mdhv.asom.desktop.governor.HostRulesProvider
import xyz.mdhv.asom.desktop.governor.SettlesBeforeServing
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.desktop.win.WinOptions
import xyz.mdhv.asom.desktop.win.WinPlatform
import xyz.mdhv.asom.desktop.win.keys.KeyTierRequest
import xyz.mdhv.asom.desktop.win.presence.PresenceVerdict
import xyz.mdhv.asom.desktop.win.presence.WinRules

/**
 * TEST ONLY. The Windows host for the two-process mesh test on a hosted runner: the same `NodeMain` wiring as production (`NodeTestLauncher.launch`), with the DPAPI-wrapped file key
 * tier injected through the constructor. Two nodes of one Windows user would otherwise share the single user-scope CNG key `asom-nik-v1` and so one identity; a per-state-directory file
 * key gives each test node its own. The test network is the loopback adapter, which the Windows listener gate (an allow rule with the printed scopes and the NLM category Private
 * for the confirmed ADAPTER) cannot match, so this launcher answers the gate Open and nothing else; the gate itself is proven by `WinMeshGateTest` and `MeshWindowsIT`. No property, variable or launcher option can select this tier in a package. The CNG path has its own Windows-only test (`MeshWindowsIT`).
 * It exists only in the test output of `:packaging:windows:winplatform`, never in a package (`check-no-testkit.py`).
 */
private class GateOpenPlatform(private val real: WinPlatform) :
    DesktopPlatform by real, SettlesBeforeServing by real, xyz.mdhv.asom.desktop.governor.BlindGpuCounterIsBounded, HostRulesProvider {
    override fun meshListenerCheck(port: Int, confirmed: List<Iface>): MeshListenerCheck = MeshListenerCheck.Open

    /**
     * The REAL Windows rules (battery, battery saver) with one test-only change: the user-presence reader is replaced by "nobody at the keyboard". The product rule lends only after
     * 10 minutes without input (windows.md 2.1, WIN-PRES-1) and holds down 10 minutes after any presence signal (LP-2, not configurable below 600 s); a freshly booted hosted VM is
     * younger than that, and no CI config can shorten either, so the scenario could never leave ARMED on presence alone. The real verdict is printed to stderr so a run says what the
     * product rule saw; the rule itself is proven by `PresenceLawsTest` and `FixWindowsTest`.
     */
    override fun hostRules(config: NodeConfig, mode: HostMode): HostRules {
        val reader = real.presenceReader(mode)
        System.err.println("WinTestLauncher: real presence verdict at startup (replaced by 'absent' for the two-process scenario): ${reader.verdict().blocks}")
        return WinRules(config) { PresenceVerdict(emptyList()) }
    }
}

object WinTestLauncher {
    @JvmStatic fun main(args: Array<String>) {
        val platform = WinPlatform(options = WinOptions(keyTier = KeyTierRequest.FILE))
        exitProcess(NodeTestLauncher.launch(args, HostLookup.Found(GateOpenPlatform(platform))))
    }
}
