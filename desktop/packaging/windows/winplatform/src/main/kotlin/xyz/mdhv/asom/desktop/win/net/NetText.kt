package xyz.mdhv.asom.desktop.win.net

/**
 * Parsers for the output of the two read-only network tools the mesh interface reader uses. They read numbers, not labels: the column and header
 * words of `route print` and `arp -a` are localised, the dotted quads and the MAC are not, so a line is recognised by its shape.
 * A line that does not have the shape is skipped; nothing is guessed. The samples in the tests are SYNTHETIC (written from the documented layout, not captured on a machine).
 */
data class RouteRow(val destination: String, val netmask: String, val gateway: String?, val interfaceIp: String, val metric: Int)

object RoutePrint {
    private val IP = "(\\d{1,3}(?:\\.\\d{1,3}){3})"
    private val ROW = Regex("^\\s*$IP\\s+$IP\\s+(\\S+(?: \\S+)?)\\s+$IP\\s+(\\d+)\\s*$")
    private val QUAD = Regex("^$IP$")

    /** Every IPv4 route row. The gateway is null for an on-link row (any non-address word, in any language). */
    fun parse(text: String): List<RouteRow> = text.lineSequence().mapNotNull { line ->
        val m = ROW.matchEntire(line.trimEnd('\r')) ?: return@mapNotNull null
        val g = m.groupValues[3].trim()
        if (!validQuad(m.groupValues[1]) || !validQuad(m.groupValues[2]) || !validQuad(m.groupValues[4])) return@mapNotNull null
        RouteRow(m.groupValues[1], m.groupValues[2], g.takeIf { QUAD.matches(it) && validQuad(it) }, m.groupValues[4], m.groupValues[5].toIntOrNull() ?: return@mapNotNull null)
    }.toList()

    private fun validQuad(s: String) = s.split('.').all { (it.toIntOrNull() ?: 256) in 0..255 }

    private fun isZeroQuad(s: String) = s.split('.').all { it == "0" }

    /** The default routes: destination and mask both all-zero, with a gateway. */
    fun defaultRoutes(rows: List<RouteRow>): List<RouteRow> = rows.filter { isZeroQuad(it.destination) && isZeroQuad(it.netmask) && it.gateway != null }

    /** The gateway of the lowest-metric default route that leaves through [interfaceIp], or null. */
    fun gatewayFor(rows: List<RouteRow>, interfaceIp: String): String? = defaultRoutes(rows).filter { it.interfaceIp == interfaceIp }.minByOrNull { it.metric }?.gateway
}

object ArpTable {
    private val HEADER = Regex("^\\S+:\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})\\s+---")
    private val ENTRY = Regex("^\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})\\s+([0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5})\\s+\\S+\\s*$")

    /** interface address -> (neighbour address -> MAC as lower-case `aa:bb:cc:dd:ee:ff`). Multicast (01-00-5e) and broadcast (ff-ff-ff-ff-ff-ff) entries are not neighbours and are dropped. */
    fun parse(text: String): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, MutableMap<String, String>>()
        var cur: MutableMap<String, String>? = null
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            HEADER.find(line)?.let { cur = out.getOrPut(it.groupValues[1]) { LinkedHashMap() }; return@let }
            val e = ENTRY.matchEntire(line) ?: continue
            val mac = e.groupValues[2].lowercase().replace('-', ':')
            if (mac == "ff:ff:ff:ff:ff:ff" || mac.startsWith("01:00:5e")) continue
            cur?.put(e.groupValues[1], mac)
        }
        return out
    }
}
