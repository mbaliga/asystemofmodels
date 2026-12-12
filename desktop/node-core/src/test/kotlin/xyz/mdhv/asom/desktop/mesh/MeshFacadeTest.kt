package xyz.mdhv.asom.desktop.mesh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.Report
import xyz.mdhv.asom.desktop.governor.LenderState

/**
 * The in-process port the Compose app uses (S3 stage B): the same service, plain data. Two real nodes in one JVM (E0 loopback, LAB, VIRTUALIZED, not a device).
 * Windows has no other way to raise trust (the control socket refuses it), so everything the screens do is checked here against the real service.
 */
class MeshFacadeTest {
    @Test
    fun `a node that was never enabled reads as off, and the three boxes of a fresh pairing are all unchecked`() {
        val a = MeshKit.machine("alpha", MeshKit.CatalogueScripted())
        val b = MeshKit.machine("beta", null)
        a.use { b.use {
            val fa = MeshFacade(a.svc)
            val fb = MeshFacade(b.svc)
            val s0 = fa.snapshot()
            assertFalse(s0.enabled)
            assertEquals("mesh off", s0.role)
            assertNull(s0.pairing)
            assertEquals(emptyList(), s0.peers)
            assertEquals("off", s0.advisor.state)
            assertEquals("ok", fa.enable()); assertEquals("ok", fb.enable())
            val net = fa.snapshot().networks.single()
            assertEquals("NONE", net.confirmation)
            assertEquals("ok", fa.confirmNetwork(net.id)); assertEquals("ok", fb.confirmNetwork(fb.snapshot().networks.single().id))
            assertEquals("MATCH", fa.snapshot().networks.single().confirmation)

            val shown = fa.pairShow()
            assertTrue(shown.link.startsWith("asom-pair:"))
            assertTrue(shown.modules.size > 20 && shown.modules.all { it.size == shown.modules.size }, "a square module matrix for the QR")
            assertTrue(shown.modules.any { row -> row.any { it } })
            assertEquals("ok", fb.pairJoin(shown.link))
            MeshKit.await(20_000, "B shows the code") { fb.snapshot().pairing?.state == "SHOW_SAS" }
            val sas = fb.snapshot().pairing!!.sas!!
            assertTrue(sas.isNotEmpty())
            MeshKit.await(10_000, "A asks for the typed code") { fa.snapshot().pairing?.state == "AWAIT_TYPED_CODE" }
            // a wrong code is refused and pairs nothing
            assertEquals("ok", fa.typeCode("000000"))
            Thread.sleep(300)
            assertEquals(emptyList(), fa.snapshot().peers.filter { it.status == "PAIRED" }, "a wrong code does not pair")
            if (fa.snapshot().pairing?.state == "AWAIT_TYPED_CODE") fa.typeCode(sas)
            assertEquals("ok", fb.approveJoin(true))
            MeshKit.await(20_000, "both sides paired") { fa.snapshot().peers.any { it.status == "PAIRED" } && fb.snapshot().peers.any { it.status == "PAIRED" } }
            val peer = fa.snapshot().peers.single()
            assertEquals(false, peer.borrow, "T5: routing to the peer is off")
            assertEquals(emptyList(), peer.inbound.filter { it == "infer" || it == "state" }, "T5: infer and state are not granted")
            assertEquals("beta", peer.alias)
            // the three boxes
            assertEquals("ok", fa.setPeerBoxes(peer.tag, borrow = true, lend = true, showState = true))
            val after = fa.snapshot().peers.single()
            assertTrue(after.borrow)
            assertTrue("infer" in after.inbound && "state" in after.inbound)
            assertEquals("ok", fa.setPeerBoxes(peer.tag, borrow = false, lend = false, showState = false))
            assertEquals(emptyList(), fa.snapshot().peers.single().inbound.filter { it == "infer" || it == "state" })
            // suspend, restore, revoke, forget
            assertEquals("ok", fa.suspendPeer(peer.tag)); assertEquals("SUSPENDED", fa.snapshot().peers.single().status)
            assertEquals("ok", fa.restorePeer(peer.tag)); assertEquals("PAIRED", fa.snapshot().peers.single().status)
            assertEquals("ok", fa.revokePeer(peer.tag)); assertEquals("REVOKED", fa.snapshot().peers.single().status)
            assertEquals("ok", fa.forgetPeer(peer.tag)); assertEquals(emptyList(), fa.snapshot().peers)
            Report.line("MeshFacadeTest: pair (wrong code first), three boxes, suspend, restore, revoke, forget through the in-process port")
        } }
    }

