package xyz.mdhv.asom.desktop.linux.control

import java.io.IOException
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlFrames
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport
import xyz.mdhv.asom.desktop.control.NodeNotRunningException

/**
 * The owner CLI's Linux transport: connect, check who serves the socket (both directions, T17(d)), open the connection with the tty preamble, send one request and
 * read frames until the last. A trust-raising request hands over this process's controlling terminal ([ControllingTerminal]); with none (a script, `setsid`, a
 * redirected session) the preamble says so and the daemon answers FORBIDDEN. Nothing secret is ever sent as a frame: the daemon asks on the terminal itself.
 * Inactivity timeout: [shortMs] for a plain verb, [longMs] while a human may be typing or a model may be generating.
 */
class LinuxControlTransport(
    private val path: Path,
    private val expectedServerUser: String,
    private val peerCreds: PeerCredentialReader = SoPeerCred,
    private val shortMs: Long = 10_000,
    private val longMs: Long = 300_000,
) : ControlTransport {

    override fun call(request: ControlRequest, onFrame: (ControlResponse) -> Unit): ControlResponse {
        if (!peerCreds.isSupported()) throw ServerIdentityException("SO_PEERCRED is not available on this runtime")
        val ch = try {
            SocketChannel.open(UnixDomainSocketAddress.of(path))
        } catch (e: NoSuchFileException) {
            throw NodeNotRunningException("no control socket at $path")
        } catch (e: java.net.ConnectException) {
            throw NodeNotRunningException("nothing is listening at $path")
        } catch (e: java.net.SocketException) {
            throw NodeNotRunningException("nothing is listening at $path (${e.message})")
        }
        val long = request.command.raisesTrust(request.args) || request.command == ControlCommand.CHAT || request.command == ControlCommand.INFER
        val limit = if (long) longMs else shortMs
        val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "asom-ctl-transport-watchdog").apply { isDaemon = true } }
        var timer: ScheduledFuture<*>? = null
        fun rearm() {
            timer?.cancel(false)
            timer = watchdog.schedule({ runCatching { ch.close() } }, limit, TimeUnit.MILLISECONDS)
        }
        try {
            rearm()
            val server = peerCreds.read(ch) ?: throw ServerIdentityException("the server's credentials cannot be read")
            if (server.user != expectedServerUser) {
                throw ServerIdentityException("the socket at $path is served by \"${server.user}\", expected \"$expectedServerUser\"; nothing was sent")
            }
            sendPreamble(ch, request)
            val out = Channels.newOutputStream(ch)
            val input = Channels.newInputStream(ch)
            try {
                ControlFrames.write(out, ControlFrames.encodeRequest(request))
            } catch (e: IOException) {
                // a server that refuses us sends one frame and closes, so our write can fail after its answer was sent
                val answer = runCatching { ControlFrames.read(input) }.getOrNull() ?: throw e
                return ControlClient.decodeResponse(answer)
            }
            while (true) {
                val r = ControlClient.decodeResponse(ControlFrames.read(input))
                rearm()
                if (ControlStream.isFinal(r)) return r
                onFrame(r)
            }
        } finally {
            timer?.cancel(false)
            watchdog.shutdownNow()
            runCatching { ch.close() }
        }
    }

    private fun sendPreamble(ch: SocketChannel, request: ControlRequest) {
        val sock = Libc.fdOf(ch) ?: return // no JDK internals: no preamble; a server that wants one then sees a frame byte and answers FORBIDDEN to a trust verb
        if (request.command.raisesTrust(request.args)) {
            val tty = ControllingTerminal.open()
            try {
                if (tty != null) Libc.sendByteWithFd(sock, 'T'.code.toByte(), tty) else Libc.sendByteWithFd(sock, 'N'.code.toByte(), null)
            } finally {
                if (tty != null) Libc.close(tty)
            }
        } else {
            Libc.sendByteWithFd(sock, 'N'.code.toByte(), null)
        }
    }
}
