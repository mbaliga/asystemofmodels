package xyz.mdhv.asom.desktop.linux.control

import com.sun.jna.Memory
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import xyz.mdhv.asom.desktop.control.TtyCheck
import xyz.mdhv.asom.desktop.control.VerifiedTty

/** What the daemon concluded about the preamble a connection opened with. [tty] is non-null only when every check passed; [reason] says why not (never a secret). */
class HandoffResult(val tty: VerifiedTty?, val reason: String?)

/**
 * The daemon's side of the tty handoff (S3_PLAN 4.7, Linux). The CLI opens a connection with ONE preamble byte: `T` carrying its controlling terminal as an
 * SCM_RIGHTS descriptor, or `N` carrying none. The daemon (1) reads that byte with `recvmsg`, so the descriptor is not discarded, (2) takes the caller's pid from
 * SO_PEERCRED, (3) checks that the descriptor is a character device whose `st_rdev` equals the `tty_nr` of `/proc/<pid>/stat` ([TtyCheck]), and only then (4) builds a
 * [FdTty] that prompts on that descriptor and reads the answer from it with echo off. No descriptor, no `/proc` entry or a mismatch is a refusal; the trust gate then
 * answers FORBIDDEN. The daemon never opens a path the caller names.
 *
 * Limit T17(g): a same-uid process can allocate its own pty, become its controlling terminal and pass it; a verified tty proves "an interactive terminal of the
 * calling process", not "a human". It stops every non-interactive caller.
 */
class TtyHandoffReceiver(private val procRoot: Path = Path.of("/proc"), private val timeoutMs: Long = 120_000) {
    fun isSupported(): Boolean = Libc.available

    fun receive(channel: SocketChannel): HandoffResult {
        if (!Libc.available) return HandoffResult(null, "the tty handoff is not available on this runtime (libc binding)")
        val sock = Libc.fdOf(channel) ?: return HandoffResult(null, "the tty handoff is not available on this runtime (JDK internals closed: --add-opens java.base/sun.nio.ch=ALL-UNNAMED)")
        // A frame starts with a 4-byte big-endian length below 2^24, so its first byte is 0x00; the preamble byte is 'T' or 'N'. Anything else is left in the stream.
        val first = Libc.peekByte(sock) ?: return HandoffResult(null, "no preamble")
        if (first != 'T'.code.toByte() && first != 'N'.code.toByte()) return HandoffResult(null, "the client sent no tty preamble")
        val got = Libc.recvByteWithFd(sock) ?: return HandoffResult(null, "no preamble")
        if (got.truncated || got.fds.size > 1) {
            got.fds.forEach { Libc.close(it) }
            return HandoffResult(null, "more descriptors than one were passed")
        }
        val fd = got.fds.singleOrNull()
        if (got.byte != 'T'.code.toByte() || fd == null) {
            got.fds.forEach { Libc.close(it) }
            return HandoffResult(null, "no terminal was handed over")
        }
        val pid = Libc.peerPid(sock)
        if (pid == null) {
            Libc.close(fd)
            return HandoffResult(null, "the caller's pid cannot be read (SO_PEERCRED)")
        }
        val facts = try {
            val attrs = Files.readAttributes(procRoot.resolve("self/fd/$fd"), "unix:mode,rdev")
            val mode = attrs["mode"] as Int
            val rdev = attrs["rdev"] as Long
            val stat = Files.readString(procRoot.resolve("$pid/stat"), Charsets.ISO_8859_1)
            TtyCheck.Facts(callerUidAllowed = true, fdIsCharDevice = (mode and 0xF000) == 0x2000, fdTtyNr = TtyCheck.rdevToTtyNr(rdev), callerTtyNr = TtyCheck.ttyNrFromProcStat(stat))
        } catch (_: Exception) {
            Libc.close(fd)
            return HandoffResult(null, "the caller's terminal cannot be inspected (/proc/$pid)")
        }
        val refusal = TtyCheck.refusal(facts)
        if (refusal != null) {
            Libc.close(fd)
            return HandoffResult(null, refusal)
        }
        return HandoffResult(FdTty(fd, timeoutMs), null)
    }
}

/**
 * A terminal the daemon owns a descriptor of. Prompts go out with `write`, answers come back with `read` under `poll` (so a caller that never answers cannot hold a
 * thread past [timeoutMs]); echo is switched off through termios for secrets and restored in `finally`. If echo cannot be switched off, a secret is NOT read.
 */
class FdTty(private val fd: Int, private val timeoutMs: Long) : VerifiedTty, AutoCloseable {
    private val api = Libc.api ?: error("libc is not bound")

