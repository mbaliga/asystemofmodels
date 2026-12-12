package xyz.mdhv.asom.desktop.mesh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import xyz.mdhv.asom.desktop.json.StrictJson

/** State of the Linux weak-host-model rule (T13 r3, C18). `UNKNOWN` is what the status shows when the ruleset cannot be read. */
enum class ExposureRule(val wire: String) { ABSENT("absent"), PRESENT("present"), UNKNOWN("unknown") }

/**
 * Linux weak host model (S3_PLAN 4.6). A host that accepts a packet on interface A for an address of interface B (the weak host model) lets
 * a peer on a NON-confirmed network reach the mesh port when it has a route to the confirmed address. The daemon cannot close that by binding
 * alone. `asom doctor` therefore PRINTS an nftables rule dropping TCP to the mesh port on every interface but the confirmed ones, and only
 * ever checks for it read-only. It never applies it. IC-1 line: this is a printed, owner-applied rule; until it is applied the exposure exists.
 */
object WeakHost {
    const val TABLE = "asom_mesh"
    const val IC1_LINE = "IC-1: asom never changes the host firewall. Until you apply the printed rule, a host on another network that can route to the confirmed address can reach the mesh port (weak host model); the TLS handshake still requires a paired peer."

    /** The rule as a script for `nft -f`. Interface names are validated against the kernel's name rules before they are quoted. */
    fun nftRule(port: Int, confirmedInterfaces: List<String>): String {
        require(port in 1..65535)
        require(confirmedInterfaces.isNotEmpty()) { "no interface is confirmed" }
        for (n in confirmedInterfaces) require(IFNAME.matches(n)) { "unsafe interface name" }
        val set = confirmedInterfaces.joinToString(", ") { "\"$it\"" }
        return buildString {
            appendLine("# asom mesh weak-host rule: drop TCP to the mesh port on every interface except the confirmed ones.")
            appendLine("# Printed, never applied by asom. Apply with:  sudo nft -f <this file>")
            appendLine("table inet $TABLE {")
            appendLine("  chain input {")
            appendLine("    type filter hook input priority -10; policy accept;")
            appendLine("    iifname != { $set } tcp dport $port drop")
            appendLine("  }")
            appendLine("}")
        }
    }

    /**
     * Reads `nft -j list ruleset` output. PRESENT needs the [TABLE] table to hold a rule with a `drop` verdict and a match on `tcp dport <port>`.
     * No output (not readable without privilege, or nft absent) is UNKNOWN, never ABSENT.
     */
    fun check(nftJson: String?, port: Int): ExposureRule {
        if (nftJson == null || nftJson.isBlank()) return ExposureRule.UNKNOWN
        val root = try {
            StrictJson.parse(nftJson)
        } catch (_: Exception) {
            return ExposureRule.UNKNOWN
        }
        val items = ((root as? JsonObject)?.get("nftables") as? JsonArray) ?: return ExposureRule.UNKNOWN
        val found = items.any { item ->
            val rule = (item as? JsonObject)?.get("rule") as? JsonObject ?: return@any false
            if (rule.str("table") != TABLE) return@any false
            val expr = rule["expr"] as? JsonArray ?: return@any false
            val drops = expr.any { (it as? JsonObject)?.containsKey("drop") == true }
            val port = expr.any { e ->
                val m = (e as? JsonObject)?.get("match") as? JsonObject ?: return@any false
                val left = (m["left"] as? JsonObject)?.get("payload") as? JsonObject
                left?.str("protocol") == "tcp" && left.str("field") == "dport" && (m["right"] as? JsonPrimitive)?.longOrNull == port.toLong()
            }
            drops && port
        }
        return if (found) ExposureRule.PRESENT else ExposureRule.ABSENT
    }

    fun statusLine(rule: ExposureRule): String = "weak-host exposure: rule ${rule.wire}"

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private val IFNAME = Regex("[A-Za-z0-9._@-]{1,15}")
}

/** The interface type a Windows rule is scoped to. */
enum class WinIfaceType(val netsh: String) { LAN("lan"), WIRELESS("wireless") }

/**
 * Windows firewall rule (S3_PLAN 4.6). `asom mesh firewall` prints it and never applies it. The listener opens only after a read-only check finds a
 * rule with exactly these scopes for its configured port: allow, inbound, TCP, that local port, `remoteip=localsubnet`, `profile=private` and the
 * interface type of the confirmed adapter.
 */
object MeshFirewall {
    fun printed(port: Int, type: WinIfaceType): String {
        require(port in 1..65535)
        return "netsh advfirewall firewall add rule name=\"asom mesh $port\" dir=in action=allow protocol=TCP localport=$port remoteip=localsubnet profile=private interfacetype=${type.netsh}"
    }

    /** One rule as the read-only query reports it (`netsh advfirewall firewall show rule name=all verbose`, parsed by the platform into key/value pairs). */
    class RuleFacts(val name: String, val fields: Map<String, String>)

    /** True only for a rule with exactly the printed scopes. A rule on the public profile, for any remote address, or for another interface type does not count. */
    fun satisfies(rules: List<RuleFacts>, port: Int, type: WinIfaceType): Boolean = rules.any { r ->
        fun f(k: String) = r.fields[k]?.trim()?.lowercase()
        r.name == "asom mesh $port" &&
            f("enabled") == "yes" && f("direction") == "in" && f("action") == "allow" && f("protocol") == "tcp" &&
            f("localport") == port.toString() && f("remoteip") == "localsubnet" && f("profiles") == "private" &&
            f("interfacetypes") == (if (type == WinIfaceType.LAN) "lan" else "wireless")
    }

    /** `asom mesh firewall` text for the owner. */
    fun instructions(port: Int, type: WinIfaceType): String =
        "Run this once in an elevated prompt. asom never applies it.\n" + printed(port, type)
}
