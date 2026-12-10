package xyz.mdhv.asom.desktop.testkit

import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.mac.MacOptions
import xyz.mdhv.asom.desktop.mac.MacPlatform
import xyz.mdhv.asom.desktop.mac.keys.KeyTierRequest

/**
 * TEST ONLY. The macOS host for the two-process mesh test on a hosted runner: the same `NodeMain` wiring as production (`NodeTestLauncher.launch`), with the file key tier
 * injected through the constructor (a hosted virtual machine has no usable Secure Enclave; no property, variable or launcher option can select this tier in a package) and the
 * unsigned dev state directory. It exists only in the test output of `:packaging:macos:macplatform`, never in a package (`check-no-testkit.py`).
 */
object MacTestLauncher {
    @JvmStatic fun main(args: Array<String>) {
        val platform = MacPlatform(options = MacOptions(teamId = null, keyTier = KeyTierRequest.FILE))
        exitProcess(NodeTestLauncher.launch(args, HostLookup.Found(platform)))
    }
}
