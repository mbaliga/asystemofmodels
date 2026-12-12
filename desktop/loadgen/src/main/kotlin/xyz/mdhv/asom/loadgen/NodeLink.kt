package xyz.mdhv.asom.loadgen

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonObject
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport

/**
 * The generator's only way to a node: one request, many frames, over :node-core's [ControlTransport] to the LOCAL node. It never reads another node's ledger and never
 * dials anything: what it knows about the rest of the fleet is what its own node says. Only the verbs `infer`, `route-log`, `ledger-export`, `trace-export` and
 * `mesh-status` are ever sent by this program (the closed list [ALLOWED]); none of them raises trust, so no terminal is involved.
 */
interface NodeLink {
    @Throws(IOException::class)
    fun call(cmd: ControlCommand, args: JsonObject = JsonObject(emptyMap()), onChunk: (String) -> Unit = {}): ControlResponse

    companion object {
        val ALLOWED = setOf(ControlCommand.INFER, ControlCommand.ROUTE_LOG, ControlCommand.LEDGER_EXPORT, ControlCommand.TRACE_EXPORT, ControlCommand.MESH_STATUS)
    }
}

class TransportLink(private val t: ControlTransport) : NodeLink {
    private val ids = AtomicLong(1)

    override fun call(cmd: ControlCommand, args: JsonObject, onChunk: (String) -> Unit): ControlResponse {
        require(cmd in NodeLink.ALLOWED) { "asom-loadgen never sends ${cmd.wire}" }
        return t.call(ControlRequest(ids.getAndIncrement(), cmd, args)) { f -> ControlStream.chunkText(f)?.let(onChunk) }
    }
}

object HostLink {
    class Opened(val link: NodeLink?, val exit: Int, val why: String?)

    /** The link to the node this process shares a host with: the host module on the class path, its paths for [mode], its control transport. */
    fun open(mode: HostMode, lookup: HostLookup = HostFinder.find()): Opened {
        val platform: DesktopPlatform = when (lookup) {
            is HostLookup.Found -> lookup.platform
            HostLookup.None -> return Opened(null, ExitCodes.NO_HOST, "no host module on the class path (expected one DesktopPlatform service; tools/mesh/package_loadgen.sh adds it)")
            is HostLookup.Ambiguous -> return Opened(null, ExitCodes.REFUSED, "more than one host module on the class path (${lookup.ids.joinToString()}); refusing to guess")
        }
        val transport = try {
            platform.controlTransport(platform.paths(mode))
        } catch (e: Exception) {
            return Opened(null, ExitCodes.ERROR, "the host cannot say where its node is: ${e.message}")
        } ?: return Opened(null, ExitCodes.NO_HOST, "the ${platform.id} host has no control transport (Windows and macOS nodes serve no control socket in S3; BLOCKED(node-defect), see docs/s3/FLEET.md)")
        return Opened(TransportLink(transport), ExitCodes.OK, null)
    }
}
