package xyz.mdhv.asom.desktop.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.Captured
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport
import xyz.mdhv.asom.desktop.control.NodeNotRunningException

class MeshCliTest {
    private val status = ControlResponse(1, true, result = buildJsonObject {
        put("enabled", true); put("nodeTag", "abcd"); put("hostLabel", "shared-uid"); put("fsm", "OFF"); put("engine", false); put("port", 11436)
        put("listener", buildJsonObject { put("open", false); put("reason", null as String?); put("bound", JsonArray(emptyList())) })
        put("networks", buildJsonArray { add(buildJsonObject { put("id", "eth0"); put("kind", "ETHERNET"); put("confirmation", "MATCH") }) })
        put("peers", buildJsonArray { add(buildJsonObject { put("tag", "zzzz"); put("name", "Studio"); put("status", "PAIRED"); put("inbound", JsonArray(listOf(JsonPrimitive("state")))); put("route", true) }) })
        put("advisor", buildJsonObject { put("state", "off"); put("model", null as String?) }); put("trace", false)
    })

    private fun run(vararg w: String, nft: String? = null, transport: ControlTransport? = ControlTransport { _, _ -> status }): Triple<Int, String, String> {
        val cap = Captured()
        val code = MeshCli(cap.env(), transport, false) { nft }.run(w.toList()) ?: -1
        return Triple(code, cap.outText, cap.errText)
    }

    @Test
    fun `mesh status shows the peer as self-reported, the listener closed and the weak-host line unknown when the ruleset cannot be read`() {
        val (code, out, _) = run("mesh", "status")
        assertEquals(0, code)
        assertTrue("listener:    closed" in out && "peer - Studio (self-reported)" in out, out)
        if (System.getProperty("os.name").startsWith("Linux")) assertTrue("weak-host exposure: rule unknown" in out, out)
    }

    @Test
    fun `doctor prints the nft rule for the confirmed interface and never applies it, and says present, absent or unknown from a read-only listing`() {
        val (_, outUnknown, _) = run("doctor", nft = null)
        assertTrue("iifname != { \"eth0\" } tcp dport 11436 drop" in outUnknown, outUnknown)
        assertTrue("weak-host exposure: rule unknown" in outUnknown && "IC-1" in outUnknown, outUnknown)
        val absent = """{"nftables":[{"metainfo":{"version":"1.0"}}]}"""
        assertTrue("rule absent" in run("doctor", nft = absent).second)
        val present = """{"nftables":[{"rule":{"family":"inet","table":"asom_mesh","chain":"input","expr":[{"match":{"op":"==","left":{"payload":{"protocol":"tcp","field":"dport"}},"right":11436}},{"drop":null}]}}]}"""
        assertTrue("rule present" in run("doctor", nft = present).second)
    }

    @Test
    fun `doctor --rule-only prints nothing but the rule, even when the ruleset cannot be read, so it can be piped to nft -f -`() {
        val (code, out, err) = run("doctor", "--rule-only", nft = null)
        assertEquals(0, code)
        assertTrue(out.lines().filter { it.isNotBlank() }.all { it.startsWith("#") || it.startsWith("table ") || it.startsWith("  ") || it.startsWith("}") }, out)
        assertTrue("iifname != { \"eth0\" } tcp dport 11436 drop" in out && "weak-host exposure" !in out && "IC-1" !in out && "could not be read" !in out && err.isEmpty(), out + err)
        val none = run("doctor", "--rule-only", transport = null)
        assertEquals(ExitCodes.ERROR, none.first)
        assertEquals("", none.second)
    }

    @Test
    fun `mesh firewall prints the netsh rule for the type of the confirmed network and never applies it`() {
        val eth = run("mesh", "firewall")
        assertEquals(0, eth.first)
        assertTrue("netsh advfirewall firewall add rule name=\"asom mesh 11436\" dir=in action=allow protocol=TCP localport=11436 remoteip=localsubnet profile=private interfacetype=lan" in eth.second, eth.second)
        assertTrue("wireless" !in eth.second, "only the confirmed Ethernet network's type is printed")
        val flagged = run("mesh", "firewall", "--type", "wireless", "--port", "12000", transport = null)
        assertEquals(0, flagged.first)
        assertTrue("localport=12000" in flagged.second && "interfacetype=wireless" in flagged.second && "name=\"asom mesh 12000\"" in flagged.second, flagged.second)
        // no node, no flag: nothing to read the type from
        val none = run("mesh", "firewall", transport = null)
        assertEquals(2, none.first)
        assertTrue("--type" in none.third, none.third)
        assertEquals(2, run("mesh", "firewall", "--type", "bluetooth", transport = null).first)
    }

    @Test
    fun `a refused verb exits 78, a node that is not running exits 1 with a sentence, and a declined one exits 1`() {
        val forbidden = ControlTransport { r, _ -> ControlResponse(r.id, false, ControlCode.FORBIDDEN, "mesh-enable needs the caller's controlling terminal") }
        val (c1, _, e1) = run("mesh", "enable", transport = forbidden)
        assertEquals(78, c1); assertTrue("FORBIDDEN" in e1, e1)
        val down = ControlTransport { _, _ -> throw NodeNotRunningException("no control socket at /x") }
        val (c2, _, e2) = run("lend", "off", transport = down)
        assertEquals(1, c2); assertTrue("no running node" in e2, e2)
    }

    @Test
    fun `chat prints the delta content of SSE events, and plain tokens as they come`() {
        val sse = ControlTransport { r, on ->
            on(ControlStream.chunk(r.id, "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\ndata: [DONE]\n\n"))
            ControlStream.end(r.id)
        }
        assertEquals("Hello\n", run("chat", "m", "hi", transport = sse).second.replace(System.lineSeparator(), "\n"))
        val plain = ControlTransport { r, on -> on(ControlStream.chunk(r.id, "tok0 ")); on(ControlStream.chunk(r.id, "tok1 ")); ControlStream.end(r.id) }
        assertEquals("tok0 tok1 \n", run("chat", "m", "hi", transport = plain).second.replace(System.lineSeparator(), "\n"))
    }

    @Test
    fun `the request each verb sends is the one the control set names`() {
        val seen = ArrayList<ControlRequest>()
        val t = ControlTransport { r, _ -> seen += r; ControlResponse(r.id, true, result = JsonObject(emptyMap())) }
        for (w in listOf(
            listOf("mesh", "enable"), listOf("mesh", "disable"), listOf("lan", "confirm", "eth0"), listOf("pair", "show"), listOf("pair", "scan-link", "asom-pair:1?x"), listOf("peers", "suspend", "p"),
            listOf("peers", "forget", "p"), listOf("revoke", "p"), listOf("manifest", "share", "p"), listOf("advisor", "on", "m"), listOf("mesh", "lend", "off"), listOf("keys", "remove", "n"), listOf("mesh", "trace", "on"),
        )) run(*w.toTypedArray(), transport = t)
        assertEquals(
            listOf(
                ControlCommand.MESH_ENABLE, ControlCommand.MESH_DISABLE, ControlCommand.LAN_CONFIRM, ControlCommand.PAIR_SHOW, ControlCommand.PAIR_JOIN, ControlCommand.PEER_SUSPEND,
                ControlCommand.PEER_FORGET, ControlCommand.PEER_REVOKE, ControlCommand.MANIFEST_SHARE, ControlCommand.ADVISOR, ControlCommand.LEND, ControlCommand.KEYS_REMOVE, ControlCommand.TRACE_ON,
            ),
            seen.map { it.command },
        )
    }
}