    override fun write(text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        if (b.isEmpty()) return
        val m = Memory(b.size.toLong())
        m.write(0, b, 0, b.size)
        var off = 0L
        while (off < b.size) {
            val n = api.write(fd, m.share(off), b.size - off)
            if (n <= 0) return
            off += n
        }
    }

    override fun confirm(prompt: String): Boolean {
        write(prompt)
        val line = readRaw() ?: return false
        val a = line.trim().lowercase()
        return a == "y" || a == "yes"
    }

    override fun readLine(prompt: String): String? {
        write(prompt)
        return readRaw()
    }

    override fun readSecret(prompt: String): CharArray? {
        val saved = Memory(Libc.TERMIOS_SIZE.toLong())
        if (api.tcgetattr(fd, saved) != 0) return null
        val quiet = Memory(Libc.TERMIOS_SIZE.toLong())
        val raw = ByteArray(Libc.TERMIOS_SIZE).also { saved.read(0, it, 0, it.size) }
        quiet.write(0, raw, 0, raw.size)
        quiet.setInt(Libc.C_LFLAG_OFFSET.toLong(), quiet.getInt(Libc.C_LFLAG_OFFSET.toLong()) and Libc.ECHO.inv())
        if (api.tcsetattr(fd, Libc.TCSANOW, quiet) != 0) return null
        try {
            write(prompt)
            val line = readRaw()
            write("\n")
            return line?.toCharArray()
        } finally {
            api.tcsetattr(fd, Libc.TCSANOW, saved)
        }
    }

    /** One line of at most 1024 bytes, without its terminator; null on end of input, an error or the timeout. */
    private fun readRaw(): String? {
        val out = java.io.ByteArrayOutputStream()
        val one = Memory(1)
        val pfd = Memory(8)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        try {
            while (true) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return null
                pfd.clear(); pfd.setInt(0, fd); pfd.setShort(4, Libc.POLLIN.toShort())
                val r = api.poll(pfd, 1, minOf(left, 1_000L).toInt())
                if (r < 0) return null
                if (r == 0) continue
                val n = api.read(fd, one, 1)
                if (n <= 0) return null
                val c = one.getByte(0).toInt() and 0xff
                if (c == '\n'.code || c == '\r'.code) return out.toString(Charsets.UTF_8)
                if (out.size() >= 1024) return null
                out.write(c)
            }
        } finally {
            val bytes = out.toByteArray()
            bytes.fill(0)
        }
    }

    override fun close() {
        api.close(fd)
    }
}

/**
 * The CLI's side: the real device of this process's controlling terminal, opened read-write, to hand to the daemon. Found by matching `st_rdev` of stdin, stdout and
 * stderr with the `tty_nr` of `/proc/self/stat`, then re-opening the path they link to (`/dev/pts/N`), so the descriptor is read-write whatever the shell gave us.
 */
object ControllingTerminal {
    fun open(procRoot: Path = Path.of("/proc")): Int? {
        if (!Libc.available) return null
        val ttyNr = try {
            TtyCheck.ttyNrFromProcStat(Files.readString(procRoot.resolve("self/stat"), Charsets.ISO_8859_1))
        } catch (_: Exception) {
            null
        }
        if (ttyNr == null || ttyNr == 0L) return null
        for (k in 0..2) {
            try {
                val link = procRoot.resolve("self/fd/$k")
                val attrs = Files.readAttributes(link, "unix:mode,rdev")
                if ((attrs["mode"] as Int and 0xF000) != 0x2000 || TtyCheck.rdevToTtyNr(attrs["rdev"] as Long) != ttyNr) continue
                val target = Files.readSymbolicLink(link).toString()
                if (!target.startsWith("/dev/")) continue
                val fd = Libc.openTty(target) ?: Libc.dup(k) ?: continue
                val a2 = Files.readAttributes(procRoot.resolve("self/fd/$fd"), "unix:mode,rdev")
                if ((a2["mode"] as Int and 0xF000) == 0x2000 && TtyCheck.rdevToTtyNr(a2["rdev"] as Long) == ttyNr) return fd
                Libc.close(fd)
            } catch (_: Exception) {
                continue
            }
        }
        // none of 0..2 is the terminal (redirected): a pty slave is /dev/pts/<minor> (major 136)
        val major = (ttyNr shr 8) and 0xfff
        val minor = (ttyNr and 0xff) or ((ttyNr shr 12) and 0xfff00)
        if (major in 136..143) {
            val fd = Libc.openTty("/dev/pts/$minor") ?: return null
            return fd
        }
        return null
    }
}
