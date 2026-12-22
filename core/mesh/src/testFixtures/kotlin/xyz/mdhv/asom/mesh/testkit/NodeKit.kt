package xyz.mdhv.asom.mesh.testkit

import xyz.mdhv.asom.manifest.InMemoryNikSigner
import xyz.mdhv.asom.mesh.identity.MemoryLeafStore
import xyz.mdhv.asom.mesh.identity.NikSigner
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.node.ClaimInputs
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.LenderEngine
import xyz.mdhv.asom.mesh.node.MeshConfig
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.TlsContextFactory
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.session.LenderPolicyPort
import xyz.mdhv.asom.mesh.session.ServingView
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.trust.InMemoryPeerStore
import xyz.mdhv.asom.mesh.trust.PeerStore
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform

/** One node of the test mesh and the ports it was built from. TEST-ONLY: loopback is used only under the sentinel and `-Dasom.mesh.testLoopback=true`. */
class KitNode(
    val node: MeshNode,
    val nik: NikSigner,
    val ledger: MeshLedgerSink,
    val rows: ListLedgerSink?,
    val interfaces: InterfaceProvider,
    val situation: FixedSituation,
    val serving: ServingHolder,
    val registryStore: PeerStore,
)

/** The lender policy of a test node: serving, never presence-active, with an adjustable estimated start. */
class ServingHolder : LenderPolicyPort {
    @Volatile var view: ServingView = ServingView(servingConditionsOk = true, presenceActive = false)

    override fun view(): ServingView = view
}

object NodeKit {
    fun loopbackIface(): Iface = Iface("ifindex:1", "lo", IfaceKind.LOOPBACK, listOf("127.0.0.1"), Fingerprint.noGateway(IfaceKind.LOOPBACK, "127.0.0.0/8"))

    fun build(
        name: String,
        port: Int = 0,
        engine: LenderEngine = xyz.mdhv.asom.mesh.session.NoopEngine,
        models: List<String> = emptyList(),
        clock: Clock = Clock.SYSTEM,
        interfaces: InterfaceProvider = StaticInterfaces(listOf(loopbackIface())),
        ledger: MeshLedgerSink? = null,
        grants: Set<Scope> = setOf(Scope.INFER, Scope.STATE, Scope.MANIFEST),
        tickMs: Long = 50,
        advertise: List<String> = emptyList(),
        nik: NikSigner = InMemoryNikSigner(),
        registryStore: PeerStore = InMemoryPeerStore(),
        tls: TlsContextFactory = TlsContextFactory.JSSE,
        claim: ClaimInputs = ClaimInputs { null },
        decorate: (MeshConnection, String) -> MeshConnection = { c, _ -> c },
        confirmLoopback: Boolean = true,
        handshakeLimits: Boolean = true,
    ): KitNode {
        val rows = if (ledger == null) ListLedgerSink() else null
        val sink = ledger ?: rows!!
        val situation = FixedSituation(FixedSituation.serving(models))
        val serving = ServingHolder()
        val node = MeshNode(
            MeshConfig(name, Platform.LINUX, KeyTier.FILE, "asom-test/0.0.1", port = port, productionKeys = true, advertise = advertise, pairingGrants = grants, tickMs = tickMs, handshakeLimits = handshakeLimits),
            nik, MemoryLeafStore(), registryStore, sink, interfaces, situation, engine, serving, tls, clock, xyz.mdhv.asom.mesh.session.SecureIds(),
            claimInputs = claim, decorate = decorate,
        )
        if (confirmLoopback) node.enable().also { node.confirmNetwork(interfaces.list().first().id) }
        return KitNode(node, nik, sink, rows, interfaces, situation, serving, registryStore)
    }
}
