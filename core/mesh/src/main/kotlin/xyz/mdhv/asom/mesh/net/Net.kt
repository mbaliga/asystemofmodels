package xyz.mdhv.asom.mesh.net

import java.security.MessageDigest
import xyz.mdhv.asom.mesh.pairing.AddrPolicy
import xyz.mdhv.asom.mesh.pairing.Endpoints
import xyz.mdhv.asom.mesh.pairing.QrEndpoint

/**
 * Loopback is allowed ONLY under the test-only policy: the class `xyz.mdhv.asom.mesh.testkit.TestOnlySentinel` must be loadable (it exists
 * only in the `testFixtures` / testkit artifact, never in a shipped jar) AND `-Dasom.mesh.testLoopback=true` must be set.
 */
object LoopbackPolicy {
    const val FLAG = "asom.mesh.testLoopback"
    const val SENTINEL_CLASS = "xyz.mdhv.asom.mesh.testkit.TestOnlySentinel"

    fun allowed(): Boolean = System.getProperty(FLAG) == "true" && sentinelLoadable()

    private fun sentinelLoadable(): Boolean = try {
        Class.forName(SENTINEL_CLASS, false, LoopbackPolicy::class.java.classLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: LinkageError) {
        false
    }

    fun addrPolicy(): AddrPolicy = if (allowed()) AddrPolicy.MESH_PLUS_LOOPBACK_FOR_TESTS else AddrPolicy.MESH
}

/** What the OS says an interface is. Never derived from its name (S3_PLAN 4.6, defect 23). */
enum class IfaceKind { WIFI, ETHERNET, OVERLAY, CELLULAR, LOOPBACK, OTHER }

/** A current network interface: an OS identity, a kind, its current addresses and a network fingerprint ([Fingerprint]). */
data class Iface(val id: String, val name: String, val kind: IfaceKind, val addresses: List<String>, val fingerprint: String)

/** The platform seam. A pure-JVM implementation for Linux is [JvmInterfaceProvider]; Android, Apple, Windows and macOS supply their own. */
fun interface InterfaceProvider {
    fun list(): List<Iface>
}

/**
 * The network fingerprint (S3_PLAN 4.6, Linux form): `SHA-256(kind || default-gateway IPv4 || gateway MAC or "none")`; with no default route,
 * `SHA-256(kind || IPv4 subnet || "no-gw")`. The string also carries `SHA-256(kind || gateway IPv4)` so that a MAC appearing for the same
 * gateway address is a refinement and not a change ([matches]).
 *
 * Format: `fp1:<full hex>:<base hex>:<m>` where m is `0` (no MAC known), `1` (MAC known) or `n` (no gateway).
 */
object Fingerprint {
    private fun sha(vararg parts: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        parts.forEachIndexed { i, p ->
            if (i > 0) d.update(0)
            d.update(p.toByteArray(Charsets.UTF_8))
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    fun withGateway(kind: IfaceKind, gatewayIpv4: String, gatewayMac: String?): String {
        val mac = gatewayMac?.lowercase()
        val full = sha(kind.name, gatewayIpv4, mac ?: "none")
        val base = sha(kind.name, gatewayIpv4)
        return "fp1:$full:$base:${if (mac == null) "0" else "1"}"
    }

    fun noGateway(kind: IfaceKind, ipv4Subnet: String): String {
        val full = sha(kind.name, ipv4Subnet, "no-gw")
        return "fp1:$full:$full:n"
    }

    private class Parts(val full: String, val base: String, val m: String)

    private fun parse(fp: String): Parts? {
        val p = fp.split(':')
        return if (p.size == 4 && p[0] == "fp1" && p[1].length == 64 && p[2].length == 64 && p[3] in setOf("0", "1", "n")) Parts(p[1], p[2], p[3]) else null
    }

    /**
     * Does [current] still describe the network [confirmed] was made on? Identical fingerprints match. The same gateway address matches when only
     * the MAC knowledge differs (the ARP entry appearing or expiring). A different gateway, a different gateway MAC, or a switch between
     * gateway and no-gateway forms is a change. A malformed string never matches.
     */
    fun matches(confirmed: String, current: String): Boolean {
        val a = parse(confirmed) ?: return false
        val b = parse(current) ?: return false
        if (a.full == b.full) return true
        if (a.m == "n" || b.m == "n") return false
        return a.base == b.base && (a.m == "0" || b.m == "0")
    }
}

/** What a stored confirmation looks like against the interfaces that exist now. */
enum class ConfirmationState { MATCH, CHANGED, GONE }

/** A user confirmation of one interface. It binds the OS identity, the kind and the fingerprint; never an address. */
data class NetworkConfirmation(val ifaceId: String, val kind: IfaceKind, val fingerprint: String)

/**
 * `NetworkConfirmations` (S3_PLAN 4.6): which interfaces the owner confirmed as a trusted network for mesh traffic. Only WIFI and ETHERNET (LAN),
 * and OVERLAY when the user selected that tunnel, can be confirmed. CELLULAR, LOOPBACK and OTHER never can.
 */
class NetworkConfirmations(initial: List<NetworkConfirmation> = emptyList()) {
    private val items = LinkedHashMap<String, NetworkConfirmation>().also { m -> initial.forEach { m[it.ifaceId] = it } }

    sealed interface ConfirmResult {
        data class Confirmed(val confirmation: NetworkConfirmation) : ConfirmResult
        data class Refused(val code: String) : ConfirmResult
    }

    @Synchronized fun confirm(iface: Iface): ConfirmResult {
        if (iface.kind !in CONFIRMABLE && !(iface.kind == IfaceKind.LOOPBACK && LoopbackPolicy.allowed())) return ConfirmResult.Refused("KIND_NOT_CONFIRMABLE")
        if (Fingerprint.matches(iface.fingerprint, iface.fingerprint).not()) return ConfirmResult.Refused("FINGERPRINT_UNAVAILABLE")
        val c = NetworkConfirmation(iface.id, iface.kind, iface.fingerprint)
        items[iface.id] = c
        return ConfirmResult.Confirmed(c)
    }

    @Synchronized fun revoke(ifaceId: String) { items.remove(ifaceId) }

    @Synchronized fun all(): List<NetworkConfirmation> = items.values.toList()

    @Synchronized fun stateOf(c: NetworkConfirmation, now: List<Iface>): ConfirmationState {
        val cur = now.firstOrNull { it.id == c.ifaceId } ?: return ConfirmationState.GONE
        if (cur.kind != c.kind || !Fingerprint.matches(c.fingerprint, cur.fingerprint)) return ConfirmationState.CHANGED
        return ConfirmationState.MATCH
    }

    /** Per interface state. A refinement (MAC appearing for the same gateway) upgrades the stored fingerprint in place. */
    @Synchronized fun states(now: List<Iface>): Map<String, ConfirmationState> {
        val out = LinkedHashMap<String, ConfirmationState>()
        for (c in items.values.toList()) {
            val st = stateOf(c, now)
            out[c.ifaceId] = st
            if (st == ConfirmationState.MATCH) {
                val cur = now.first { it.id == c.ifaceId }
                if (cur.fingerprint != c.fingerprint && Fingerprint.matches(c.fingerprint, cur.fingerprint) && c.fingerprint.endsWith(":0")) {
                    items[c.ifaceId] = c.copy(fingerprint = cur.fingerprint)
                }
            }
        }
        return out
    }

    /**
     * Every current private address of a confirmed interface whose fingerprint matches. An address change within the same network rebinds
     * without reconfirming. When any confirmed interface changed or vanished, [Eligible.mustClose] is true: the listener closes until the
     * owner reconfirms (S3_PLAN 4.6, "any fingerprint change closes the listener").
     */
    @Synchronized fun eligible(now: List<Iface>): Eligible {
        val st = states(now)
        val addrs = ArrayList<String>()
        val kinds = LinkedHashMap<String, IfaceKind>()
        for (c in items.values) {
            if (st[c.ifaceId] != ConfirmationState.MATCH) continue
            val cur = now.first { it.id == c.ifaceId }
            for (a in cur.addresses) if (DestinationEligibility.bindable(a, cur.kind)) {
                addrs += a
                kinds.putIfAbsent(a, cur.kind)
            }
        }
        return Eligible(addrs.distinct(), mustClose = st.values.any { it != ConfirmationState.MATCH }, kindOf = kinds)
    }

    /** [kindOf] says which kind of interface each eligible address belongs to: the listener needs it to allow 100.64.0.0/10 on an OVERLAY interface only. */
    data class Eligible(val addresses: List<String>, val mustClose: Boolean, val kindOf: Map<String, IfaceKind> = emptyMap())

    private companion object {
        val CONFIRMABLE = setOf(IfaceKind.WIFI, IfaceKind.ETHERNET, IfaceKind.OVERLAY)
    }
}

/** Where an endpoint came from (registry `endpoints[].source`). Every source goes through the same test. */
enum class EndpointSource(val wire: String) { QR("qr"), HELLO("hello"), USER("user"), LAST_KNOWN("lastKnown") }

/** The result of the address test for one endpoint. */
sealed interface Destination {
    data object Eligible : Destination
    data class Refused(val code: String) : Destination
}

/**
 * Destination eligibility (trust 6.6 / R41-T-06). Applied to EVERY endpoint source before the DIAL intent row, together with
 * `authorizeOutbound == Allow` (the caller's check). Accepts RFC 1918, link-local, fc00::/7 and fe80::/10; 100.64.0.0/10 only through the
 * user-selected overlay interface. Never public, wildcard, multicast, IPv4-mapped or cellular; loopback only under the test-only policy.
 */
object DestinationEligibility {
    fun check(
        addr: String,
        port: Int,
        source: EndpointSource,
        overlaySelected: Boolean = false,
        policy: AddrPolicy = AddrPolicy.MESH,
    ): Destination {
        @Suppress("UNUSED_VARIABLE") val unused = source // every source is judged the same way; the parameter keeps call sites explicit
        if (port !in 1..65535) return Destination.Refused("BAD_PORT")
        if (addr.contains('%')) return Destination.Refused("ZONE_ID")
        val text = addr.lowercase()
        val ipv6 = text.contains(':')
        val e = QrEndpoint(text, port, ipv6)
        if (ipv6) {
            val g = Endpoints.ipv6Groups(text) ?: return Destination.Refused("NOT_AN_IP_LITERAL")
            if (g.all { it == 0 }) return Destination.Refused("WILDCARD")
            if ((g[0] and 0xFF00) == 0xFF00) return Destination.Refused("MULTICAST")
            if (g.take(5).all { it == 0 } && g[5] == 0xFFFF) return Destination.Refused("IPV4_MAPPED")
        } else {
            val o = Endpoints.ipv4Octets(text) ?: return Destination.Refused("NOT_AN_IP_LITERAL")
            if (o.all { it == 0 }) return Destination.Refused("WILDCARD")
            if (o[0] in 224..239) return Destination.Refused("MULTICAST")
            if (o[0] == 255) return Destination.Refused("BROADCAST")
            if (o[0] == 100 && o[1] in 64..127 && !overlaySelected) return Destination.Refused("OVERLAY_NOT_SELECTED")
        }
        return if (Endpoints.eligible(e, policy)) Destination.Eligible else Destination.Refused("NOT_PRIVATE")
    }

    /** May the listener bind [addr] on an interface of [kind]? A private address of a LAN interface; the overlay range only on OVERLAY. */
    fun bindable(addr: String, kind: IfaceKind): Boolean {
        val testLoopback = kind == IfaceKind.LOOPBACK && LoopbackPolicy.allowed()
        if (kind !in setOf(IfaceKind.WIFI, IfaceKind.ETHERNET, IfaceKind.OVERLAY) && !testLoopback) return false
        return check(addr, 1, EndpointSource.USER, overlaySelected = kind == IfaceKind.OVERLAY, policy = LoopbackPolicy.addrPolicy()) == Destination.Eligible
    }

    /** After connect and before TLS the dialer checks its own local address: it must be one of [eligibleLocal] (a confirmed interface). */
    fun localAddressAllowed(local: String, eligibleLocal: List<String>): Boolean = eligibleLocal.any { it.equals(local, ignoreCase = true) }
}
