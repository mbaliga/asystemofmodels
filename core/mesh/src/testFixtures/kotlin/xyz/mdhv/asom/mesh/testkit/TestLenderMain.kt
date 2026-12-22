package xyz.mdhv.asom.mesh.testkit

import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import xyz.mdhv.asom.mesh.identity.FileNikStore
import xyz.mdhv.asom.mesh.identity.MemoryLeafStore
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.JvmInterfaceProvider
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.MeshConfig
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.PeerOutcome
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.session.SecureIds
import xyz.mdhv.asom.mesh.trust.FileRegistryStore
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.wire.InferOp
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform

/**
 * TEST-ONLY node for the hosted multi-node jobs (S3_PLAN 7.1): a real [MeshNode] with a deterministic fake engine, a file NIK, a file registry and a JSONL ledger.
 * It refuses to start without `-Dasom.mesh.testLoopback=true` and ships only in `mesh-testkit-UNSIGNED-not-for-release.zip`.
 *
 * ```
 * --role lender|requester      (default lender)
 * --port N                     peer listener port (default 11436)
 * --advertise host:port        publish this address in the QR and in HELLO instead of the bind address (repeatable), e.g. 10.0.2.2:11436 for an Android emulator
 * --decode-tps D --ttft-ms N --fail-after-tokens N     the fake engine: tokens per second, time to first token, die after N tokens
 * --model ID                   the one model the fake engine serves (default stories15m)
 * --sas CODE | --sas-stdin     role lender (D): compare the typed code, so a wrong one is refused. Default: auto-approve, printing "SAS: ..."
 * --join QR                    role requester (S): scan this text; prints "SAS: ..." for the owner of D; --approve approves at once, otherwise a line on stdin
 * --requests N --max-tokens K  role requester: run N attempts after pairing
 * --dir DIR                    state: nik.p8, registry.json, ledger.jsonl, frames.jsonl (default: a fresh temp dir)
 * --loopback                   use a 127.0.0.1 interface (the test policy) instead of the real interfaces; otherwise every WIFI and ETHERNET interface is confirmed
 * --serve-seconds N            role lender: exit after N seconds (default: until stdin closes)
 * ```
 */
object TestLenderMain {
    @JvmStatic fun main(args: Array<String>) {
        exitProcess(run(args, System.out, System.`in`))
    }

    private class Opts(args: Array<String>) {
        val kv = HashMap<String, MutableList<String>>()
        val flags = HashSet<String>()

        init {
            var i = 0
            while (i < args.size) {
                val a = args[i]
                require(a.startsWith("--")) { "unexpected argument $a" }
                val k = a.removePrefix("--")
                if (k in FLAGS) flags += k else kv.getOrPut(k) { ArrayList() } += args.getOrElse(++i) { throw IllegalArgumentException("--$k needs a value") }
                i++
            }
        }

        fun s(k: String, d: String? = null) = kv[k]?.last() ?: d
        fun all(k: String) = kv[k].orEmpty()
        fun l(k: String, d: Long) = s(k)?.toLong() ?: d
        fun d(k: String, dflt: Double) = s(k)?.toDouble() ?: dflt

        companion object {
            val FLAGS = setOf("sas-stdin", "approve", "loopback")
        }
    }

    fun run(args: Array<String>, out: PrintStream, stdin: InputStream): Int {
        if (System.getProperty(LoopbackPolicy.FLAG) != "true") {
            out.println("REFUSED: TestLenderMain is a TEST-ONLY binary; start it with -D${LoopbackPolicy.FLAG}=true")
            return 2
        }
        val o = try { Opts(args) } catch (e: IllegalArgumentException) { out.println("ERROR: ${e.message}"); return 2 }
        val role = o.s("role", "lender")!!
        val dir: Path = o.s("dir")?.let { Paths.get(it) } ?: Files.createTempDirectory("asom-testlender-")
        Files.createDirectories(dir)
        val nik = FileNikStore(dir.resolve("nik.p8")).openOrCreate()
        val registry = FileRegistryStore(dir.resolve("registry.json"))
        val ledger = JsonlRouteSink(dir.resolve("ledger.jsonl"))
        val frames = FrameTap(dir.resolve("frames.jsonl"), o.s("name", role)!!)
        val model = o.s("model", "stories15m")!!
        val engine = ScriptedEngine(setOf(model), o.d("decode-tps", 20.0), o.l("ttft-ms", 200), o.s("fail-after-tokens")?.toInt() ?: -1)
        val interfaces: InterfaceProvider = if ("loopback" in o.flags) StaticInterfaces(listOf(NodeKit.loopbackIface())) else JvmInterfaceProvider()
        val node = MeshNode(
            MeshConfig(o.s("name", "testkit-$role")!!, Platform.LINUX, KeyTier.FILE, "asom-testkit/0.0.1", port = o.s("port")?.toInt() ?: 11436, advertise = o.all("advertise"),
                pairingGrants = setOf(Scope.INFER, Scope.STATE, Scope.MANIFEST), tickMs = 250),
            nik, MemoryLeafStore(), registry, ledger, interfaces, FixedSituation(FixedSituation.serving(listOf(model))), engine, ServingHolder(), clock = Clock.SYSTEM, ids = SecureIds(),
            decorate = { c, label -> frames.wrap(c, label) },
        )
        out.println("NODE ${nik.pin} role=$role dir=$dir")
        node.enable()
        for (i in node.listInterfaces()) {
            val ok = if ("loopback" in o.flags) i.kind == IfaceKind.LOOPBACK else i.kind == IfaceKind.WIFI || i.kind == IfaceKind.ETHERNET
            if (ok) out.println("CONFIRM ${i.id} ${i.kind} -> ${node.confirmNetwork(i.id)::class.simpleName}")
        }
        out.println("LISTEN " + node.boundAddresses.zip(node.boundPorts).joinToString(",") { "${it.first}:${it.second}" })
        // Pre-authentication refusals and raw accept failures, as they happen: the only way a hosted run learns WHY a TLS handshake died before any frame (the ledger and tap stay empty).
        val watcher = Thread {
            var seenRefusals = 0
            var seenErrors = 0
            try {
                while (true) {
                    val r = node.inboundRefusals
                    while (seenRefusals < r.size) { val x = r[seenRefusals++]; out.println("REFUSAL ${x.refusal} ${x.chainReject ?: "-"}") }
                    val er = node.inboundAcceptErrors
                    while (seenErrors < er.size) out.println("ACCEPT-ERROR ${er[seenErrors++]}")
                    Thread.sleep(25)
                }
            } catch (_: InterruptedException) { }
        }.also { it.isDaemon = true; it.name = "lender-refusal-watch"; it.start() }
        return try {
            if (role == "requester") requester(node, o, out, stdin, model) else lender(node, o, out, stdin)
        } finally {
            watcher.interrupt()
            node.close()
            ledger.close()
        }
    }

