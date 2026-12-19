package xyz.mdhv.asom.desktop.win.net

import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.mesh.MeshFirewall
import xyz.mdhv.asom.desktop.mesh.WinIfaceType
import xyz.mdhv.asom.desktop.win.api.InterfaceKind
import xyz.mdhv.asom.desktop.win.api.ProcessRunner
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind

/** The Network List Manager category of a network (`NLM_NETWORK_CATEGORY`): 0 public, 1 private, 2 domain-authenticated. */
enum class NlmCategory { PUBLIC, PRIVATE, DOMAIN, UNKNOWN;
    companion object {
        fun ofRegistry(v: Int?): NlmCategory = when (v) { 0 -> PUBLIC; 1 -> PRIVATE; 2 -> DOMAIN; else -> UNKNOWN }
    }
}

class NlmProfile(val guid: String, val name: String, val category: NlmCategory)

/** One entry of `NetworkList\Signatures`: the profile it belongs to and the default gateway MAC the network was recognised by (`aa:bb:cc:dd:ee:ff`), when recorded. */
class NlmSignature(val profileGuid: String, val gatewayMac: String?)

/** The data behind the network category. The real reader is the registry (`jna/RegistryNetworkList`); tests build it from fakes. */
interface NetworkListPort {
    fun profiles(): List<NlmProfile>
    fun signatures(): List<NlmSignature>
}

/**
 * The category of the network an interface is on, from the NetworkList registry keys: the signature whose default-gateway MAC equals the interface's
 * gateway MAC names a profile, and the profile holds the category. The Network List Manager COM interface is the supported API; the registry is its
 * stored form, and this reader is NOT proven on a real machine (CI-only here, NEEDS-DEVICE-VALIDATION): whenever the evidence is missing or ambiguous
 * the answer is [NlmCategory.UNKNOWN], and the listener stays closed. Two signatures with the same gateway MAC and different categories are ambiguous.
 */
object NlmResolver {
    fun categoryOf(gatewayMac: String?, port: NetworkListPort): NlmCategory {
        if (gatewayMac == null) return NlmCategory.UNKNOWN
        val mac = gatewayMac.lowercase()
        val profiles = port.profiles().associateBy { it.guid.lowercase() }
        val cats = port.signatures().filter { it.gatewayMac?.lowercase() == mac }.mapNotNull { profiles[it.profileGuid.lowercase()]?.category }.toSet()
        return cats.singleOrNull() ?: NlmCategory.UNKNOWN
    }
}

/** `netsh advfirewall firewall show rule name=all dir=in verbose` as key/value facts per rule, for [MeshFirewall.satisfies]. English labels only: elsewhere nothing parses and the gate stays closed. */
object NetshFacts {
    private val KEY = Regex("^([A-Za-z][A-Za-z ]*?):\\s*(.*)$")

    fun parse(text: String): List<MeshFirewall.RuleFacts> {
        val out = ArrayList<MeshFirewall.RuleFacts>()
        var name: String? = null
        var cur = LinkedHashMap<String, String>()
        fun flush() { name?.let { out += MeshFirewall.RuleFacts(it, cur.toMap()) }; name = null; cur = LinkedHashMap() }
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r', ' ', '\t')
            if (line.isEmpty() || line.startsWith("---")) continue
            val m = KEY.matchEntire(line) ?: continue
            val k = m.groupValues[1].trim()
            val v = m.groupValues[2].trim()
            if (k == "Rule Name") { flush(); name = v } else if (name != null) cur[k.lowercase().replace(" ", "")] = v
        }
        flush()
        return out
    }
}

/**
 * The Windows condition on the mesh listener (S3_PLAN 4.6): for EVERY confirmed interface, (1) a firewall allow rule named `asom mesh <port>` with exactly the
 * scopes `asom mesh firewall` prints (inbound TCP, that port, `remoteip=localsubnet`, `profile=private`, the interface type of that interface), read-only through
 * `netsh`, and no inbound block rule for this program on the port; and (2) the network category Private. Anything unreadable closes it.
 * The node never adds the rule: `asom mesh firewall` prints it and the owner runs it.
 */
