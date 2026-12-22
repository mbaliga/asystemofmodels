package xyz.mdhv.asom.desktop.mesh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostExposureTest {
    private fun nft(port: Int, table: String = "asom_mesh", verdict: String = "drop") = """
        {"nftables":[{"metainfo":{"version":"1.0.9"}},
        {"table":{"family":"inet","name":"$table"}},
        {"rule":{"family":"inet","table":"$table","chain":"input","expr":[
          {"match":{"op":"!=","left":{"meta":{"key":"iifname"}},"right":{"set":["eth0"]}}},
          {"match":{"op":"==","left":{"payload":{"protocol":"tcp","field":"dport"}},"right":$port}},
          {"$verdict":null}]}}]}
    """.trimIndent()

    @Test
    fun `the printed nft rule names the port and only the confirmed interfaces, and rejects unsafe names`() {
        val r = WeakHost.nftRule(11436, listOf("eth0", "wlan0"))
        assertTrue("tcp dport 11436 drop" in r)
        assertTrue("iifname != { \"eth0\", \"wlan0\" }" in r)
        assertFailsWith<IllegalArgumentException> { WeakHost.nftRule(11436, listOf("eth0\" accept #")) }
        assertFailsWith<IllegalArgumentException> { WeakHost.nftRule(11436, emptyList()) }
    }

    @Test
    fun `the read-only check reports present, absent or unknown and never absent for an unreadable ruleset`() {
        assertEquals(ExposureRule.PRESENT, WeakHost.check(nft(11436), 11436))
        assertEquals(ExposureRule.ABSENT, WeakHost.check(nft(11436), 11437), "another port")
        assertEquals(ExposureRule.ABSENT, WeakHost.check(nft(11436, table = "other"), 11436))
        assertEquals(ExposureRule.ABSENT, WeakHost.check(nft(11436, verdict = "accept"), 11436))
        assertEquals(ExposureRule.UNKNOWN, WeakHost.check(null, 11436))
        assertEquals(ExposureRule.UNKNOWN, WeakHost.check("", 11436))
        assertEquals(ExposureRule.UNKNOWN, WeakHost.check("not json", 11436))
        assertEquals("weak-host exposure: rule absent", WeakHost.statusLine(ExposureRule.ABSENT))
    }

    @Test
    fun `the Windows rule is printed with the exact scopes and the check needs all of them`() {
        assertEquals(
            "netsh advfirewall firewall add rule name=\"asom mesh 11436\" dir=in action=allow protocol=TCP localport=11436 remoteip=localsubnet profile=private interfacetype=wireless",
            MeshFirewall.printed(11436, WinIfaceType.WIRELESS),
        )
        val good = mapOf("enabled" to "Yes", "direction" to "In", "action" to "Allow", "protocol" to "TCP", "localport" to "11436", "remoteip" to "LocalSubnet", "profiles" to "Private", "interfacetypes" to "LAN")
        fun rule(vararg over: Pair<String, String>) = listOf(MeshFirewall.RuleFacts("asom mesh 11436", good + over))
        assertTrue(MeshFirewall.satisfies(rule(), 11436, WinIfaceType.LAN))
        assertFalse(MeshFirewall.satisfies(rule(), 11436, WinIfaceType.WIRELESS), "other interface type")
        assertFalse(MeshFirewall.satisfies(rule("profiles" to "Private,Public"), 11436, WinIfaceType.LAN), "a rule lacking profile=private only")
        assertFalse(MeshFirewall.satisfies(rule("remoteip" to "Any"), 11436, WinIfaceType.LAN))
        assertFalse(MeshFirewall.satisfies(rule("enabled" to "No"), 11436, WinIfaceType.LAN))
        assertFalse(MeshFirewall.satisfies(rule(), 11437, WinIfaceType.LAN), "another port")
        assertFalse(MeshFirewall.satisfies(emptyList(), 11436, WinIfaceType.LAN))
    }
}
