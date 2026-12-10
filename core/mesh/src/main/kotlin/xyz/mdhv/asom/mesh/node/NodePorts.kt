package xyz.mdhv.asom.mesh.node

import java.nio.channels.SocketChannel
import xyz.mdhv.asom.manifest.BenchSource
import xyz.mdhv.asom.manifest.Device
import xyz.mdhv.asom.manifest.Producer
import xyz.mdhv.asom.manifest.SeqStore
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.LenderPolicyPort
import xyz.mdhv.asom.mesh.tls.MeshIdentity
import xyz.mdhv.asom.mesh.tls.MeshTls
import xyz.mdhv.asom.mesh.tls.MeshTlsEnv
import xyz.mdhv.asom.mesh.tls.TlsMeshConnection
import xyz.mdhv.asom.mesh.transport.DEFAULT_MESH_PORT
import xyz.mdhv.asom.mesh.trust.ChainMode
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform

/** The wall clock as a port, so that a test moves time without sleeping. */
fun interface Clock {
    fun nowMs(): Long

    companion object {
        val SYSTEM = Clock { System.currentTimeMillis() }
    }
}

/** The lender's own situation (power, thermal, queue, presence, loaded models), sampled by the platform. The node banded-publishes it (`asom.state/1`) and reads decisions from it. */
fun interface SituationProbe {
    fun view(): LenderLocalView
}

/** The lender's engine port. v1 has [xyz.mdhv.asom.mesh.session.NoopEngine] only. */
typealias LenderEngine = EnginePort

/** The lender's policy port: serving conditions, presence and the estimated start. */
typealias LenderPolicy = LenderPolicyPort

/**
 * Builds the TLS 1.3 mutual-auth connections of the T2 profile. The default is [MeshTls] (a fresh `SSLContext` per connection). A platform with its own
 * TLS stack, or a test that taps the decrypted frames, supplies another; every implementation must keep the T2 profile.
 */
interface TlsContextFactory {
    fun dial(channel: SocketChannel, identity: MeshIdentity, expect: ChainMode, env: MeshTlsEnv): TlsMeshConnection

    fun accept(channel: SocketChannel, identity: MeshIdentity, env: MeshTlsEnv): TlsMeshConnection

    companion object {
        val JSSE: TlsContextFactory = object : TlsContextFactory {
            override fun dial(channel: SocketChannel, identity: MeshIdentity, expect: ChainMode, env: MeshTlsEnv) = MeshTls.dial(channel, identity, expect, env)

            override fun accept(channel: SocketChannel, identity: MeshIdentity, env: MeshTlsEnv) = MeshTls.accept(channel, identity, env)
        }
    }
}

/** What the node needs to compose the own-audience manifest: the claims of this device, the bench source (S3: the S2 verify run) and the sequence store. */
class ManifestClaim(
    val producer: Producer,
    val device: Device,
    val source: BenchSource,
    val seqStore: SeqStore,
    val knownBadConf: Set<String> = emptySet(),
)

/** Supplies the claims at serve time; null means "nothing to claim", and the node answers `MANIFEST_UNAVAILABLE`. */
fun interface ClaimInputs {
    fun inputs(): ManifestClaim?
}

/**
 * Node configuration. Every default marked PROVISIONAL is a starting value, not a measurement.
 *
 * - [port]: the peer listener port, default 11436 (design 4.3), separate from the app API on 127.0.0.1:11435.
 * - [advertise]: `host:port` endpoints to publish in the QR and in HELLO instead of the bind addresses (for example 10.0.2.2 for an Android emulator).
 * - [pairingGrants]: the scopes a peer gets from this node when pairing completes (PROVISIONAL, T5).
 * - [tickMs]: the housekeeping period. The housekeeping writes local rows and expires local timers only; it never dials and never sends (design 8.6).
 */
class MeshConfig(
    val name: String,
    val platform: Platform,
    val keyTier: KeyTier,
    val sw: String,
    val port: Int = DEFAULT_MESH_PORT,
    val productionKeys: Boolean = true,
    val advertise: List<String> = emptyList(),
    val pairingGrants: Set<Scope> = setOf(Scope.STATE),
    val manifestConfFloor: String = "0.2.0",
    val tickMs: Long = 1_000,
    val handshakeLimits: Boolean = true,
)
