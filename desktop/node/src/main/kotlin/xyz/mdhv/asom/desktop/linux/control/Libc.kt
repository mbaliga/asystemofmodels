package xyz.mdhv.asom.desktop.linux.control

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.nio.channels.SocketChannel

/**
 * The few libc calls the tty handoff needs, bound with JNA (glibc, Linux x86_64 and aarch64: the struct layouts below are the LP64 ones, and `msghdr`, `iovec`,
 * `cmsghdr`, `pollfd` and `termios` are laid out by hand in native memory so that no JNA struct padding decides ABI). Binding fails closed: when the library or
 * the JDK internals are not available, [available] is false and every trust-raising verb stays FORBIDDEN.
 */
internal interface LibcApi : Library {
    fun sendmsg(fd: Int, msg: Pointer, flags: Int): Long
    fun recvmsg(fd: Int, msg: Pointer, flags: Int): Long
    fun getsockopt(fd: Int, level: Int, optname: Int, optval: Pointer, optlen: Pointer): Int
    fun read(fd: Int, buf: Pointer, n: Long): Long
    fun write(fd: Int, buf: Pointer, n: Long): Long
    fun close(fd: Int): Int
    fun open(path: String, flags: Int): Int
    fun poll(fds: Pointer, nfds: Long, timeoutMs: Int): Int
    fun tcgetattr(fd: Int, termios: Pointer): Int
    fun tcsetattr(fd: Int, optionalActions: Int, termios: Pointer): Int
    fun isatty(fd: Int): Int
    fun fcntl(fd: Int, cmd: Int, arg: Int): Int
}

internal object Libc {
    const val SOL_SOCKET = 1
    const val SO_PEERCRED = 17
    const val SCM_RIGHTS = 1
    const val MSG_CMSG_CLOEXEC = 0x4000_0000
    const val MSG_CTRUNC = 0x8
    const val O_RDWR = 2
    const val O_NOCTTY = 0x100
    const val O_CLOEXEC = 0x80000
    const val POLLIN = 1
    const val ECHO = 8
    const val TCSANOW = 0
    const val TERMIOS_SIZE = 60
    const val C_LFLAG_OFFSET = 12

