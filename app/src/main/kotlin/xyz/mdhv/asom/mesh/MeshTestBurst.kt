package xyz.mdhv.asom.mesh

import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.models.LocalChatClient

/**
 * "Mesh test burst" (Devices screen): [count] short non-stream requests through the phone's own 127.0.0.1 API under the router's `auto` policy, answered with the
 * echo headers of each, so the owner can read where the mesh placed them (this phone, a paired device, or the cloud) and whether a failover happened. The requests are
 * ordinary local-caller requests of the owner's own caller (`device-owner`), which must have "Use my devices" on: with it off the answer says so instead of
 * silently running local-only. Nothing here talks to any network except 127.0.0.1; whatever leaves the phone leaves through the same ledgered paths as any request.
 */
object MeshTestBurst {
    const val OWNER_CALLER = "device-owner"

    fun run(settings: Settings, token: String, model: String, count: Int = 6): String {
        if (!settings.meshEnabled) return "Use my devices is off."
        if (!settings.appUsesMesh(OWNER_CALLER)) return "Turn on 'devices' for $OWNER_CALLER in the app list above, then run the burst."
        val tally = LinkedHashMap<String, Int>()
        var failovers = 0
        var errors = 0
        repeat(count) { i ->
            try {
                val e = LocalChatClient.completeOnce(token, model, "Burst $i: reply with one word.", "auto")
                if (e.status !in 200..299) errors++
                tally.merge("${e.egress ?: "?"} ${e.servedBy ?: "-"}", 1, Int::plus)
                if (e.failover != null) failovers++
            } catch (_: Exception) {
                errors++
            }
        }
        return buildString {
            append("$count requests: ")
            append(tally.entries.joinToString("; ") { "${it.value} x ${it.key}" }.ifEmpty { "none answered" })
            append("; failovers $failovers; errors $errors.")
        }
    }
}
