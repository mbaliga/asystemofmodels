package xyz.mdhv.asom.mesh.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** One OS interface as the JVM sees it. Injectable so tests need no real network. */
class JvmNetIf(val name: String, val index: Int, val up: Boolean, val addresses: List<String>, val ipv4PrefixLengths: Map<String, Int> = emptyMap())

/**
 * Linux interface classification for the pure-JVM nodes (S3_PLAN 4.6). Non-Linux hosts return OTHER for every interface, and an OTHER
 * interface can never be confirmed, so a platform without a real provider simply cannot open the listener. The kind is NEVER read from the
 * interface name:
 *  - `/sys/class/net/<n>/type`: 772 loopback; 65534 (ARPHRD_NONE, tun and WireGuard) is an overlay candidate; 1 (Ethernet) is further split by
 *  - `/sys/class/net/<n>/uevent` `DEVTYPE=` (`wlan` WIFI, `wwan` CELLULAR) and the `wireless` directory (WIFI); otherwise ETHERNET.
 *
 * The fingerprint reads the default route from `/proc/net/route` and the gateway MAC from `/proc/net/arp`.
 */
class JvmInterfaceProvider(
    private val sysClassNet: Path = Paths.get("/sys/class/net"),
    private val procNet: Path = Paths.get("/proc/net"),
    private val isLinux: Boolean = System.getProperty("os.name", "").lowercase().contains("linux"),
    private val interfaces: () -> List<JvmNetIf> = ::systemInterfaces,
) : InterfaceProvider {

    override fun list(): List<Iface> {
        val ifs = interfaces()
        if (!isLinux) return ifs.map { Iface(idOf(it), it.name, IfaceKind.OTHER, it.addresses, "") }
        val routes = readRoutes()
        val arp = readArp()
        return ifs.filter { it.up }.map { n ->
            val kind = classify(n.name)
            val gw = routes[n.name]
            val fp = when {
                kind == IfaceKind.OTHER || kind == IfaceKind.LOOPBACK -> ""
                gw != null -> Fingerprint.withGateway(kind, gw, arp[gw])
                else -> Fingerprint.noGateway(kind, subnetOf(n) ?: "none")
            }
            Iface(idOf(n), n.name, kind, n.addresses, fp)
        }
    }

    /** The OS identity: the kernel interface index, which survives address changes (not the name, which a user can reuse). */
    private fun idOf(n: JvmNetIf) = "ifindex:${n.index}"

    fun classify(name: String): IfaceKind {
        val dir = sysClassNet.resolve(name)
        val type = readText(dir.resolve("type"))?.trim()?.toIntOrNull() ?: return IfaceKind.OTHER
        val devtype = readText(dir.resolve("uevent"))?.lineSequence()?.firstOrNull { it.startsWith("DEVTYPE=") }?.substringAfter('=')?.trim()
        return when {
            type == 772 -> IfaceKind.LOOPBACK
            type == 65534 -> IfaceKind.OVERLAY
            type == 1 && devtype == "wwan" -> IfaceKind.CELLULAR
            type == 1 && (devtype == "wlan" || Files.isDirectory(dir.resolve("wireless")) || Files.isDirectory(dir.resolve("phy80211"))) -> IfaceKind.WIFI
            type == 1 && devtype in setOf("bridge", "veth", "vlan", "bond", null, "") -> IfaceKind.ETHERNET
            type == 1 -> IfaceKind.OTHER
            else -> IfaceKind.OTHER
        }
    }

    private fun subnetOf(n: JvmNetIf): String? {
        val a = n.addresses.firstOrNull { !it.contains(':') } ?: return null
        val len = n.ipv4PrefixLengths[a] ?: return a
        val o = a.split('.').map { it.toInt() }
        var v = (o[0] shl 24) or (o[1] shl 16) or (o[2] shl 8) or o[3]
        val mask = if (len == 0) 0 else (-1 shl (32 - len))
        v = v and mask
        return "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}/$len"
    }

    /** interface name to default gateway IPv4, from `/proc/net/route` (destination 00000000, flags UP|GATEWAY, little-endian hex). */
    private fun readRoutes(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val text = readText(procNet.resolve("route")) ?: return out
        for (line in text.lineSequence().drop(1)) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 8 || f[1] != "00000000") continue
            val flags = f[3].toIntOrNull(16) ?: continue
            if (flags and 0x1 == 0 || flags and 0x2 == 0) continue
            val g = f[2].toLongOrNull(16) ?: continue
            if (g == 0L) continue
            val ip = "${g and 255}.${(g shr 8) and 255}.${(g shr 16) and 255}.${(g shr 24) and 255}"
            out.putIfAbsent(f[0], ip)
        }
        return out
    }

    /** gateway IPv4 to MAC from `/proc/net/arp`, complete (flags 0x2) entries only. */
    private fun readArp(): Map<String, String> {
        val out = HashMap<String, String>()
        val text = readText(procNet.resolve("arp")) ?: return out
        for (line in text.lineSequence().drop(1)) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 6) continue
            val flags = f[2].removePrefix("0x").toIntOrNull(16) ?: continue
            val mac = f[3].lowercase()
            if (flags and 0x2 == 0 || mac == "00:00:00:00:00:00") continue
            out[f[0]] = mac
        }
        return out
    }

    private fun readText(p: Path): String? = try { Files.readString(p) } catch (_: Exception) { null }

    companion object {
        fun systemInterfaces(): List<JvmNetIf> {
            val out = ArrayList<JvmNetIf>()
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                val addrs = ArrayList<String>()
                val prefixes = HashMap<String, Int>()
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    val text = when (a) {
                        is Inet4Address -> a.hostAddress
                        is Inet6Address -> a.hostAddress.substringBefore('%').lowercase()
                        else -> continue
                    }
                    addrs += text
                    if (a is Inet4Address) prefixes[text] = ia.networkPrefixLength.toInt()
                }
                out += JvmNetIf(ni.name, ni.index, ni.isUp, addrs, prefixes)
            }
            return out
        }
    }
}
