package xyz.mdhv.asom.desktop.mac.net

import java.net.Inet4Address
import xyz.mdhv.asom.desktop.mac.exec.ProcessRunner
import xyz.mdhv.asom.desktop.mac.exec.SystemProcessRunner
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider

/** Parsers for the read-only tools of the mesh interface reader. They read shapes (a dotted quad after `gateway:`, a MAC after `at`), not localised sentences. SYNTHETIC samples in the tests. */
object MacNetText {
    private val GATEWAY = Regex("^\\s*gateway:\\s*(\\d{1,3}(?:\\.\\d{1,3}){3})\\s*$", RegexOption.MULTILINE)
    private val IFACE = Regex("^\\s*interface:\\s*([a-z]{1,8}[0-9]{1,4})\\s*$", RegexOption.MULTILINE)
    private val ARP = Regex("\\bat\\s+([0-9a-fA-F]{1,2}(?::[0-9a-fA-F]{1,2}){5})\\s+on\\s+([a-z]{1,8}[0-9]{1,4})\\b")

    /** (gateway address, interface) of `route -n get ... default`, or null when there is no gateway (an on-link default or no route). */
    fun defaultRoute(text: String): Pair<String, String?>? {
        val gw = GATEWAY.find(text)?.groupValues?.get(1) ?: return null
        if (gw.split('.').any { (it.toIntOrNull() ?: 256) > 255 }) return null
        return gw to IFACE.find(text)?.groupValues?.get(1)
    }

    /** The MAC of `arp -n <ip>` as `aa:bb:cc:dd:ee:ff` (macOS prints octets without leading zeros: `a:b:c:d:e:f`), or null for `no entry` or an incomplete entry. */
    fun arpMac(text: String): String? {
        val m = ARP.find(text) ?: return null
        val mac = m.groupValues[1].split(':').joinToString(":") { it.lowercase().padStart(2, '0') }
        return mac.takeIf { it != "00:00:00:00:00:00" && it != "ff:ff:ff:ff:ff:ff" }
    }

    fun subnetOf(address: Inet4Address, prefix: Int): String? {
        if (prefix !in 1..32) return null
        var v = 0L
        for (x in address.address) v = (v shl 8) or (x.toLong() and 0xff)
        val mask = if (prefix == 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val n = v and mask
        return "${(n shr 24) and 0xff}.${(n shr 16) and 0xff}.${(n shr 8) and 0xff}.${n and 0xff}/$prefix"
    }
}

/** The gateway the last read found for an interface. Never serialised. */
class MacNetFacts(val gatewayIp: String?, val gatewayMac: String?, val port: HardwarePort)

/**
 * The macOS reader of network interfaces for the mesh (S3_PLAN 4.6). The kind is the system's hardware port (`networksetup -listallhardwareports`: Wi-Fi, Ethernet,
 * tether or Bluetooth are not Wi-Fi or Ethernet), never the BSD name (an iPhone USB tether is an `enN`); the router is `route -n get -ifscope <if> default` and its MAC
 * `arp -n <router>`; an interface without a default route is fingerprinted by its IPv4 subnet. `utunN` carrying an overlay address is OVERLAY. `lo0` and `awdl`/`bridge`/`llw` are not offered.
 *
 * Deviation from the package brief, recorded in docs/s3/DESKTOP.md: the brief has the Swift helper report the SCNetworkInterface type, the service ID and push
 * network-change events. That is a protocol change (spec, vectors, both lanes) that cannot be compiled here, so the helper is NOT extended. The service ID is not
 * read, and a network change is seen by polling: the mesh service re-reads this provider every 250 ms (cached [ttlMs]) and a changed fingerprint closes the listener.
 */
class MacInterfaceProvider(
    private val lister: InterfaceLister,
    private val runner: ProcessRunner,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 2_000,
    private val timeoutMs: Long = 5_000,
) : InterfaceProvider {
    private var cache: Pair<Long, List<Iface>>? = null
    private val facts = java.util.concurrent.ConcurrentHashMap<String, MacNetFacts>()

    @Synchronized fun invalidate() { cache = null }

    fun factsOf(ifaceId: String): MacNetFacts? = facts[ifaceId]

    @Synchronized override fun list(): List<Iface> {
        val now = clock()
        cache?.let { (at, v) -> if (now - at in 0 until ttlMs) return v }
        val v = read()
        cache = now to v
        return v
    }

    private fun tool(exe: String, vararg args: String): String? = try {
        val r = runner.run(exe, args.toList(), timeoutMs)
        if (r.exitCode == 0 && !r.timedOut) r.text else null
    } catch (_: Exception) {
        null
    }

    private fun read(): List<Iface> {
        val out = ArrayList<Iface>()
        for (n in lister.list()) {
            if (!n.isUp) continue
            val name = n.name
            val kind = when {
                InterfaceEligibility.kindOf(name) == InterfaceKind.OVERLAY_CANDIDATE -> if (n.addresses.any(InterfaceEligibility::isOverlayAddress)) IfaceKind.OVERLAY else continue
                InterfaceEligibility.kindOf(name) == InterfaceKind.LAN_CANDIDATE -> when (n.port) {
                    HardwarePort.WIFI -> IfaceKind.WIFI
                    HardwarePort.ETHERNET -> IfaceKind.ETHERNET
                    HardwarePort.CELLULAR -> IfaceKind.CELLULAR
                    HardwarePort.OTHER, HardwarePort.UNKNOWN -> IfaceKind.OTHER
                }
                else -> continue // lo0, awdl, llw, bridge, gif, stf, pdp_ip and the rest: not offered
            }
            val addrs = n.addresses.filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }.map { it.hostAddress.substringBefore('%') }
            if (addrs.isEmpty()) continue
            var gwIp: String? = null
            var gwMac: String? = null
            if (kind != IfaceKind.OTHER) {
                val route = tool(SystemProcessRunner.ROUTE, "-n", "get", "-ifscope", name, "default")?.let(MacNetText::defaultRoute)
                if (route != null && (route.second == null || route.second == name)) {
                    gwIp = route.first
                    gwMac = tool(SystemProcessRunner.ARP, "-n", route.first)?.let(MacNetText::arpMac)
                }
            }
            val fp = if (gwIp != null) Fingerprint.withGateway(kind, gwIp, gwMac)
            else Fingerprint.noGateway(kind, n.ipv4Subnets.firstOrNull() ?: n.addresses.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress ?: addrs.first())
            val id = "bsd:$name"
            facts[id] = MacNetFacts(gwIp, gwMac, n.port)
            out += Iface(id, name, kind, addrs, fp)
        }
        return out
    }
}
