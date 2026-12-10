package xyz.mdhv.asom.desktop.mesh

import java.io.IOException
import java.io.PrintStream
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.NodeEnv
import xyz.mdhv.asom.desktop.cli.MeshCli
import xyz.mdhv.asom.desktop.control.CallerIdentity
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport
import xyz.mdhv.asom.desktop.control.StreamingControlHandler
import xyz.mdhv.asom.desktop.control.VerifiedTty

/**
 * The node's OWN console (D-S3-14): `asom-node --interactive`. A terminal the node process itself reads and writes, with the prompt, the y/N, the typed
 * pairing code, the key and the passphrase staying in this process. Nothing here is a socket, a file or a frame.
 */
interface InteractiveConsole {
    /** Where the CLI verbs print. */
    val out: PrintStream

    /** Prints [prompt] and reads one line with echo on. Null at the end of input. */
    fun readLine(prompt: String): String?

    /** Prints [prompt] and reads one line with echo off. Null at the end of input. The caller wipes the array. */
    fun readSecret(prompt: String): CharArray?
}

/** The JVM's real console, or null when stdin or stdout is not a terminal (a pipe, a redirect, a service). Never a stand-in. */
class SystemInteractiveConsole private constructor(private val c: java.io.Console) : InteractiveConsole {
    override val out: PrintStream = PrintStream(ConsoleOut(c), true, "UTF-8")
    override fun readLine(prompt: String): String? = c.readLine("%s", prompt)
    override fun readSecret(prompt: String): CharArray? = c.readPassword("%s", prompt)

    companion object {
        /**
         * JDK 22 and later give a non-null console over a pipe (its own provider); `Console.isTerminal()` exists there and is asked by reflection, so a pipe is
         * refused on every JDK this node runs on. On JDK 17 and 21 the default provider already returns null unless both ends are terminals.
         */
        fun open(): InteractiveConsole? {
            val c = System.console() ?: return null
            val terminal = runCatching { java.io.Console::class.java.getMethod("isTerminal").invoke(c) as Boolean }.getOrNull()
            if (terminal == false) return null
            return SystemInteractiveConsole(c)
        }
    }
}

/** Bytes the CLI printed, decoded as UTF-8 and written through the console's own writer (it knows the console's code page). */
private class ConsoleOut(private val c: java.io.Console) : java.io.OutputStream() {
    private val buf = java.io.ByteArrayOutputStream()
    override fun write(b: Int) { buf.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
    override fun flush() {
        if (buf.size() == 0) return
        c.writer().write(buf.toString(Charsets.UTF_8))
        c.writer().flush()
        buf.reset()
    }
}

/** A [VerifiedTty] over the node's own console: the caller IS the hosting process. */
private class ConsoleTty(private val console: InteractiveConsole) : VerifiedTty {
    override fun confirm(prompt: String): Boolean {
        val a = console.readLine(prompt)?.trim()?.lowercase() ?: return false
        return a == "y" || a == "yes"
    }

    override fun readSecret(prompt: String): CharArray? = console.readSecret(prompt)
    override fun readLine(prompt: String): String? = console.readLine(prompt)
    override fun write(text: String) { console.out.print(text); console.out.flush() }
}

/**
 * A read-eval loop over the owner console. Every line is one `asom` mesh verb (the same words as the CLI), parsed by [MeshCli], answered by the same
 * [StreamingControlHandler] the control socket serves, with this process's console as the verified terminal. The trust gate is not in front of it because the
 * caller is the console of the process that owns the mesh (on Windows this is the only place a trust-raising verb can run: the socket refuses them).
 */
object InteractiveHost {
    const val PROMPT = "asom> "
    private const val CALLER = "local-console"

    fun transport(handler: StreamingControlHandler, console: InteractiveConsole): ControlTransport {
        val caller = CallerIdentity(CALLER, tty = ConsoleTty(console))
        return ControlTransport { request: ControlRequest, onFrame: (ControlResponse) -> Unit ->
            var last: ControlResponse? = null
            handler.stream(request, caller) { r -> if (ControlStream.isFinal(r)) last = r else onFrame(r) }
            last ?: throw IOException("the handler produced no final frame")
        }
    }

    /** Splits a line on blanks; a double-quoted part keeps its blanks. Null on an unterminated quote. */
    fun words(line: String): List<String>? {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        var any = false
        for (ch in line) {
            when {
                ch == '"' -> { quoted = !quoted; any = true }
                ch.isWhitespace() && !quoted -> if (any) { out += cur.toString(); cur.setLength(0); any = false }
                else -> { cur.append(ch); any = true }
            }
        }
        if (quoted) return null
        if (any) out += cur.toString()
        return out
    }

    /** Runs until `exit`, `quit` or the end of input. Returns the exit code. */
    fun run(handler: StreamingControlHandler, console: InteractiveConsole, env: NodeEnv): Int {
        val cliEnv = NodeEnv(env.userName, env.vars, console.out, console.out)
        val cli = MeshCli(cliEnv, transport(handler, console), json = false)
        console.out.println("asom interactive console: mesh enable | lan confirm [iface] | pair show | pair join <link> | peers | lend on|off | chat <model> <prompt> | keys add <name> | help | exit")
        while (true) {
            val line = console.readLine(PROMPT) ?: return ExitCodes.OK
            val w = words(line)
            when {
                w == null -> console.out.println("asom: unterminated quote")
                w.isEmpty() -> {}
                w[0] == "exit" || w[0] == "quit" -> return ExitCodes.OK
                w[0] == "help" -> console.out.println("verbs: mesh enable|disable|status|firewall, lan confirm [iface], pair show, pair join <link>, peers [grant|revoke|suspend|restore|forget], lend on|off, manifest show|share, keys add|list|remove, unlock, advisor on <model>|off, chat <model> <prompt>, route-log, ledger export <path>")
                else -> {
                    val code = cli.run(w.let { if (it[0] == "asom") it.drop(1) else it })
                    if (code == null) console.out.println("asom: unknown verb: ${w.first().take(24)}") else console.out.println("exit=$code")
                }
            }
        }
    }
}
