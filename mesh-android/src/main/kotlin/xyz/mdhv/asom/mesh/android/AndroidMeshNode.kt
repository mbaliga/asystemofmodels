package xyz.mdhv.asom.mesh.android

import android.content.Context
import xyz.mdhv.asom.ledger.LedgerDao
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.node.ClaimInputs
import xyz.mdhv.asom.mesh.node.LenderEngine
import xyz.mdhv.asom.mesh.node.LenderPolicy
import xyz.mdhv.asom.mesh.node.MeshConfig
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.transport.DEFAULT_MESH_PORT
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform

/** Everything the phone supplies to build its node. */
class AndroidMeshInputs(
    val context: Context,
    val deviceName: String,
    val nik: NikSigner,
    val ledgerDao: LedgerDao,
    val engine: LenderEngine,
    val lenderPolicy: LenderPolicy,
    val situation: AndroidSituationProbe,
    val serveWhileLocked: () -> Boolean,
    val overlaySelected: () -> Boolean = { false },
    val claims: ClaimInputs = ClaimInputs { null },
    val onLedgerDegraded: () -> Unit = {},
    val sw: String = "asom-android",
    val port: Int = DEFAULT_MESH_PORT,
    /** `host:port` strings to publish instead of the bind addresses. Empty for a delivered build (it advertises the confirmed interface address); an emulator run publishes nothing special either. */
    val advertise: List<String> = emptyList(),
)

/** The node and the Android parts around it that the UI needs to reach. */
class AndroidMeshNode(
    val node: MeshNode,
    val registry: RoomRegistryStore,
    val interfaces: AndroidInterfaceProvider,
    val watch: NetworkChangeWatch,
    val confirmations: NetworkConfirmations,
)

/**
 * Assembles the phone's [MeshNode] from the Android ports (S3 brief C): the Keystore NIK, the Keystore leaf (T9), the platform TLS stack, the Room registry, the
 * Room ledger sink (fail-closed), the ConnectivityManager interface provider and the OS situation probe. The node is built DISABLED and quiescent: it binds
 * nothing and dials nothing until the owner enables the mesh, confirms a network and opens a pairing window or starts lending.
 */
object AndroidMeshNodeFactory {
    fun build(i: AndroidMeshInputs): AndroidMeshNode {
        val interfaces = AndroidInterfaceProvider(i.context, i.overlaySelected)
        val registry = RoomRegistryStore(MeshRegistryDb.open(i.context))
        val confirmations = NetworkConfirmations()
        val tier = when (i.nik.keyStorage) {
            "strongbox" -> KeyTier.STRONGBOX
            "tee" -> KeyTier.TEE
            else -> KeyTier.OS_KEYSTORE
        }
        val node = MeshNode(
            // T5: a freshly paired row has NO inbound scope and routeEnabled false until the owner ticks the separate boxes after PAIR_COMMIT.
            config = MeshConfig(name = i.deviceName, platform = Platform.ANDROID, keyTier = tier, sw = i.sw, port = i.port, advertise = i.advertise, pairingGrants = emptySet()),
            nik = i.nik,
            leafStore = AndroidLeafStore(i.context, i.nik, i.serveWhileLocked),
            registryStore = registry,
            ledgerSink = RoomMeshLedgerSink(i.ledgerDao, i.onLedgerDegraded),
            interfaces = interfaces,
            situation = i.situation,
            engine = i.engine,
            lenderPolicy = i.lenderPolicy,
            tls = AndroidTlsContextFactory(),
            confirmations = confirmations,
            endpointStore = registry,
            claimInputs = i.claims,
        )
        return AndroidMeshNode(node, registry, interfaces, NetworkChangeWatch(interfaces, confirmations), confirmations)
    }
}
