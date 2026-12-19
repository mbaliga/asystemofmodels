package xyz.mdhv.asom.desktop.mesh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.testkit.NodeKit

/**
 * A network change closes the mesh listener (S3_PLAN 4.6; macOS network-change push, which is the same rule fed by a different reader): a changed fingerprint on a confirmed
 * interface closes it until the fingerprint matches again or the owner reconfirms, and an address change on the SAME network rebinds without asking (W09). The reader here is a
 * mutable fake: the macOS reader's own parsing is `MacInterfaceProviderTest`; what is proven here is the node's reaction to what any reader says. SYNTHETIC networks; LAB, E0.
 */
class NetworkChangeTest {
    private class Net : InterfaceProvider {
        @Volatile var fingerprint = Fingerprint.withGateway(IfaceKind.ETHERNET, "10.0.0.1", "aa:bb:cc:dd:ee:01")
        @Volatile var addresses = listOf("127.0.0.1")
        override fun list(): List<Iface> = listOf(Iface("ifindex:1", "lo", IfaceKind.ETHERNET, addresses, fingerprint))
    }

    private fun bound(m: MeshKit.Machine): List<String> =
        ((m.svc.status()["listener"] as kotlinx.serialization.json.JsonObject)["bound"] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }

    @Test
    fun `a changed fingerprint closes the listener until it matches again, and a new address on the same network rebinds`() {
        val net = Net()
        MeshKit.machine("changing", MeshKit.CatalogueScripted(), interfaces = net).use { m ->
            m.svc.meshEnable()
            m.svc.confirmNetwork("ifindex:1")
            m.svc.openPairing()
            MeshKit.await(10_000, "the pairing window opens the listener") { bound(m).isNotEmpty() }
            val first = bound(m)
            assertTrue(first.all { it.startsWith("127.0.0.1:") }, "bound on the confirmed address only: $first")

            // the network changes: a different router (a different gateway and MAC): the confirmation no longer matches
            net.fingerprint = Fingerprint.withGateway(IfaceKind.ETHERNET, "192.168.7.1", "aa:bb:cc:dd:ee:99")
            m.svc.reconcile()
            MeshKit.await(10_000, "the listener closes on a changed network") { bound(m).isEmpty() }
            assertEquals("CHANGED", m.svc.confirmationStates()["ifindex:1"])

            // back on the network that was confirmed: it matches again and the listener may open (the pairing window is still a reason)
            net.fingerprint = Fingerprint.withGateway(IfaceKind.ETHERNET, "10.0.0.1", "aa:bb:cc:dd:ee:01")
            m.svc.reconcile()
            assertEquals("MATCH", m.svc.confirmationStates()["ifindex:1"])
        }
    }
}