    val api: LibcApi? by lazy {
        try {
            if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) null else Native.load("c", LibcApi::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    val available: Boolean get() = api != null

    /** The file descriptor number of a JDK socket channel. Needs `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` (the launchers pass it); null when the JDK refuses. */
    fun fdOf(ch: SocketChannel): Int? {
        return try {
            val impl = Class.forName("sun.nio.ch.SocketChannelImpl")
            if (!impl.isInstance(ch)) return null
            val getFd = impl.getDeclaredMethod("getFD").apply { isAccessible = true }
            val fd = getFd.invoke(ch) as java.io.FileDescriptor
            val io = Class.forName("sun.nio.ch.IOUtil")
            val fdVal = io.getDeclaredMethod("fdVal", java.io.FileDescriptor::class.java).apply { isAccessible = true }
            fdVal.invoke(null, fd) as Int
        } catch (_: Throwable) {
            null
        }
    }

    /** One byte of payload plus (when [fdToSend] is not null) one file descriptor as SCM_RIGHTS. */
    fun sendByteWithFd(sock: Int, payload: Byte, fdToSend: Int?): Boolean {
        val c = api ?: return false
        val buf = Memory(1).apply { setByte(0, payload) }
        val iov = Memory(16).apply { setPointer(0, buf); setLong(8, 1) }
        val msg = Memory(56).apply { clear() }
        msg.setPointer(16, iov)
        msg.setLong(24, 1)
        var ctl: Memory? = null
        if (fdToSend != null) {
            ctl = Memory(24).apply { clear(); setLong(0, 20); setInt(8, SOL_SOCKET); setInt(12, SCM_RIGHTS); setInt(16, fdToSend) }
            msg.setPointer(32, ctl)
            msg.setLong(40, 24)
        }
        val n = c.sendmsg(sock, msg, 0)
        return n == 1L
    }

    const val MSG_PEEK = 2

    /** Looks at the next byte of the stream without consuming it (and without installing any descriptor). Blocks until a byte arrives; null on end of stream or error. */
    fun peekByte(sock: Int): Byte? {
        val c = api ?: return null
        val buf = Memory(1).apply { clear() }
        val iov = Memory(16).apply { setPointer(0, buf); setLong(8, 1) }
        val msg = Memory(56).apply { clear() }
        msg.setPointer(16, iov)
        msg.setLong(24, 1)
        val n = c.recvmsg(sock, msg, MSG_PEEK)
        return if (n == 1L) buf.getByte(0) else null
    }

    /** [fds] is every descriptor the kernel installed (up to [MAX_FDS]); the caller owns them all and must close them. */
    class Received(val byte: Byte, val fds: List<Int>, val truncated: Boolean) {
        val fd: Int? get() = fds.singleOrNull()
    }

    /** Room for CMSG_SPACE(8 * 4) = 48 bytes: eight descriptors; any more is cut by the kernel (MSG_CTRUNC, the surplus closed by it). */
    const val MAX_FDS = 8
    private const val CTL_SIZE = 16 + MAX_FDS * 4

    /** Reads exactly one byte with recvmsg, collecting EVERY passed descriptor (close-on-exec). Null on end of stream or error. */
    fun recvByteWithFd(sock: Int): Received? {
        val c = api ?: return null
        val buf = Memory(1).apply { clear() }
        val iov = Memory(16).apply { setPointer(0, buf); setLong(8, 1) }
        val ctl = Memory(CTL_SIZE.toLong()).apply { clear() }
        val msg = Memory(56).apply { clear() }
        msg.setPointer(16, iov)
        msg.setLong(24, 1)
        msg.setPointer(32, ctl)
        msg.setLong(40, CTL_SIZE.toLong())
        val n = c.recvmsg(sock, msg, MSG_CMSG_CLOEXEC)
        if (n != 1L) return null
        val flags = msg.getInt(48)
        val used = msg.getLong(40)
        val fds = ArrayList<Int>()
        var off = 0L
        while (off + 16 <= used && off + 16 <= CTL_SIZE) {
            val len = ctl.getLong(off)
            if (len < 16 || off + len > CTL_SIZE) break
            if (ctl.getInt(off + 8) == SOL_SOCKET && ctl.getInt(off + 12) == SCM_RIGHTS) {
                for (i in 0 until ((len - 16) / 4).toInt()) fds.add(ctl.getInt(off + 16 + i * 4L))
            }
            off += (len + 7) and 7L.inv()
        }
        return Received(buf.getByte(0), fds, (flags and MSG_CTRUNC) != 0)
    }

    /** The pid of the process that connected the socket (SO_PEERCRED `struct ucred { pid, uid, gid }`). */
    fun peerPid(sock: Int): Int? {
        val c = api ?: return null
        val v = Memory(12).apply { clear() }
        val len = Memory(4).apply { setInt(0, 12) }
        if (c.getsockopt(sock, SOL_SOCKET, SO_PEERCRED, v, len) != 0) return null
        return v.getInt(0).takeIf { it > 0 }
    }

    const val F_DUPFD_CLOEXEC = 1030

    /** A duplicate of [fd] (same open file, close-on-exec), for a terminal this process was started on but may not re-open (owned by another uid). */
    fun dup(fd: Int): Int? {
        val r = api?.fcntl(fd, F_DUPFD_CLOEXEC, 3) ?: return null
        return if (r >= 0) r else null
    }

    fun close(fd: Int) {
        api?.close(fd)
    }

    fun openTty(path: String): Int? {
        val c = api ?: return null
        val fd = c.open(path, O_RDWR or O_NOCTTY or O_CLOEXEC)
        return if (fd >= 0) fd else null
    }
}