    private fun lender(node: MeshNode, o: Opts, out: PrintStream, stdin: InputStream): Int {
        if (node.peers().isEmpty() || "window" in o.kv) {
            val w = node.openPairingWindow()
            out.println("QR: ${w.qr}")
            val h = node.pairingHandle!!
            val typed = o.s("sas")
            val lines = if ("sas-stdin" in o.flags) stdin.bufferedReader() else null
            val end = System.currentTimeMillis() + 120_000
            var announced = false
            while (!h.finished && System.currentTimeMillis() < end) {
                when {
                    typed != null && h.state == "AWAIT_TYPED_CODE" -> { node.approve(typed); Thread.sleep(100) }
                    lines != null && h.state == "AWAIT_TYPED_CODE" && lines.ready() -> { node.approve(lines.readLine()?.trim()); Thread.sleep(100) }
                    typed == null && lines == null -> node.testOnlyExpectedSas()?.let {
                        if (!announced) { out.println("SAS: $it"); announced = true }
                        node.approve(it)
                    }
                }
                Thread.sleep(50)
            }
            out.println("PAIRING ${h.state} ${h.detail ?: ""}".trim())
            if (h.state != "DONE") return 1
            out.println("PAIRED ${h.peer?.nodeId}")
        }
        out.println("READY")
        val latch = CountDownLatch(1)
        val secs = o.s("serve-seconds")?.toLong()
        if (secs != null) latch.await(secs, TimeUnit.SECONDS) else { try { while (stdin.read() >= 0) Unit } catch (_: Exception) { } }
        return 0
    }

    private fun requester(node: MeshNode, o: Opts, out: PrintStream, stdin: InputStream, model: String): Int {
        val qr = o.s("join") ?: run { out.println("ERROR: --join <qr> is required for the requester role"); return 2 }
        val h = node.join(qr)
        if (!h.awaitState("SHOW_SAS", 20_000)) { out.println("PAIRING ${h.state} ${h.detail ?: ""}".trim()); return 1 }
        out.println("SAS: ${h.sas}")
        if ("approve" in o.flags) node.approve() else { stdin.bufferedReader().readLine(); node.approve() }
        val st = h.await(30_000)
        out.println("PAIRING $st ${h.detail ?: ""}".trim())
        if (st != "DONE") return 1
        val peer: Pin = h.peer!!
        node.setRoute(peer, true)
        val n = o.l("requests", 0).toInt()
        var bad = 0
        for (i in 1..n) {
            val t0 = System.nanoTime()
            val max = o.l("max-tokens", 16)
            val spec = OfferSpec("testkit", "req-$i", 0, model, InferOp.CHAT, 60_000, 8, max, true)
            val body = "{\"model\":\"$model\",\"max_tokens\":$max,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}".toByteArray()
            val r = node.executor.execute(peer, spec, body).await(90_000)
            val ms = (System.nanoTime() - t0) / 1_000_000
            val line = when (r) {
                is PeerOutcome.Completed -> "Completed tokens=${String(r.body).trim().split(' ').size} bytesOut=${r.bytesOut} bytesIn=${r.bytesIn}"
                is PeerOutcome.Declined -> "Declined ${r.outcome.meshCode} bytesOut=${r.bytesOut} bytesIn=${r.bytesIn}"
                is PeerOutcome.Failed -> "Failed ${r.outcome.meshCode} partial=${r.body.size} bytesOut=${r.bytesOut} bytesIn=${r.bytesIn}"
                is PeerOutcome.Unreachable -> "Unreachable ${r.code}"
            }
            if (r !is PeerOutcome.Completed) bad++
            out.println("ATTEMPT $i $line ms=$ms")
        }
        return if (bad == 0) 0 else 3
    }
}

@Suppress("unused") private fun Iface.describe() = "$id $kind"
