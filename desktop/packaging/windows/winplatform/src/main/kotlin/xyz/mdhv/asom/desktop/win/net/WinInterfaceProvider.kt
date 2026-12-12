package xyz.mdhv.asom.desktop.win.net

import xyz.mdhv.asom.desktop.win.api.InterfaceKind
import xyz.mdhv.asom.desktop.win.api.InterfaceLister
import xyz.mdhv.asom.desktop.win.api.InterfaceSnapshot
import xyz.mdhv.asom.desktop.win.api.ProcessRunner
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider

/** What the reader learned about one interface beyond [Iface]: the gateway the fingerprint was built from. Never serialised. */
class WinNetFacts(val gatewayIp: String?, val gatewayMac: String?, val kind: InterfaceKind, val alias: String)

/**
 * The Windows reader of network interfaces for the mesh (S3_PLAN 4.6). The OS identity is the interface LUID from `GetIfEntry2` (never the alias or
 * the index), the kind is `IfType`/`PhysicalMediumType` (6 Ethernet and 71 Wi-Fi are LAN; 243/244, PPP and mobile broadband are CELLULAR and never confirmable),
 * and the fingerprint is core's `Fingerprint` over the kind, the default gateway of that interface (`route print`) and the gateway's MAC (`arp -a`),
 * or the IPv4 subnet when the interface has no default route.
 *
 * Deviation from the package brief, recorded in docs/s3/DESKTOP.md: the brief names `GetAdaptersAddresses`. jna-platform has no binding for it, and a hand-written
 * `IP_ADAPTER_ADDRESSES` structure walk cannot be proven here; the gateway and its MAC come from the two read-only tools instead, parsed by shape.
 *
 * The result is cached for [ttlMs] (the mesh asks every 250 ms); [invalidate] drops it.
 */
class WinInterfaceProvider(
    private val lister: InterfaceLister,
    private val runner: ProcessRunner,
    private val systemRoot: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 2_000,
    private val timeoutMs: Long = 10_000,
) : InterfaceProvider {
    private var cache: Pair<Long, List<Iface>>? = null
    private val facts = java.util.concurrent.ConcurrentHashMap<String, WinNetFacts>()

    @Synchronized fun invalidate() { cache = null }

    /** The facts behind the last [list] for [ifaceId] (the gate needs the gateway MAC to find the NLM profile). */
    fun factsOf(ifaceId: String): WinNetFacts? = facts[ifaceId]

    @Synchronized override fun list(): List<Iface> {
        val now = clock()
        cache?.let { (at, v) -> if (now - at in 0 until ttlMs) return v }
        val v = read()
        cache = now to v
        return v
    }

    private fun tool(name: String, vararg args: String): String? = try {
        val r = runner.run("$systemRoot\\System32\\$name", args.toList(), timeoutMs)
        if (r.exitCode == 0 && !r.timedOut && !r.truncated) String(r.stdout, Charsets.ISO_8859_1) else null
    } catch (_: Exception) {
        null
    }

    private fun read(): List<Iface> {
        val nics = lister.list()
        val routes = tool("route.exe", "print", "-4")?.let(RoutePrint::parse).orEmpty()
        val arp = tool("arp.exe", "-a")?.let(ArpTable::parse).orEmpty()
        val out = ArrayList<Iface>()
        val seen = HashSet<String>()
        for (n in nics) {
            if (!n.isUp) continue
            val v4 = n.addresses.filterIsInstance<java.net.Inet4Address>().filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            val all = n.addresses.filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            if (all.isEmpty()) continue
            val kind = coreKind(n.kind)
            val id = if (n.luid != 0L) "luid:%016x".format(n.luid) else "idx:${n.index}"
            if (!seen.add(id)) continue
            var gwIp: String? = null
            var gwMac: String? = null
            for (a in v4) {
                gwIp = RoutePrint.gatewayFor(routes, a.hostAddress) ?: continue
                gwMac = arp[a.hostAddress]?.get(gwIp)
                break
            }
            val fp = when {
                gwIp != null -> Fingerprint.withGateway(kind, gwIp, gwMac)
                else -> Fingerprint.noGateway(kind, n.ipv4Subnets.firstOrNull() ?: v4.firstOrNull()?.hostAddress ?: all.first().hostAddress.substringBefore('%'))
            }
            facts[id] = WinNetFacts(gwIp, gwMac, n.kind, n.alias)
            out += Iface(id, n.alias, kind, all.map { it.hostAddress.substringBefore('%') }, fp)
        }
        return out
    }

    companion object {
        fun coreKind(k: InterfaceKind): IfaceKind = when (k) {
            InterfaceKind.ETHERNET -> IfaceKind.ETHERNET
            InterfaceKind.WIFI -> IfaceKind.WIFI
            InterfaceKind.TUNNEL -> IfaceKind.OVERLAY
            InterfaceKind.CELLULAR -> IfaceKind.CELLULAR
            InterfaceKind.OTHER, InterfaceKind.UNKNOWN -> IfaceKind.OTHER
        }
    }
}