class WinMeshGate(
    private val runner: ProcessRunner,
    private val systemRoot: String,
    private val nlm: NetworkListPort,
    private val factsOf: (String) -> WinNetFacts?,
    private val programPath: String?,
    private val timeoutMs: Long = 20_000,
) {
    fun check(port: Int, confirmed: List<Iface>): MeshListenerCheck {
        if (confirmed.isEmpty()) return MeshListenerCheck.Closed("NO_CONFIRMED_NETWORK", "no confirmed network")
        val text = try {
            val r = runner.run("$systemRoot\\System32\\netsh.exe", listOf("advfirewall", "firewall", "show", "rule", "name=all", "dir=in", "verbose"), timeoutMs)
            when {
                r.timedOut -> return MeshListenerCheck.Closed("FIREWALL_UNREADABLE", "netsh timed out")
                r.truncated -> return MeshListenerCheck.Closed("FIREWALL_UNREADABLE", "netsh output was cut at the cap; the list is incomplete")
                r.exitCode != 0 -> return MeshListenerCheck.Closed("FIREWALL_UNREADABLE", "netsh exited ${r.exitCode}")
                else -> String(r.stdout, Charsets.ISO_8859_1)
            }
        } catch (e: Exception) {
            return MeshListenerCheck.Closed("FIREWALL_UNREADABLE", e.message ?: e::class.simpleName.orEmpty())
        }
        val rules = NetshFacts.parse(text)
        if (rules.isEmpty()) return MeshListenerCheck.Closed("FIREWALL_UNREADABLE", "netsh output was not recognised (non-English labels?)")
        blockRule(rules, port)?.let { return MeshListenerCheck.Closed("BLOCK_RULE", "an inbound block rule applies: $it") }
        for (i in confirmed) {
            val type = when (i.kind) {
                IfaceKind.ETHERNET -> WinIfaceType.LAN
                IfaceKind.WIFI -> WinIfaceType.WIRELESS
                else -> return MeshListenerCheck.Closed("INTERFACE_TYPE", "${i.name} is a ${i.kind.name.lowercase()} interface; the printed rule covers Ethernet and Wi-Fi only")
            }
            if (!MeshFirewall.satisfies(rules, port, type)) {
                return MeshListenerCheck.Closed("RULE_MISSING", "no rule with the printed scopes for ${i.name}; run `asom mesh firewall` and apply what it prints in an elevated prompt")
            }
            val facts = factsOf(i.id)
            val cat = try { NlmResolver.categoryOf(facts?.gatewayMac, nlm) } catch (_: Exception) { NlmCategory.UNKNOWN }
            if (cat != NlmCategory.PRIVATE) {
                return MeshListenerCheck.Closed("NETWORK_NOT_PRIVATE", "the network on ${i.name} is ${cat.name.lowercase()}; the listener opens only on a Private network")
            }
        }
        return MeshListenerCheck.Open
    }

    /** An enabled inbound block rule that names this program (or any program) and covers the port: the dismissed first-run firewall prompt creates exactly these, and block beats allow. */
    private fun blockRule(rules: List<MeshFirewall.RuleFacts>, port: Int): String? {
        for (r in rules) {
            fun f(k: String) = r.fields[k]?.trim()?.lowercase()
            if (f("enabled") != "yes" || f("direction") != "in" || f("action") != "block") continue
            val lp = f("localport")
            if (lp != null && lp != "any" && lp != port.toString()) continue
            val proto = f("protocol")
            if (proto != null && proto != "any" && proto != "tcp") continue
            val prog = f("program")
            val mine = programPath != null && prog == programPath.lowercase()
            if (prog == null || prog == "any" || mine) return r.name
        }
        return null
    }
}
