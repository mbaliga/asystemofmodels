package xyz.mdhv.asom.ut

import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostRefusedException
import xyz.mdhv.asom.desktop.SystemMonotonicClock
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString

/**
 * `--selftest-engine <modelId>`: CI ONLY. It drives the REAL control frames through a real [NodeSession] over in-process pipes: a
 * catalogue list, a consented download through the product downloader (the FileLedger hop rows are printed), the engine
 * conformance, and a generation. It is the only place a CI-only catalogue entry (stories15m) is offered; no frame can reach that gate.
 * What it proves is labelled by the caller: on a hosted runner it is "VIRTUALIZED - NOT DEVICE EVIDENCE".
 */
object EngineSelfTest {
    private const val DOWNLOAD_WAIT_MS = 30L * 60 * 1000
    private const val STEP_WAIT_MS = 10L * 60 * 1000

    fun run(vars: Map<String, String>, modelId: String, out: PrintStream, diag: Diag): Int {
        val layout = try {
            UtPaths.resolve(vars).also { UtPaths.ensure(it) }
        } catch (e: HostRefusedException) {
            diag.emit(DiagCode.REFUSED)
            return ExitCodes.REFUSED
        }
        val failures = ArrayList<String>()
        fun say(line: String) {
            out.println(line)
            out.flush()
        }
        fun check(ok: Boolean, what: String) {
            say((if (ok) "[ok] " else "[FAIL] ") + what)
            if (!ok) failures += what
        }

        val models = UtModels.production(layout, allowCiOnly = true)
        val toSession = PipedOutputStream()
        val fromUi = PipedInputStream(toSession, 1 shl 16)
        val frames = LinkedBlockingQueue<NodeFrame>()
        val session = NodeSession(
            reader = LineReader(fromUi),
            out = { frames.add(it) },
            lifecycle = NodeLifecycle(SystemMonotonicClock),
            diag = diag,
            openLedger = { FileLedger.open(layout.paths.ledgerDir.resolve("ledger.jsonl")) },
            selfTest = { JObject(emptyList()) },
            models = models,
        )
        var rc = -1
        val sessionThread = Thread({ rc = session.run() }, "asom-ut-selftest-engine-session").apply { isDaemon = true }
        sessionThread.start()

        val writeLock = Any()
        fun send(f: UiFrame) = synchronized(writeLock) {
            toSession.write(FrameCodec.encodeUi(f))
            toSession.write('\n'.code)
            toSession.flush()
        }
        // The plugin's heartbeat: the UI reports `active` every second while the app is open.
        val heartbeat = Thread({
            try {
                while (true) {
                    Thread.sleep(1000)
                    send(UiFrame.Lifecycle(UiLifecycle.ACTIVE))
                }
            } catch (_: InterruptedException) {
            } catch (_: IOException) {
            }
        }, "asom-ut-selftest-engine-heartbeat").apply { isDaemon = true }

        /** Waits for a frame matching [want]; every other frame is passed to [seen]. Null on timeout. */
        fun <T : NodeFrame> await(timeoutMs: Long, type: Class<T>, seen: (NodeFrame) -> Unit = {}, want: (T) -> Boolean = { true }): T? {
            val end = System.nanoTime() + timeoutMs * 1_000_000
            while (true) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return null
                val f = frames.poll(left, TimeUnit.MILLISECONDS) ?: return null
                if (type.isInstance(f)) {
                    @Suppress("UNCHECKED_CAST")
                    if (want(f as T)) return f
                }
                seen(f)
            }
        }

