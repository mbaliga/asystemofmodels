package xyz.mdhv.asom.desktop.control

import java.io.IOException

/**
 * How the owner CLI reaches a running node. A Unix host sends the request over the control socket together with the caller's controlling terminal
 * (the tty handoff, linux.md 7.3); a host without a transport (Windows: the trust verbs live in the desktop app) returns null from
 * [xyz.mdhv.asom.desktop.DesktopPlatform.controlTransport].
 */
fun interface ControlTransport {
    /** Sends [request] and calls [onFrame] for every chunk frame; returns the last frame. Throws [IOException] if no node answers. */
    @Throws(IOException::class)
    fun call(request: ControlRequest, onFrame: (ControlResponse) -> Unit): ControlResponse
}

/** No node is serving the control socket (no socket, or nothing accepted). Not an error of the request: the CLI says "no running node". */
class NodeNotRunningException(message: String) : IOException(message)
