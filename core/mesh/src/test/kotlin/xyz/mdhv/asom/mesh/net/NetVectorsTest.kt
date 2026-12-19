package xyz.mdhv.asom.mesh.net

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JNull
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.manifest.json.ParseResult
import xyz.mdhv.asom.manifest.json.StrictJson
import xyz.mdhv.asom.mesh.pairing.AddrPolicy

private fun loadVectors(name: String): List<JObject> {
    val bytes = NetVectorsTest::class.java.getResourceAsStream("/conformance/$name")!!.readBytes()
    val doc = (StrictJson.parse(bytes) as ParseResult.Ok).value as JObject
    return (doc["vectors"] as JArray).items.map { it as JObject }
}

private fun JValue?.str() = (this as JString).value
private fun JValue?.strOrNull() = (this as? JString)?.value

/** W09 (S3, oracle: self; fingerprints from a Python hashlib oracle) and W10 (destination eligibility). */
class NetVectorsTest {
    private fun ifaceOf(o: JObject): Iface {
        val kind = IfaceKind.valueOf(o["ifaceKind"].str())
        val fp = when {
            o["gateway"] != null -> Fingerprint.withGateway(kind, o["gateway"].str(), o["mac"].strOrNull())
            o["subnet"] != null -> Fingerprint.noGateway(kind, o["subnet"].str())
            else -> ""
        }
        return Iface(o["id"].str(), "n-" + o["id"].str(), kind, (o["addresses"] as JArray).items.map { it.str() }, fp)
    }

    @Test
    fun `W09 has at least fifteen vectors and every one passes`() {
        val vs = loadVectors("W09-fingerprint.json")
        assertTrue(vs.size >= 15, "vectors: ${vs.size}")
        for (v in vs) {
            val id = v["id"].str()
            val inp = v["input"] as JObject
            val exp = v["expect"] as JObject
            when (inp["kind"].str()) {
                "fingerprint" -> {
                    val kind = IfaceKind.valueOf(inp["ifaceKind"].str())
                    val got = if (inp["subnet"] != null) Fingerprint.noGateway(kind, inp["subnet"].str())
                    else Fingerprint.withGateway(kind, inp["gateway"].str(), inp["mac"].strOrNull())
                    assertEquals(exp["ok"].str(), got, id)
                }
                "match" -> {
                    val a = ifaceOf(inp["confirmed"] as JObject)
                    val b = ifaceOf(inp["current"] as JObject)
                    val c = NetworkConfirmations()
                    assertTrue(c.confirm(a) is NetworkConfirmations.ConfirmResult.Confirmed, id)
                    // the interface identity is the same; the current one reports the new state
                    val state = c.stateOf(c.all().single(), listOf(b.copy(id = a.id)))
                    assertEquals(exp["ok"].str(), state.name, id)
                }
                "matchRaw" -> assertEquals(false, Fingerprint.matches(inp["confirmed"].str(), inp["current"].str()), id)
                "eligible" -> {
                    val c = NetworkConfirmations()
                    for (i in (inp["confirm"] as JArray).items) assertTrue(c.confirm(ifaceOf(i as JObject)) is NetworkConfirmations.ConfirmResult.Confirmed, id)
                    val r = c.eligible((inp["now"] as JArray).items.map { ifaceOf(it as JObject) })
                    val ok = exp["ok"] as JObject
                    assertEquals((ok["addresses"] as JArray).items.map { it.str() }, r.addresses, id)
                    assertEquals((ok["mustClose"] as JBool).value, r.mustClose, id)
                }
                "confirm" -> {
                    val r = NetworkConfirmations().confirm(ifaceOf(inp["iface"] as JObject))
                    if (exp["ok"] != null) assertTrue(r is NetworkConfirmations.ConfirmResult.Confirmed, id)
                    else assertEquals(exp["reject"].str(), (r as NetworkConfirmations.ConfirmResult.Refused).code, id)
                }
                else -> error("unknown W09 kind")
            }
        }
    }

    @Test
    fun `W10 has at least twenty-five vectors covering every source and every one passes`() {
        val vs = loadVectors("W10-dest-eligibility.json")
        assertTrue(vs.size >= 25, "vectors: ${vs.size}")
        val sources = HashSet<String>()
        for (v in vs) {
            val id = v["id"].str()
            val inp = v["input"] as JObject
            val exp = v["expect"] as JObject
            sources += inp["source"].str()
            val src = EndpointSource.entries.single { it.wire == inp["source"].str() }
            val got = DestinationEligibility.check(
                inp["addr"].str(), (inp["port"] as JInt).value.toInt(), src, (inp["overlaySelected"] as JBool).value, AddrPolicy.valueOf(inp["policy"].str()),
            )
            if (exp["ok"] != null) assertEquals(Destination.Eligible, got, id) else assertEquals(Destination.Refused(exp["reject"].str()), got, id)
        }
        assertEquals(setOf("qr", "hello", "user", "lastKnown"), sources)
    }