        try {
            say("selftest-engine: model=$modelId (CI only; a hosted runner is VIRTUALIZED - NOT DEVICE EVIDENCE)")
            send(UiFrame.Hello(CtlProtocol.VERSION))
            check(await(STEP_WAIT_MS, NodeFrame.HelloAck::class.java) != null, "hello_ack")
            send(UiFrame.Lifecycle(UiLifecycle.ACTIVE))
            heartbeat.start()

            send(UiFrame.EngineStatus)
            val status = await(STEP_WAIT_MS, NodeFrame.EngineStatusReport::class.java)?.status
            val present = (status?.get("present") as? JBool)?.value == true
            say("engine.status: ${status?.let { FrameCodec.encodeValue(it) }}")
            check(present, "a real llama.cpp engine is loaded (not NoopEngine)")
            if (!present) return finishRun(::say, failures, toSession, sessionThread, models)

            send(UiFrame.CatalogueList)
            val cat = await(STEP_WAIT_MS, NodeFrame.Catalogue::class.java)
            val profile = cat?.profile
            say("catalogue.list: profile ${profile?.let { FrameCodec.encodeValue(it) }}; ${cat?.models?.size ?: 0} models offered")
            val entry = cat?.models?.firstOrNull { (it["id"] as? JString)?.value == modelId }
            check(entry != null, "the catalogue offers $modelId")
            if (entry == null) return finishRun(::say, failures, toSession, sessionThread, models)
            val bytes = (entry["bytes"] as JInt).value
            val sha = (entry["sha256"] as JString).value
            say("model: $bytes bytes, sha256 ${sha.take(16)}..., ${(entry["shaSource"] as JString).value}, fit ${(entry["fitOk"] as JBool).value}")

            // The consent the owner would have seen: exactly these bytes and this checksum.
            send(UiFrame.DownloadStart(modelId, bytes, sha))
            var nextMark = 25L
            val done = await(DOWNLOAD_WAIT_MS, NodeFrame.DownloadDone::class.java, seen = { f ->
                if (f is NodeFrame.DownloadProgress && f.total > 0 && f.bytes * 100 / f.total >= nextMark) {
                    say("download.progress: ${f.bytes} / ${f.total} bytes")
                    nextMark = f.bytes * 100 / f.total + 25
                }
            })
            say("download.done: ${done?.result} (${done?.detail})")
            check(done?.result == DownloadResults.OK, "the product downloader fetched and verified $modelId")
            if (done?.result != DownloadResults.OK) return finishRun(::say, failures, toSession, sessionThread, models)

            send(UiFrame.LedgerQuery(0, 100))
            val rows = await(STEP_WAIT_MS, NodeFrame.Rows::class.java)?.rows.orEmpty()
            val hops = rows.filter { (it["egress"] as? JString)?.value == "download" }
            for (r in hops) {
                say("ledger row: egress=download provider=${(r["servedProvider"] as? JString)?.value} file=${(r["servedModel"] as? JString)?.value} status=${(r["status"] as? JInt)?.value} latencyMs=${(r["latencyMs"] as? JInt)?.value}")
            }
            check(hops.isNotEmpty(), "every HTTP hop is a FileLedger row (${hops.size} rows, written before each body)")
            check(hops.any { (it["status"] as? JInt)?.value == 200L || (it["status"] as? JInt)?.value == 206L }, "one hop answered with the body (200 or 206)")

            send(UiFrame.EngineVerify(modelId))
            val verified = await(STEP_WAIT_MS, NodeFrame.EngineVerified::class.java)
            for (c in verified?.checks.orEmpty()) say("engine.verify ${(c["id"] as JString).value}: ${(c["status"] as JString).value} ${(c["detail"] as JString).value}")
            check(verified?.ok == true, "EngineConformance C1-C3 pass on this CPU (${verified?.reason})")

            send(UiFrame.GenerateStart("g1", modelId, listOf(ChatMessage("user", "Once upon a time")), 48, 300))
            val text = StringBuilder()
            val end = await(STEP_WAIT_MS, NodeFrame.GenerateEnd::class.java, seen = { f -> if (f is NodeFrame.GenerateToken) text.append(f.delta) })
            say("generate: ${text.length} chars: ${text.toString().replace('\n', ' ').take(100)}")
            say("generate.end: ${end?.completionTokens} tokens, ${(end?.tokPerSecX10 ?: 0) / 10}.${(end?.tokPerSecX10 ?: 0) % 10} tok/s, finish ${end?.finish}")
            check(end != null && text.isNotBlank() && end.completionTokens > 0, "a non-empty answer from the real engine")
            check(end != null && end.tokPerSecX10 > 0, "tok/s is reported")
            check((end?.record?.get("provenance") as? JString)?.value?.startsWith("served by this device/") == true, "the record says it was served by this device")

            send(UiFrame.LedgerQuery(0, 100))
            val rows2 = await(STEP_WAIT_MS, NodeFrame.Rows::class.java)?.rows.orEmpty()
            val local = rows2.filter { (it["egress"] as? JString)?.value == "local" }
            check(local.size == 1, "the generation wrote one egress=local row (${local.size})")
        } finally {
            heartbeat.interrupt()
        }
        return finishRun(::say, failures, toSession, sessionThread, models)
    }

    private fun finishRun(say: (String) -> Unit, failures: List<String>, toSession: PipedOutputStream, thread: Thread, models: ModelsService): Int {
        try {
            toSession.write(FrameCodec.encodeUi(UiFrame.Shutdown))
            toSession.write('\n'.code)
            toSession.flush()
            toSession.close()
        } catch (_: IOException) {
        }
        thread.join(60_000)
        models.close()
        say("selftest-engine: " + if (failures.isEmpty()) "OK" else "FAILED (${failures.joinToString("; ")})")
        return if (failures.isEmpty()) ExitCodes.OK else ExitCodes.ERROR
    }
}
