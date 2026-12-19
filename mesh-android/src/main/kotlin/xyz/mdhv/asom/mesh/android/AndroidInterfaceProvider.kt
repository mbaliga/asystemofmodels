package xyz.mdhv.asom.mesh.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider

/**
 * One Android `Network` as plain data, so that classification and fingerprinting are pure and unit-testable. [handle] is `Network.getNetworkHandle()`.
 */
data class AndroidNet(
    val handle: Long,
    val ifaceName: String,
    val wifi: Boolean,
    val ethernet: Boolean,
    val vpn: Boolean,
    val cellular: Boolean,
    val bluetooth: Boolean,
    val addresses: List<String>,
    val gatewayV4: String?,
    val dns: List<String>,
)

/**
 * The Android [InterfaceProvider] (S3_PLAN 4.6, Android row).
 *
 * - WIFI and ETHERNET are the LAN kinds. A VPN is offered as OVERLAY ONLY when the owner selected that tunnel ([overlaySelected]). CELLULAR is never offered at all:
 *   it is dropped here, so it cannot even appear in the Devices list, and a network that carries cellular next to Wi-Fi is judged by its Wi-Fi transport only when
 *   it does NOT also have the cellular transport.
 * - The fingerprint is `SHA-256(iface || gateway || DNS)` and is STATED WEAK: it collides on most consumer routers (everything is 192.168.1.1). Android therefore
 *   binds the confirmation to the `Network` HANDLE as well: the handle is folded into the fingerprint input, so a new `Network` (a reconnect, a roam to another
 *   access point, a re-created VPN) is a fingerprint change, `NetworkConfirmations` reports CHANGED, and the core closes the listener until the owner reconfirms with
 *   one tap. "Lend while charging" pauses meanwhile ([NetworkChangeWatch] says why).
 * - The `Iface.id` is the interface name (`wlan0`), the OS adapter identity; addresses are every non-loopback, non-link-local-v6 address of the link.
 */
object AndroidInterfaces {
    fun toIface(n: AndroidNet, overlaySelected: Boolean): Iface? {
        val kind = kindOf(n, overlaySelected) ?: return null
        val gw = n.gatewayV4
        val subnetKey = n.addresses.firstOrNull { it.count { c -> c == '.' } == 3 }?.substringBeforeLast('.') ?: ""
        val fp = if (gw != null) {
            // gateway slot of the core fingerprint: iface || gateway || DNS || network handle (the handle is what makes a re-created Network a change)
            Fingerprint.withGateway(kind, "${n.ifaceName}|$gw|${n.dns.sorted().joinToString(",")}|${n.handle}", null)
        } else {
            Fingerprint.noGateway(kind, "${n.ifaceName}|$subnetKey|${n.handle}")
        }
        return Iface(id = n.ifaceName, name = n.ifaceName, kind = kind, addresses = n.addresses, fingerprint = fp)
    }

    /** null = not offered (cellular, Bluetooth, an unselected VPN, anything else). */
    fun kindOf(n: AndroidNet, overlaySelected: Boolean): IfaceKind? = when {
        n.cellular -> null
        n.vpn -> if (overlaySelected) IfaceKind.OVERLAY else null
        n.wifi -> IfaceKind.WIFI
        n.ethernet -> IfaceKind.ETHERNET
        else -> null
    }
}

/** Reads the real networks from the `ConnectivityManager`; [overlaySelected] says whether the owner picked the VPN as the mesh overlay. */
class AndroidInterfaceProvider(
    context: Context,
    private val overlaySelected: () -> Boolean = { false },
) : InterfaceProvider {
    private val cm: ConnectivityManager = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    override fun list(): List<Iface> = nets().mapNotNull { AndroidInterfaces.toIface(it, overlaySelected()) }

    /** The current networks as data (also read by [NetworkChangeWatch] for the notification text). */
    fun nets(): List<AndroidNet> = cm.allNetworks.mapNotNull { net -> snapshot(net) }

    private fun snapshot(net: Network): AndroidNet? {
        val caps = cm.getNetworkCapabilities(net) ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        val name = lp.interfaceName ?: return null
        val addrs = lp.linkAddresses.map { it.address }.filter { usable(it) }.map { it.hostAddress!!.substringBefore('%') }
        val gw = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        return AndroidNet(
            handle = net.networkHandle, ifaceName = name,
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI), ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            bluetooth = caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH),
            addresses = addrs, gatewayV4 = gw, dns = lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') },
        )
    }

    private fun usable(a: InetAddress) = !a.isLoopbackAddress && !a.isMulticastAddress && !a.isAnyLocalAddress

    /**
     * `Network.bindSocket` for the interface of a confirmed network: a socket that is bound to the selected `Network` cannot leave on cellular, whatever the
     * default route does. See docs/s3/ANDROID.md "Errata": `:core:mesh`'s dialer opens its own `SocketChannel` and offers no pre-connect hook, so this binder
     * cannot yet be called from the dial path; the core's post-connect local-address check (ineligible = `local-address-ineligible`, nothing sent) is what
     * enforces the same rule today.
     */
    fun networkFor(ifaceId: String): Network? = cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == ifaceId }

    fun bindToConfirmed(ifaceId: String, socket: Socket): Boolean {
        val n = networkFor(ifaceId) ?: return false
        n.bindSocket(socket)
        return true
    }
}
