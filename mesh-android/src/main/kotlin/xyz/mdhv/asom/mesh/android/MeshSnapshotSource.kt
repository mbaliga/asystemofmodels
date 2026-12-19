package xyz.mdhv.asom.mesh.android

import java.util.concurrent.ConcurrentHashMap
import xyz.mdhv.asom.mesh.ledger.PeerPath
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.mesh.policy.StateDoc
import xyz.mdhv.asom.mesh.session.ManifestResult
import xyz.mdhv.asom.mesh.session.StateResult
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.meshrouter.BreakerView
import xyz.mdhv.asom.meshrouter.ClaimKey
import xyz.mdhv.asom.meshrouter.DeviceClass
import xyz.mdhv.asom.meshrouter.FileKey
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.meshrouter.LinkStats
import xyz.mdhv.asom.meshrouter.MeshConfig
import xyz.mdhv.asom.meshrouter.MeshSnapshot
import xyz.mdhv.asom.meshrouter.NodeView
import xyz.mdhv.asom.meshrouter.PeerLimits
import xyz.mdhv.asom.meshrouter.PeerRowView
import xyz.mdhv.asom.meshrouter.PerfPrior
import xyz.mdhv.asom.meshrouter.PriorSources
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.meshrouter.Tier

/**
 * Freezes this phone's view of the mesh for ONE local request (design 7.9): SELF, every routable peer, and (added by the server) the cloud tier from the
 * BYOK keys. It is called only from a local caller's request of an app whose mesh toggle is on, so the reason token of every dial it makes is
 * `LOCAL_CALLER_REQUEST`; with no request there is no snapshot and therefore no dial (a phone with the mesh on and no app using it sends nothing).
 *
 * A peer enters the plan only with what the phone VERIFIED about it: its banded state (a `STATE_REQ`, at most one per [stateMaxAgeMs]) and, when the peer
 * approved it for us, its signed manifest (files and priors, at most one per [manifestMaxAgeMs]). A peer without a verified manifest offers no files, so the
 * router has nothing to place on it; that is the honest S3 position until the S4 benchmark fills manifests (docs/s3/ANDROID.md, limits).
 */
class MeshSnapshotSource(
    private val node: MeshNode,
    private val selfFiles: () -> List<FileKey>,
    private val selfPriors: () -> Map<ClaimKey, PerfPrior>,
    private val selfSituation: () -> SelfSituation,
    private val platformOf: (Pin) -> String?,
    private val monoMs: () -> Long,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val config: MeshConfig = MeshConfig(),
    private val stateMaxAgeMs: Long = 15_000,
    private val manifestMaxAgeMs: Long = 600_000,
) {
    private class Known(
        var state: StateDoc? = null, var stateAt: Long = 0, var stateTriedAt: Long = -1_000_000,
        var files: List<FileKey> = emptyList(), var priors: Map<ClaimKey, PerfPrior> = emptyMap(), var manifestTriedAt: Long = -1_000_000_000,
    )

    private val known = ConcurrentHashMap<String, Known>()

    fun snapshot(cloud: FrozenCloudView, hasEngine: Boolean): MeshSnapshot {
        val now = monoMs()
        val peers = node.peers().filter { it.status == PeerStatus.PAIRED && it.outboundAllowed }.map { peerView(it.pin, it.granted, now) }
        val self = NodeView(
            nodeId = node.pin.nodeId, nodeTag = node.pin.nodeTag, tier = Tier.SELF, deviceClass = DeviceClass.PHONE, peer = null,
            files = if (hasEngine) selfFiles() else emptyList(), priors = if (hasEngine) selfPriors() else emptyMap(), self = selfSituation().copy(hasEngine = hasEngine),
            state = null, stateRxMonoMs = null, sessionOpen = false, goawaySeen = false, link = null, breaker = BreakerView(null, null),
            lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
        )
        return MeshSnapshot(now, wallMs(), true, self, peers, cloud, emptyMap(), emptyMap(), emptyMap(), config)
    }

    private fun peerView(pin: Pin, granted: List<Scope>, now: Long): NodeView {
        val k = known.getOrPut(pin.nodeId) { Known() }
        val reason = ReasonToken.LOCAL_CALLER_REQUEST
        if (Scope.STATE in granted && now - k.stateTriedAt > stateMaxAgeMs) {
            k.stateTriedAt = now
            (node.requestState(pin, reason) as? StateResult.Ok)?.let { k.state = it.doc; k.stateAt = monoMs() }
        }
        if (k.state != null && now - k.manifestTriedAt > manifestMaxAgeMs) {
            k.manifestTriedAt = now
            (node.requestManifest(pin, reason) as? ManifestResult.Accepted)?.let { m ->
                val entries = PriorSources.fromVerified(m.verified)
                k.files = PriorSources.filesOf(entries)
                k.priors = PriorSources.priorsOf(entries)
            }
        }
        return NodeView(
            nodeId = pin.nodeId, nodeTag = pin.nodeTag, tier = Tier.PEER, deviceClass = classOf(platformOf(pin)),
            peer = PeerRowView(true, true, true, false, PeerLimits(1, 8_388_608, 4096, 30, 300_000)),
            files = k.files, priors = k.priors, self = null, state = k.state, stateRxMonoMs = k.state?.let { k.stateAt },
            sessionOpen = node.liveSession(pin) != null, goawaySeen = false,
            link = LinkStats(rttMs = 20, kbps = 100_000, path = PeerPath.LAN, metered = false, sessionWarm = node.liveSession(pin) != null, samples = 0),
            breaker = BreakerView(null, null), lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
        )
    }

    /** Model ids offered by the peers whose manifest this phone verified (A4: `/v1/models` entries with `owned_by: asom-peer`). Empty until a manifest is verified. */
    fun offeredModels(): List<String> = known.values.flatMap { k -> k.files.map { it.modelId } }.distinct().sorted()

    /** Forgets what was learned about [pin] (revoke, forget, suspend). */
    fun forget(pin: Pin) { known.remove(pin.nodeId) }

    companion object {
        fun classOf(platform: String?): DeviceClass = when (platform) {
            "android", "ios", "ubuntu-touch" -> DeviceClass.PHONE
            "ipados" -> DeviceClass.TABLET
            "macos", "windows" -> DeviceClass.LAPTOP
            "linux" -> DeviceClass.DESKTOP
            else -> DeviceClass.DESKTOP
        }
    }
}
