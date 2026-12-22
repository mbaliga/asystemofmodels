package xyz.mdhv.asom.desktop.provider

import java.net.URI
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.catalogue.ProviderEntry
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.desktop.vault.DesktopKeyVault
import xyz.mdhv.asom.meshrouter.CloudExecutor
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.routing.CooldownRegistry
import xyz.mdhv.asom.routing.LatencyTracker
import xyz.mdhv.asom.server.driver.AnthropicDriver
import xyz.mdhv.asom.server.driver.OpenAICompatDriver
import xyz.mdhv.asom.server.driver.ProviderDriver

/**
 * The provider seam of the desktop node (owner directive 2026-12-08, item 3: cloud models in the mesh).
 *
 * A node that holds a BYOK key for a provider in its OWN vault has that provider as a cloud member of its own router: the provider appears in the
 * snapshot's frozen cloud view, the planner may place an attempt on it, and [executor] runs the attempt through the `:server` provider drivers with this node's key.
 * The key is read from the [DesktopKeyVault] at the moment of the call (never from `node.json`, never from the wire) and goes to exactly one place: the driver's
 * `Authorization` header toward the provider. A cloud attempt's rows are the pipeline's: an intent row that must be durable before [executor] is called (a ledger that
 * cannot take it sends nothing: `ExecResult.LedgerUnavailable`), an outcome row and the one terminal row, all built from the record this seam returns.
 *
 * What it does NOT do, and why (docs/s3/DESKTOP.md "Cloud members"): a peer does not borrow A's cloud models over the mesh. The S3 frames, the banded STATE (`held` is a list
 * of catalogue FILE hashes) and the signed benchmark manifest have no member kind other than a model file, and `core/` is not changed here. A node's cloud members are
 * therefore local to its own router; what a peer learns about them is nothing, so a key can never travel because there is no field it could travel in.
 */
