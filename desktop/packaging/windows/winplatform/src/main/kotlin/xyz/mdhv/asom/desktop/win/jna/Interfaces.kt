package xyz.mdhv.asom.desktop.win.jna

import java.net.NetworkInterface
import xyz.mdhv.asom.desktop.win.api.InterfaceKind
import xyz.mdhv.asom.desktop.win.api.InterfaceLister
import xyz.mdhv.asom.desktop.win.api.InterfaceSnapshot

/**
 * `IfType` and `PhysicalMediumType` from `MIB_IF_ROW2` to a kind (trust.md 6.6). Anything not named here is OTHER and is
 * refused; a mobile-broadband adapter is CELLULAR whatever `IfType` it reports (`NdisPhysicalMediumWirelessWan`), and PPP is
 * treated as cellular because dial-up and mobile modems present as PPP. TUNNEL covers `IF_TYPE_TUNNEL` (131),
 * `IF_TYPE_PROP_VIRTUAL` (53) and `IF_TYPE_OTHER` (1); which of them a given Wintun or WireGuard adapter reports is
 * NEEDS-DEVICE-VALIDATION.
 */
object InterfaceKinds {
    const val IF_TYPE_OTHER = 1
    const val IF_TYPE_ETHERNET_CSMACD = 6
    const val IF_TYPE_PPP = 23
    const val IF_TYPE_PROP_VIRTUAL = 53
    const val IF_TYPE_IEEE80211 = 71
    const val IF_TYPE_TUNNEL = 131
    const val IF_TYPE_WWANPP = 243
    const val IF_TYPE_WWANPP2 = 244
    const val PHYSICAL_MEDIUM_WIRELESS_WAN = 8

    fun fromIfType(ifType: Int, physicalMediumType: Int): InterfaceKind = when {
        physicalMediumType == PHYSICAL_MEDIUM_WIRELESS_WAN -> InterfaceKind.CELLULAR
        ifType == IF_TYPE_WWANPP || ifType == IF_TYPE_WWANPP2 || ifType == IF_TYPE_PPP -> InterfaceKind.CELLULAR
        ifType == IF_TYPE_ETHERNET_CSMACD -> InterfaceKind.ETHERNET
        ifType == IF_TYPE_IEEE80211 -> InterfaceKind.WIFI
        ifType == IF_TYPE_TUNNEL || ifType == IF_TYPE_PROP_VIRTUAL || ifType == IF_TYPE_OTHER -> InterfaceKind.TUNNEL
        else -> InterfaceKind.OTHER
    }
}

/** `a.b.c.d/len` with the host bits cleared; null for a prefix outside 1..32. */
internal fun subnetOf(address: java.net.InetAddress, prefix: Int): String? {
    val b = address.address
    if (b.size != 4 || prefix !in 1..32) return null
    var v = 0L
    for (x in b) v = (v shl 8) or (x.toLong() and 0xff)
    val mask = if (prefix == 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
    val n = v and mask
    return "${(n shr 24) and 0xff}.${(n shr 16) and 0xff}.${(n shr 8) and 0xff}.${n and 0xff}/$prefix"
}

/**
 * The JDK's `NetworkInterface` names Windows adapters `eth0` and `wireless_32768`; the alias the owner knows ("Tailscale",
 * "Wi-Fi") is the friendly name, which the JDK does not expose. It is read from `GetIfEntry2` for the same interface index
 * (jna-platform's `IPHlpAPI.MIB_IF_ROW2.Alias`), together with the adapter type ([InterfaceKinds]). When that lookup fails the
 * JDK display name stands in with kind UNKNOWN, and an owner-picked alias will then simply not match, or be refused as an
 * unclassified adapter (the listener stays closed).
 */
class JdkInterfaceLister : InterfaceLister {
    override fun list(): List<InterfaceSnapshot> {
        val out = ArrayList<InterfaceSnapshot>()
        val nics = NetworkInterface.getNetworkInterfaces() ?: return out
        for (ni in nics) {
            val row = entry(ni.index)
            out += InterfaceSnapshot(
                alias = row?.alias ?: ni.displayName ?: ni.name,
                index = ni.index,
                isUp = ni.isUp,
                addresses = ni.inetAddresses.toList(),
                kind = row?.kind ?: InterfaceKind.UNKNOWN,
                luid = row?.luid ?: 0L,
                networkGuid = row?.networkGuid,
                ipv4Subnets = ni.interfaceAddresses.filter { it.address is java.net.Inet4Address }.mapNotNull { subnetOf(it.address, it.networkPrefixLength.toInt()) },
            )
        }
        return out
    }

    private class Row(val alias: String?, val kind: InterfaceKind, val luid: Long, val networkGuid: String?)

    private fun entry(index: Int): Row? = try {
        val row = com.sun.jna.platform.win32.IPHlpAPI.MIB_IF_ROW2()
        row.InterfaceIndex = index
        if (com.sun.jna.platform.win32.IPHlpAPI.INSTANCE.GetIfEntry2(row) == 0) {
            Row(
                String(row.Alias).substringBefore('\u0000').ifBlank { null }, InterfaceKinds.fromIfType(row.Type, row.PhysicalMediumType), row.InterfaceLuid,
                runCatching { row.NetworkGuid.toGuidString() }.getOrNull(),
            )
        } else null
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }
}
