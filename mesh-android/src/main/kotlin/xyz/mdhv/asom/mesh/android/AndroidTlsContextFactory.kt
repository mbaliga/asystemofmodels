package xyz.mdhv.asom.mesh.android

import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext
import xyz.mdhv.asom.mesh.node.TlsContextFactory
import xyz.mdhv.asom.mesh.tls.MeshIdentity
import xyz.mdhv.asom.mesh.tls.MeshTls
import xyz.mdhv.asom.mesh.tls.MeshTlsEnv
import xyz.mdhv.asom.mesh.tls.TlsMeshConnection
import xyz.mdhv.asom.mesh.trust.ChainMode

/**
 * The T2 profile on the Android platform TLS stack (D-S3-4). There is NO bundled TLS provider and NO Conscrypt artifact in the APK: `SSLContext.getInstance`
 * resolves to the platform's Conscrypt, which speaks TLS 1.3 from API 29 (our minSdk). Every connection goes through the core [MeshTls], which builds a FRESH
 * `SSLContext` per connection with the core trust manager (`verifyPeerChain` is the only trust path), TLS 1.3 only, ALPN `asom-mesh/1`, no SNI, no resumption.
 * The private key is the Keystore-held leaf; Conscrypt signs through the Keystore handle.
 *
 * [selfCheck] reports what the platform resolved, so a device that lacks TLS 1.3 is a typed refusal at enable time, not a handshake failure later.
 */
class AndroidTlsContextFactory : TlsContextFactory {
    override fun dial(channel: SocketChannel, identity: MeshIdentity, expect: ChainMode, env: MeshTlsEnv): TlsMeshConnection = MeshTls.dial(channel, identity, expect, env)

    override fun accept(channel: SocketChannel, identity: MeshIdentity, env: MeshTlsEnv): TlsMeshConnection = MeshTls.accept(channel, identity, env)

    /** What `SSLContext("TLSv1.3")` resolved to and whether the TLS 1.3 suites are enabled. */
    class Report(val provider: String, val protocol: String, val tls13Supported: Boolean)

    companion object {
        fun selfCheck(): Report {
            val ctx = SSLContext.getInstance("TLSv1.3")
            ctx.init(null, null, null)
            val supported = ctx.supportedSSLParameters.protocols.contains("TLSv1.3")
            return Report(ctx.provider.name, ctx.protocol, supported)
        }
    }
}