class ProviderSeam(
    private val vault: DesktopKeyVault,
    private val base: () -> Catalogue,
    private val override: ProviderOverride = ProviderOverride.NONE,
    private val drivers: (ProviderKind) -> ProviderDriver = DEFAULT_DRIVERS,
    private val table: List<ProviderEntry> = ProviderTable.load(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val cooldowns = CooldownRegistry(clock)
    val latency = LatencyTracker()

    /** The providers this node can name, each with the (test-only) base URL override applied. Production: the catalogue's own https hosts. */
    fun providers(): List<ProviderEntry> = table.map { p -> override.urlFor(p.id)?.let { p.copy(baseUrl = it) } ?: p }

    fun provider(id: String): ProviderEntry? = providers().firstOrNull { it.id == id }

    /** The base catalogue (local models) plus the providers: the cloud view of the planner. */
    fun catalogue(): Catalogue = base().copy(providers = providers())

    /** The key name in the vault is the provider id (`asom keys add openrouter`). Null when the vault is locked, absent or empty. Callers wipe the copy. */
    internal fun keyFor(providerId: String): CharArray? = try {
        if (vault.locked) null else vault.get(providerId)?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    fun keyedProviders(): Set<String> {
        val names = try { if (vault.locked) emptyList() else vault.names() } catch (_: Exception) { emptyList() }
        return providers().map { it.id }.filter { it in names }.toSet()
    }

    /** What this node offers as cloud members: class, provider, model ids. No key material, no key length, no URL. */
    fun members(): List<CloudMember> {
        val keyed = keyedProviders()
        return providers().filter { it.id in keyed }.map { CloudMember(CLASS, it.id, it.displayName, it.kind.name.lowercase().replace('_', '-'), it.models.sorted(), it.programmaticAllowed, it.trainsOnData) }
    }

    fun frozenCloud(): FrozenCloudView {
        val keyed = keyedProviders()
        return FrozenCloudView(catalogue(), keyed, cooldowns.let { c -> providers().mapNotNull { p -> c.coolingUntil(p.id)?.let { p.id to it } }.toMap() }, latency.snapshot())
    }

    fun executor(): CloudExecutor = ProviderCloudExecutor(this, drivers, clock)

    /** Defence in depth for "no cleartext beyond localhost": a provider endpoint is https, or an override that [ProviderOverride] approved. */
    internal fun endpointAllowed(p: ProviderEntry): Boolean {
        val u = runCatching { URI(p.baseUrl) }.getOrNull() ?: return false
        return u.scheme.equals("https", true) || override.urlFor(p.id) == p.baseUrl
    }

    companion object {
        const val CLASS = "cloud"
        val DEFAULT_DRIVERS: (ProviderKind) -> ProviderDriver = { kind ->
            when (kind) {
                ProviderKind.OPENAI_COMPAT -> openai
                ProviderKind.ANTHROPIC -> anthropic
            }
        }
        private val openai by lazy { OpenAICompatDriver() }
        private val anthropic by lazy { AnthropicDriver() }
    }
}

/** A cloud member as it is shown: class, provider id and models. Never a key, a key length or an endpoint. */
data class CloudMember(
    val cls: String,
    val providerId: String,
    val displayName: String,
    val kind: String,
    val models: List<String>,
    val programmaticAllowed: Boolean,
    val trainsOnData: Boolean,
)

/** The providers a desktop node knows: the committed fixture `fixtures/catalogue.v1.json` (the owner's CATALOGUE_URL is OWNER-FILL), minus the reserved `.example` placeholders. */
object ProviderTable {
    const val RESOURCE = "/xyz/mdhv/asom/desktop/provider/providers.v1.json"

    fun load(): List<ProviderEntry> {
        val raw = (ProviderTable::class.java.getResourceAsStream(RESOURCE) ?: error("provider table missing: $RESOURCE")).use { it.readBytes() }.toString(Charsets.UTF_8)
        return CatalogueParser.parse(raw).providers.filter { p -> runCatching { URI(p.baseUrl).host }.getOrNull()?.endsWith(".example") != true }
    }
}

class ProviderOverrideRefused(message: String) : IllegalArgumentException(message)

/**
 * TEST ONLY. A map of provider id to a base URL that replaces the provider's real https endpoint, so a mock provider can stand behind a node in the fleet and in tests.
 * It exists only where the test kit exists: [parse] refuses unless the caller says the test kit is present (`ASOM_TESTKIT=1` and the loopback sentinel), and every URL
 * must be http or https on a LITERAL loopback address or a literal address of the fleet's docker-internal mock network ([FLEET_PREFIX]); a name, a public address or
 * any other private address is refused. No package launcher has this switch; the production catalogue endpoints are untouched.
 */
class ProviderOverride private constructor(private val urls: Map<String, String>) {
    fun urlFor(id: String): String? = urls[id]
    val isEmpty: Boolean get() = urls.isEmpty()

    /** The line a node prints at start: what is overridden, labelled, never a key. */
    fun banner(): String = "provider-override=TEST ONLY " + urls.entries.sortedBy { it.key }.joinToString(",") { "${it.key}->${it.value}" }

    companion object {
        val NONE = ProviderOverride(emptyMap())
        const val ENV = "ASOM_TEST_PROVIDER_URLS"

        /** The fleet's `docker network create --internal --subnet 172.30.0.0/24`: the mock provider is a literal address in it. */
        const val FLEET_PREFIX = "172.30.0."

        fun parse(spec: String, testkitPresent: Boolean, known: Set<String>): ProviderOverride {
            if (!testkitPresent) throw ProviderOverrideRefused("$ENV is TEST ONLY and needs the test kit (ASOM_TESTKIT=1, the loopback sentinel and -Dasom.mesh.testLoopback=true)")
            val out = LinkedHashMap<String, String>()
            for (part in spec.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
                val eq = part.indexOf('=')
                if (eq <= 0) throw ProviderOverrideRefused("bad entry (want id=url): ${part.take(40)}")
                val id = part.substring(0, eq).trim()
                val url = part.substring(eq + 1).trim()
                if (id !in known) throw ProviderOverrideRefused("unknown provider id '$id'")
                checkUrl(url)
                out[id] = url
            }
            return ProviderOverride(out)
        }

        fun checkUrl(url: String) {
            val u = try { URI(url) } catch (e: Exception) { throw ProviderOverrideRefused("not a URL") }
            if (u.scheme?.lowercase() !in setOf("http", "https")) throw ProviderOverrideRefused("only http or https")
            if (u.userInfo != null) throw ProviderOverrideRefused("no credentials in a URL")
            val host = u.host ?: throw ProviderOverrideRefused("no host")
            val octets = host.split('.').takeIf { it.size == 4 && it.all { o -> o.isNotEmpty() && o.length <= 3 && o.all(Char::isDigit) } }?.map { it.toInt() }
            val loopback = host == "[::1]" || (octets != null && octets.all { it in 0..255 } && octets[0] == 127)
            val fleet = octets != null && octets.all { it in 0..255 } && host.startsWith(FLEET_PREFIX)
            if (octets == null && host != "[::1]") throw ProviderOverrideRefused("the host must be a literal address, not a name")
            if (!(loopback || fleet)) throw ProviderOverrideRefused("the host must be a loopback address or an address of the fleet's internal mock network")
        }
    }
}