    @Test
    fun `endpoints, the manifest, the advisor and the decision list`() {
        val a = MeshKit.machine("alpha", MeshKit.CatalogueScripted())
        val b = MeshKit.machine("beta", null)
        a.use { b.use {
            val fa = MeshFacade(a.svc); val fb = MeshFacade(b.svc)
            fa.enable(); fb.enable()
            fa.confirmNetwork(fa.snapshot().networks.single().id); fb.confirmNetwork(fb.snapshot().networks.single().id)
            val shown = fa.pairShow()
            fb.pairJoin(shown.link)
            MeshKit.await(20_000, "B shows the code") { fb.snapshot().pairing?.state == "SHOW_SAS" }
            MeshKit.await(10_000, "A asks") { fa.snapshot().pairing?.state == "AWAIT_TYPED_CODE" }
            fa.typeCode(fb.snapshot().pairing!!.sas!!); fb.approveJoin(true)
            MeshKit.await(20_000, "paired") { fa.snapshot().peers.any { it.status == "PAIRED" } }
            val tag = fa.snapshot().peers.single().tag
            assertEquals("ok", fa.addEndpoint(tag, "192.168.77.5", 11436))
            assertTrue(fa.snapshot().peers.single().endpoints.any { it.address == "192.168.77.5" && it.source == "user" })
            assertNotEquals("ok", fa.addEndpoint(tag, "8.8.8.8", 11436), "a public address is never an endpoint")
            assertNotEquals("ok", fa.addEndpoint(tag, "not an address", 11436))
            val m = fa.manifestView()
            assertFalse(m.available, "no verified benchmark here: nothing is claimed")
            assertTrue(m.note.contains("no manifest"))
            assertEquals("unavailable", fa.advisor("stories15m").state, "no second engine in this node: the advisor says so and shares nothing")
            assertEquals("off", fa.advisor(null).state)
            assertEquals(emptyList(), fa.snapshot().decisions)
        } }
    }

    @Test
    fun `the keys of a passphrase vault stay in the vault, and the arrays handed in are wiped`() {
        val a = MeshKit.machine("alpha", null)
        a.use {
            val f = MeshFacade(a.svc)
            val v0 = f.keys()
            assertFalse(v0.exists); assertTrue(v0.needsPassphrase)
            val key = "sk-secret-0001".toCharArray()
            assertEquals("PASSPHRASE_REQUIRED", f.addKey("openai", key, null))
            assertTrue(key.all { it == '\u0000' }, "the key is wiped even when refused")
            val k2 = "sk-secret-0001".toCharArray(); val p2 = "correct horse".toCharArray()
            assertEquals("ok", f.addKey("openai", k2, p2))
            assertTrue(k2.all { it == '\u0000' } && p2.all { it == '\u0000' })
            val v1 = f.keys()
            assertEquals(listOf("openai"), v1.names)
            assertFalse(v1.locked)
            assertEquals("BAD_REQUEST", f.addKey("bad name!", "x".toCharArray(), null))
            assertEquals("ok", f.removeKey("openai")); assertEquals("NO_SUCH_KEY", f.removeKey("openai"))
            // the snapshot and the keys view carry no key bytes
            assertFalse(f.snapshot().toString().contains("sk-secret-0001"))
            assertFalse(f.keys().toString().contains("sk-secret-0001"))
        }
    }

    @Test
    fun `the host's gate keeps the listener closed with its code and detail, and lending alone does not open it`() {
        val a = MeshKit.machine("alpha", MeshKit.CatalogueScripted())
        a.use {
            val f = MeshFacade(a.svc)
            a.platform.meshGate = MeshListenerCheck.Closed("RULE_MISSING", "no rule with the printed scopes")
            f.enable(); f.confirmNetwork(f.snapshot().networks.single().id)
            f.setLending(true)
            MeshKit.await(15_000, "A is SERVING") { a.rt.fsm.state == LenderState.SERVING }
            Thread.sleep(2_300) // the gate answer is cached for two seconds
            assertNull(a.svc.listenerReason(), "serving, confirmed, but the host gate is closed: no listener")
            assertFalse(a.svc.node!!.enabled)
            val s = f.snapshot()
            assertEquals("RULE_MISSING", s.gate)
            assertEquals("no rule with the printed scopes", s.gateDetail)
            assertFalse(s.listenerOpen)
            // the gate opens (the owner applied the printed rule): the listener opens for the lending reason
            a.platform.meshGate = MeshListenerCheck.Open
            MeshKit.await(10_000, "listener opens once the gate is open") { a.svc.listenerReason() == "lending" && a.svc.node!!.enabled }
            assertEquals("open", f.snapshot().gate)
            // and closes again when the network is no longer Private
            a.platform.meshGate = MeshListenerCheck.Closed("NETWORK_NOT_PRIVATE", "public")
            MeshKit.await(10_000, "listener closes when the gate closes") { a.svc.listenerReason() == null && !a.svc.node!!.enabled }
        }
    }

    @Test
    fun `a closed host gate refuses pairing with its code and binds nothing`() {
        val a = MeshKit.machine("alpha", MeshKit.CatalogueScripted())
        a.use {
            val f = MeshFacade(a.svc)
            a.platform.meshGate = MeshListenerCheck.Closed("RULE_MISSING", "no rule with the printed scopes")
            f.enable(); f.confirmNetwork(f.snapshot().networks.single().id)
            Thread.sleep(2_300) // the gate answer is cached for two seconds
            val e = kotlin.runCatching { f.pairShow() }.exceptionOrNull()
            assertTrue(e is MeshRefused, "pairShow must be refused, got $e")
            assertEquals("RULE_MISSING", (e as MeshRefused).code)
            assertFalse(a.svc.node!!.enabled, "the listener must stay unbound")
            val j = kotlin.runCatching { a.svc.joinPairing("asom-pair://x") }.exceptionOrNull()
            assertTrue(j is MeshRefused && j.code == "RULE_MISSING", "join must be refused, got $j")
            assertFalse(a.svc.node!!.enabled)
        }
    }
}