    @Test
    fun `a refinement upgrades the stored fingerprint but a malformed one never matches`() {
        val a0 = Iface("ifindex:2", "w", IfaceKind.WIFI, listOf("10.0.0.4"), Fingerprint.withGateway(IfaceKind.WIFI, "10.0.0.1", null))
        val a1 = a0.copy(fingerprint = Fingerprint.withGateway(IfaceKind.WIFI, "10.0.0.1", "aa:bb:cc:dd:ee:ff"))
        val c = NetworkConfirmations()
        c.confirm(a0)
        assertEquals(ConfirmationState.MATCH, c.states(listOf(a1))["ifindex:2"])
        assertEquals(a1.fingerprint, c.all().single().fingerprint)
        // once refined, a different MAC is a change
        val a2 = a0.copy(fingerprint = Fingerprint.withGateway(IfaceKind.WIFI, "10.0.0.1", "11:22:33:44:55:66"))
        assertEquals(ConfirmationState.CHANGED, c.states(listOf(a2))["ifindex:2"])
    }

    @Test
    fun `JvmInterfaceProvider classifies by sysfs type and never by name`() {
        val root = Files.createTempDirectory("sysfs")
        fun dev(name: String, type: Int, uevent: String = "", wireless: Boolean = false) {
            val d = root.resolve("sys").resolve(name)
            Files.createDirectories(d)
            Files.writeString(d.resolve("type"), "$type\n")
            Files.writeString(d.resolve("uevent"), uevent)
            if (wireless) Files.createDirectories(d.resolve("wireless"))
        }
        // the names are deliberately misleading
        dev("wlan0", 1)                                  // looks like Wi-Fi, is plain Ethernet
        dev("eth9", 1, wireless = true)                  // looks like Ethernet, is Wi-Fi
        dev("lo", 772)
        dev("wg0", 65534)
        dev("usb0", 1, "DEVTYPE=wwan\n")
        dev("weird0", 24)
        val proc = root.resolve("proc")
        Files.createDirectories(proc)
        Files.writeString(proc.resolve("route"), "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\nwlan0\t00000000\t0101A8C0\t0003\t0\t0\t0\t00000000\t0\t0\t0\n")
        Files.writeString(proc.resolve("arp"), "IP address       HW type     Flags       HW address            Mask     Device\n192.168.1.1      0x1         0x2         aa:bb:cc:dd:ee:01     *        wlan0\n")
        val ifs = listOf(
            JvmNetIf("wlan0", 2, true, listOf("192.168.1.20")), JvmNetIf("eth9", 3, true, listOf("10.0.0.2")),
            JvmNetIf("lo", 1, true, listOf("127.0.0.1")), JvmNetIf("wg0", 4, true, listOf("100.64.0.9")),
            JvmNetIf("usb0", 5, true, listOf("10.1.1.1")), JvmNetIf("weird0", 6, true, listOf("10.2.2.2")), JvmNetIf("down0", 7, false, emptyList()),
        )
        val p = JvmInterfaceProvider(root.resolve("sys"), proc, true) { ifs }
        val byName = p.list().associateBy { it.name }
        assertEquals(IfaceKind.ETHERNET, byName["wlan0"]!!.kind)
        assertEquals(IfaceKind.WIFI, byName["eth9"]!!.kind)
        assertEquals(IfaceKind.LOOPBACK, byName["lo"]!!.kind)
        assertEquals(IfaceKind.OVERLAY, byName["wg0"]!!.kind)
        assertEquals(IfaceKind.CELLULAR, byName["usb0"]!!.kind)
        assertEquals(IfaceKind.OTHER, byName["weird0"]!!.kind)
        assertTrue("down0" !in byName)
        // the default route 0101A8C0 is 192.168.1.1; its complete ARP entry gives the MAC
        assertEquals(Fingerprint.withGateway(IfaceKind.ETHERNET, "192.168.1.1", "aa:bb:cc:dd:ee:01"), byName["wlan0"]!!.fingerprint)
        // no default route on eth9: the no-gw form over the IPv4 subnet (no prefix known: the address itself)
        assertEquals(Fingerprint.noGateway(IfaceKind.WIFI, "10.0.0.2"), byName["eth9"]!!.fingerprint)
        // a non-Linux host classifies everything OTHER, which can never be confirmed
        val other = JvmInterfaceProvider(root.resolve("sys"), proc, false) { ifs }.list()
        assertTrue(other.all { it.kind == IfaceKind.OTHER })
        assertTrue(other.all { NetworkConfirmations().confirm(it) is NetworkConfirmations.ConfirmResult.Refused })
    }

    @Suppress("unused")
    private val unusedNull: JValue = JNull
}
