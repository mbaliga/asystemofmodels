package xyz.mdhv.asom.desktop.control

/**
 * A terminal the DAEMON itself has verified belongs to the calling process (S3_PLAN 4.7). The daemon prompts on it and reads the y/N
 * answer, the typed SAS, the key or the passphrase from it with echo off. Secrets therefore never travel as socket frames.
 *
 * The residual limit is T17(g): a same-uid process can allocate its own pty and become its controlling terminal, so a verified tty proves
 * "an interactive terminal of the calling process", not "a human". It does stop every non-interactive caller (a raw socket client, a
 * daemonised or `setsid` process with no controlling terminal, a client that passes a non-tty fd).
 */
interface VerifiedTty {
    /** Prints [prompt] on the terminal and reads one y/N answer. */
    fun confirm(prompt: String): Boolean

    /** Prints [prompt] and reads one line with echo off. The caller wipes the array. */
    fun readSecret(prompt: String): CharArray?

    /** Prints [prompt] and reads one line with echo ON (a typed pairing code). Null on end of input or a timeout. */
    fun readLine(prompt: String): String? = readSecret(prompt)?.let { String(it).also { _ -> it.fill('\u0000') } }

    /** Prints [text] on the terminal (a pairing code the owner reads out). Never a secret. */
    fun write(text: String) {}
}

/** What the transport knows about the socket the request arrived on. */
enum class SocketKind {
    /** Linux and macOS AF_UNIX: trust-raising verbs need a [VerifiedTty]. */
    UNIX_TTY_HANDOFF,

    /** Windows AF_UNIX with an owner-only ACL: trust-raising verbs never travel over it (D-S3-14). */
    WINDOWS_ACL_ONLY,
}

/**
 * Wraps the real handler. A trust-raising request ([ControlCommand.raisesTrust]) without a verified tty is answered FORBIDDEN and the
 * delegate is never called. On Windows the socket refuses them unconditionally ("use the desktop app"); they exist only in-process, where the
 * caller is the hosting process itself and calls the delegate directly.
 */
class TrustGate(private val kind: SocketKind, private val delegate: ControlHandler) : StreamingControlHandler {
    override fun stream(request: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        if (request.command.raisesTrust(request.args)) {
            val refused = verdict(request, caller)
            if (refused != null) {
                emit(refused)
                return
            }
        }
        if (delegate is StreamingControlHandler) delegate.stream(request, caller, emit) else emit(delegate.handle(request, caller))
    }

    /** Null means the request may proceed. */
    private fun verdict(request: ControlRequest, caller: CallerIdentity): ControlResponse? {
        return when (kind) {
            SocketKind.WINDOWS_ACL_ONLY ->
                ControlResponse(request.id, false, ControlCode.FORBIDDEN, "${request.command.wire} is not available over the control socket on Windows; use the desktop app")
            SocketKind.UNIX_TTY_HANDOFF ->
                if (caller.tty == null) {
                    ControlResponse(request.id, false, ControlCode.FORBIDDEN, "${request.command.wire} needs the caller's controlling terminal (tty handoff); none was verified" + (caller.ttyRefusal?.let { ": $it" } ?: ""))
                } else {
                    null
                }
        }
    }
}

/**
 * The decision the daemon makes about a terminal handed over with SCM_RIGHTS. Pure: the platform reads the facts (fstat of the fd,
 * `/proc/<pid>/stat`, `proc_pidinfo`) and passes them in, so the rule is tested without a terminal.
 */
object TtyCheck {
    class Facts(
        val callerUidAllowed: Boolean,
        val fdIsCharDevice: Boolean,
        /** `st_rdev` of the received fd, already in the tty_nr encoding (see [rdevToTtyNr]). */
        val fdTtyNr: Long,
        /** The caller's controlling terminal (`tty_nr`), or null if it has none or it is unreadable. */
        val callerTtyNr: Long?,
    )

    /** Null means verified; otherwise the reason (never carries a secret). */
    fun refusal(f: Facts): String? = when {
        !f.callerUidAllowed -> "caller uid is not permitted"
        !f.fdIsCharDevice -> "the handed fd is not a character device"
        f.callerTtyNr == null || f.callerTtyNr == 0L -> "the caller has no controlling terminal"
        f.fdTtyNr != f.callerTtyNr -> "the handed fd is not the caller's controlling terminal"
        else -> null
    }

    /**
     * The `tty_nr` field of `/proc/<pid>/stat` (field 7). `comm` is parenthesised and may contain spaces and parentheses, so the parse
     * starts after the LAST `)`. Returns null on any malformed input.
     */
    fun ttyNrFromProcStat(text: String): Long? {
        val close = text.lastIndexOf(')')
        if (close < 0) return null
        val f = text.substring(close + 1).trim().split(Regex("\\s+"))
        // after comm: state ppid pgrp session tty_nr
        return f.getOrNull(4)?.toLongOrNull()
    }

    /** The kernel's tty_nr encoding: `(major << 8) | (minor & 0xff) | ((minor & ~0xff) << 12)`. */
    fun encodeTtyNr(major: Long, minor: Long): Long = (major shl 8) or (minor and 0xff) or ((minor and 0xff.inv()) shl 12)

    /** glibc `major()`/`minor()` of a 64-bit `st_rdev`, re-encoded as tty_nr. */
    fun rdevToTtyNr(rdev: Long): Long {
        val major = ((rdev ushr 8) and 0xfffL) or ((rdev ushr 32) and 0xfff.toLong().inv())
        val minor = (rdev and 0xffL) or ((rdev ushr 12) and 0xff.toLong().inv())
        return encodeTtyNr(major, minor)
    }
}
