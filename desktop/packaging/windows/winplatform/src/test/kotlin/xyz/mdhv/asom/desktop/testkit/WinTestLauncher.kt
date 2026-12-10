package xyz.mdhv.asom.desktop.testkit

import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.governor.HostRulesProvider
import xyz.mdhv.asom.desktop.governor.SettlesBeforeServing
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.desktop.win.WinOptions
import xyz.mdhv.asom.desktop.win.WinPlatform
import xyz.mdhv.asom.desktop.win.keys.KeyTierRequest

/**
 * TEST ONLY. The Windows host for the two-process mesh test on a hosted runner: the same `NodeMain` wiring as production (`NodeTestLauncher.launch`), with the DPAPI-wrapped file key
 * tier injected through the constructor. Two nodes of one Windows user would otherwise share the single user-scope CNG key `asom-nik-v1` and so one identity; a per-state-directory file
 * key gives each test node its own. The test network is the loopback adapter, which the Windows listener gate (an allow rule with the printed scopes and the NLM category Private
 * for the confirmed ADAPTER) cannot match, so this launcher answers the gate Open and nothing else; the gate itself is proven by `WinMeshGateTest` and `MeshWindowsIT`. No property, variable or launcher option can select this tier in a package. The CNG path has its own Windows-only test (`MeshWindowsIT`).
 * It exists only in the test output of `:packaging:windows:winplatform`, never in a package (`check-no-testkit.py`).
 */
private class GateOpenPlatform(private val real: WinPlatform) :
    DesktopPlatform by real, HostRulesProvider by real, SettlesBeforeServing by real {
    override fun meshListenerCheck(port: Int, confirmed: List<Iface>): MeshListenerCheck = MeshListenerCheck.Open
}

object WinTestLauncher {
    @JvmStatic fun main(args: Array<String>) {
        val platform = WinPlatform(options = WinOptions(keyTier = KeyTierRequest.FILE))
        exitProcess(NodeTestLauncher.launch(args, HostLookup.Found(GateOpenPlatform(platform))))
    }
}
