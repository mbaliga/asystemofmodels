package xyz.mdhv.asom.desktop.linux.control

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.desktop.json.StrictJson

/**
 * Helpers for the real-process tests. The node refuses to run as root, so when the test runs as root every node and every CLI is started through `setpriv` as uid 65534;
 * otherwise they run as the test's own user. Evidence label: LAB (a container on x86_64 Linux), not a device.
 */
object ProcKit {
    val installDir: Path = Path.of(System.getProperty("asom.installDir") ?: error("asom.installDir not set"))
    val pythonDir: Path = Path.of(System.getProperty("asom.repoRoot")).resolve("desktop/node/src/test/python")
    const val OTHER_UID = 65534

    fun myUid(): Int = File("/proc/self/status").readLines().first { it.startsWith("Uid:") }.removePrefix("Uid:").trim().split(Regex("\\s+"))[0].toInt()

    fun isRoot(): Boolean = myUid() == 0

    /** The command as the node's uid (65534 when this test is root). */
    fun asNodeUser(cmd: List<String>): List<String> =
        if (isRoot()) listOf("/usr/bin/setpriv", "--reuid=$OTHER_UID", "--regid=$OTHER_UID", "--clear-groups") + cmd else cmd

    /** The command as ANOTHER uid than the node's (the node is root in the cross-uid test, so 65534 is another one; a non-root runner uses sudo to `nobody`). */
    fun asStranger(cmd: List<String>): List<String>? =
        if (isRoot()) listOf("/usr/bin/setpriv", "--reuid=$OTHER_UID", "--regid=$OTHER_UID", "--clear-groups") + cmd
        else if (runCatching { ProcessBuilder("sudo", "-n", "true").start().waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)) listOf("sudo", "-n", "-u", "nobody") + cmd else null

    fun sandbox(prefix: String = "asom-it-"): Path {
        val d = Files.createTempDirectory(Path.of("/var/tmp"), prefix)
        Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxrwxrwx"))
        return d
    }

    /** One installed node (`asom-node --foreground`) with its own XDG directories under [home]. */
    class Node(val home: Path, val extraArgs: List<String> = emptyList(), val extraEnv: Map<String, String> = emptyMap(), val launcher: List<String>? = null) : AutoCloseable {
        val run: Path = home.resolve("run")
        val socket: Path = run.resolve("asom/ctl.sock")
        val outFile: Path = home.resolve("node.out")
        val errFile: Path = home.resolve("node.err")
        lateinit var process: Process

        fun env(pb: ProcessBuilder): ProcessBuilder {
            val e = pb.environment()
            e.remove("JAVA_TOOL_OPTIONS")
            e["HOME"] = home.toString()
            e["XDG_STATE_HOME"] = home.resolve("state").toString()
            e["XDG_DATA_HOME"] = home.resolve("data").toString()
            e["XDG_RUNTIME_DIR"] = run.toString()
            e.putAll(extraEnv)
            return pb
        }

        fun start(): Node {
            Files.createDirectories(run)
            Files.setPosixFilePermissions(run, PosixFilePermissions.fromString("rwx------").let { if (isRoot()) PosixFilePermissions.fromString("rwxrwxrwx") else it })
            val cmd = launcher ?: listOf(installDir.resolve("bin/asom-node").toString(), "--foreground") + extraArgs
            val pb = env(ProcessBuilder(asNodeUser(cmd)))
            pb.redirectOutput(outFile.toFile()).redirectError(errFile.toFile()).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            process = pb.start()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (!(Files.exists(errFile) && Files.readString(errFile).contains("control-socket=") && Files.exists(socket))) {
                check(process.isAlive) { "node exited early: " + Files.readString(errFile) }
                check(System.nanoTime() < end) { "node did not start in 90 s: " + Files.readString(errFile) }
                Thread.sleep(100)
            }
            return this
        }

        /** The real `asom` CLI as this node's user, no terminal (setsid, stdin /dev/null). Returns (exit, stdout, stderr). */
        fun cli(vararg args: String, timeoutS: Long = 120): Triple<Int, String, String> {
            val cmd = asNodeUser(listOf("/usr/bin/setsid", "-w", installDir.resolve("bin/asom").toString(), "--mode=foreground") + args)
            val out = Files.createTempFile(home, "cli-out-", ".txt")
            val err = Files.createTempFile(home, "cli-err-", ".txt")
            val pb = env(ProcessBuilder(cmd)).redirectOutput(out.toFile()).redirectError(err.toFile()).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            val p = pb.start()
            check(p.waitFor(timeoutS, TimeUnit.SECONDS)) { "asom ${args.toList()} did not finish" }
            return Triple(p.exitValue(), Files.readString(out), Files.readString(err))
        }

