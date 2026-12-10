package xyz.mdhv.asom.mesh.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.mesh.net.ConfirmationState
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.NetworkConfirmations

class NetworkTest {
    private fun net(handle: Long = 7, name: String = "wlan0", wifi: Boolean = true, eth: Boolean = false, vpn: Boolean = false, cell: Boolean = false, gw: String? = "192.168.1.1", addrs: List<String> = listOf("192.168.1.20")) =
        AndroidNet(handle, name, wifi, eth, vpn, cell, false, addrs, gw, listOf("192.168.1.1"))

    @Test fun `wifi and ethernet are LAN kinds, cellular is never offered, a VPN only when selected`() {
        assertEquals(IfaceKind.WIFI, AndroidInterfaces.kindOf(net(), false))
        assertEquals(IfaceKind.ETHERNET, AndroidInterfaces.kindOf(net(wifi = false, eth = true), false))
        assertNull(AndroidInterfaces.kindOf(net(wifi = false, cell = true), false))
        assertNull(AndroidInterfaces.kindOf(net(wifi = true, cell = true), true), "a network with the cellular transport is never offered, even with other transports")
        assertNull(AndroidInterfaces.kindOf(net(wifi = false, vpn = true), false))
        assertEquals(IfaceKind.OVERLAY, AndroidInterfaces.kindOf(net(wifi = false, vpn = true), true))
        assertNull(AndroidInterfaces.toIface(net(wifi = false, cell = true, name = "rmnet0", addrs = listOf("10.20.30.40")), true))
    }

    @Test fun `the fingerprint covers iface, gateway, DNS and the Network handle`() {
        val a = AndroidInterfaces.toIface(net(), false)!!.fingerprint
        assertEquals(a, AndroidInterfaces.toIface(net(), false)!!.fingerprint)
        assertNotEquals(a, AndroidInterfaces.toIface(net(handle = 8), false)!!.fingerprint, "a new Network handle is a fingerprint change")
        assertNotEquals(a, AndroidInterfaces.toIface(net(gw = "192.168.1.254"), false)!!.fingerprint)
        assertNotEquals(a, AndroidInterfaces.toIface(net(name = "wlan1"), false)!!.fingerprint)
        // no default route: the no-gateway form
        assertTrue(AndroidInterfaces.toIface(net(gw = null), false)!!.fingerprint.endsWith(":n"))
    }

    private class Fake(var nets: List<AndroidNet>, var overlay: Boolean = false) : InterfaceProvider {
        override fun list() = nets.mapNotNull { AndroidInterfaces.toIface(it, overlay) }
    }

    @Test fun `a new Network for the confirmed interface closes the listener until the owner reconfirms (E3 case 7, JVM half)`() {
        val p = Fake(listOf(net(handle = 7)))
        val conf = NetworkConfirmations()
        val watch = NetworkChangeWatch(p, conf)
        val i = p.list().single()
        assertTrue(conf.confirm(i) is NetworkConfirmations.ConfirmResult.Confirmed)
        assertEquals(listOf("192.168.1.20"), conf.eligible(p.list()).addresses)
        assertFalse(conf.eligible(p.list()).mustClose)
        assertFalse(watch.needsReconfirm)

        // the OS hands out a new Network (reconnect or roam): same interface name, same address, same gateway
        p.nets = listOf(net(handle = 9))
        val e = conf.eligible(p.list())
        assertTrue(e.mustClose, "the core closes every listener socket when a confirmed network changed")
        assertTrue(e.addresses.isEmpty(), "and nothing is eligible until reconfirmed")
        val pending = watch.pending().single()
        assertEquals(ConfirmationState.CHANGED, pending.state)
        assertTrue(pending.why.contains("paused"))

        // the one-tap reconfirm
        assertTrue(conf.confirm(p.list().single()) is NetworkConfirmations.ConfirmResult.Confirmed)
        assertFalse(watch.needsReconfirm)
        assertEquals(listOf("192.168.1.20"), conf.eligible(p.list()).addresses)
    }

    @Test fun `an address change within the same Network rebinds without a reconfirm`() {
        val p = Fake(listOf(net(addrs = listOf("192.168.1.20"))))
        val conf = NetworkConfirmations()
        conf.confirm(p.list().single())
        p.nets = listOf(net(addrs = listOf("192.168.1.31")))
        val e = conf.eligible(p.list())
        assertFalse(e.mustClose)
        assertEquals(listOf("192.168.1.31"), e.addresses)
    }

    @Test fun `a vanished interface is GONE and cellular can never be confirmed`() {
        val p = Fake(listOf(net()))
        val conf = NetworkConfirmations()
        conf.confirm(p.list().single())
        val watch = NetworkChangeWatch(p, conf)
        p.nets = emptyList()
        assertEquals(ConfirmationState.GONE, watch.pending().single().state)
        // cellular is not even in the list, so it cannot reach confirm()
        assertTrue(Fake(listOf(net(wifi = false, cell = true, name = "rmnet0"))).list().isEmpty())
    }
}