        /** The real `asom` CLI under a pseudo-terminal that the test drives (T17(g): the pty allocator is a same-uid process). */
        fun ctty(vararg args: String): Pty {
            val cmd = asNodeUser(listOf(installDir.resolve("bin/asom").toString(), "--mode=foreground") + args)
            return Pty.start(cmd, env = { env(it) }, chownTty = if (isRoot()) OTHER_UID else null)
        }

        /** The CLI under a pty, with a recording proxy between it and the daemon (the proxy is a child of the same terminal session). The capture goes to [log]. */
        fun cttyViaProxy(log: Path, vararg args: String): Pty {
            val proxyRun = home.resolve("run-proxy")
            val cli = listOf(installDir.resolve("bin/asom").toString(), "--mode=foreground") + args
            val cmd = asNodeUser(listOf("python3", pythonDir.resolve("uds_proxy.py").toString(), proxyRun.resolve("asom/ctl.sock").toString(), socket.toString(), log.toString(), "--") + cli)
            Files.createDirectories(proxyRun)
            Files.setPosixFilePermissions(proxyRun, PosixFilePermissions.fromString("rwxrwxrwx"))
            return Pty.start(cmd, env = { pb -> env(pb).also { it.environment()["XDG_RUNTIME_DIR"] = proxyRun.toString() } }, chownTty = if (isRoot()) OTHER_UID else null)
        }

        override fun close() {
            if (::process.isInitialized && process.isAlive) {
                process.destroy()
                if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }

    /** A child under a real pty, driven through `pty_driver.py` (lines in, JSON lines out). */
    class Pty private constructor(private val proc: Process) : AutoCloseable {
        private val w = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
        private val r = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))

        private fun send(line: String) { w.write(line + "\n"); w.flush() }

        fun write(text: String) = send("SEND " + JsonPrimitive(text))

        /** Waits for [regex] in the terminal output (since the last match). Returns the groups; fails the test with the buffer if it does not come. */
        fun expect(regex: String, secs: Int = 60): List<String> {
            send("EXPECT $secs $regex")
            val o = StrictJson.parse(r.readLine() ?: error("pty driver ended")) as JsonObject
            val ev = (o["ev"] as JsonPrimitive).content
            check(ev == "match") { "expected /$regex/ on the terminal, got: " + o["buf"] }
            return (o["groups"] as kotlinx.serialization.json.JsonArray).map { (it as JsonPrimitive).content }
        }

        /** Waits for the child to exit. Returns (exit code, everything it printed). */
        fun finish(secs: Int = 60): Pair<Int, String> {
            send("WAIT $secs")
            val o = StrictJson.parse(r.readLine() ?: error("pty driver ended")) as JsonObject
            return ((o["code"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1) to ((o["out"] as JsonPrimitive).content)
        }

        fun dump(): String { send("DUMP"); return ((StrictJson.parse(r.readLine()!!) as JsonObject)["out"] as JsonPrimitive).content }

        fun kill() = send("KILL")

        override fun close() { runCatching { proc.destroyForcibly() } }

        companion object {
            fun start(cmd: List<String>, env: (ProcessBuilder) -> ProcessBuilder, chownTty: Int?): Pty {
                val driver = listOf("python3", pythonDir.resolve("pty_driver.py").toString()) + (chownTty?.let { listOf("--chown-tty", it.toString()) } ?: emptyList()) + listOf("--") + cmd
                val pb = env(ProcessBuilder(driver)).redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD)
                return Pty(pb.start())
            }
        }
    }

    /** The raw client of `uds_client.py` (no CLI, no JVM), as the node's user, with no controlling terminal. Returns the response frames. */
    fun raw(socket: Path, mode: String, requestJson: String, asUser: Boolean = true): List<String> {
        // A stranger uid (nobody) cannot read a checkout under a 0750 home such as /home/runner: stage the client where any uid can.
        val client = if (asUser) pythonDir.resolve("uds_client.py") else {
            val dir = Files.createTempDirectory(Path.of("/var/tmp"), "asom-udsclient-")
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
            val f = Files.copy(pythonDir.resolve("uds_client.py"), dir.resolve("uds_client.py"))
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"))
            f
        }
        val base = listOf("/usr/bin/setsid", "-w", "python3", client.toString(), socket.toString(), mode, requestJson)
        val cmd = if (asUser) asNodeUser(base) else (asStranger(base) ?: error("no way to become another uid"))
        val p = ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).start()
        val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
        check(p.waitFor(60, TimeUnit.SECONDS))
        return out.lines().filter { it.startsWith("{") }
    }
}
