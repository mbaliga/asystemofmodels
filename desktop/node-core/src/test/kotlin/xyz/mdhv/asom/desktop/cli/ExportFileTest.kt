package xyz.mdhv.asom.desktop.cli

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import xyz.mdhv.asom.desktop.Captured
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport

/** Exports are created by the CLI as its own uid: exclusively (O_EXCL), without following a symlink (O_NOFOLLOW), mode 0600. No command takes a daemon-side path. */
class ExportFileTest {
    private val dir = Files.createTempDirectory("asom-export-")
    private val posix = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    /** Creating a symlink needs a privilege on Windows (developer mode or admin); a hosted runner may not have it. */
    private fun canSymlink(): Boolean = try {
        val t = dir.resolve("probe-target"); Files.writeString(t, "x")
        val l = dir.resolve("probe-link"); Files.createSymbolicLink(l, t); true
    } catch (_: Exception) { false } catch (_: Error) { false }

    @Test
    fun `a new export is created 0600 and written whole`() {
        val p = dir.resolve("ledger.jsonl")
        ExportFile.create(p).use { it.write(ByteBuffer.wrap("row\n".toByteArray())) }
        assertEquals("row\n", Files.readString(p))
        if (posix) assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(p))
    }

    @Test
    fun `an existing file is never overwritten`() {
        val p = dir.resolve("exists.jsonl")
        Files.writeString(p, "precious")
        assertFailsWith<ExportFile.Refused> { ExportFile.create(p) }
        assertEquals("precious", Files.readString(p))
    }

    @Test
    fun `a symlink at the path is refused, whether it points at a file or at nothing, and its target is untouched`() {
        assumeTrue(canSymlink(), "this account cannot create symbolic links")
        val target = dir.resolve("victim")
        Files.writeString(target, "victim data")
        val toFile = dir.resolve("link-to-file")
        Files.createSymbolicLink(toFile, target)
        assertFailsWith<ExportFile.Refused> { ExportFile.create(toFile) }
        assertEquals("victim data", Files.readString(target))
        val dangling = dir.resolve("link-to-nothing")
        Files.createSymbolicLink(dangling, dir.resolve("not-there"))
        assertFailsWith<ExportFile.Refused> { ExportFile.create(dangling) }
        assertFalse(Files.exists(dir.resolve("not-there")), "a dangling link is not followed to create its target")
    }

    @Test
    fun `a directory and a missing parent are refused`() {
        assertFailsWith<ExportFile.Refused> { ExportFile.create(dir) }
        assertFailsWith<ExportFile.Refused> { ExportFile.create(dir.resolve("no/such/dir/file")) }
    }

    @Test
    fun `the CLI writes the streamed frames of ledger export to the new file and refuses an existing path before asking the node`() {
        var asked = 0
        val t = ControlTransport { req, onFrame ->
            asked++
            onFrame(ControlStream.chunk(req.id, "{\"a\":1}\n")); onFrame(ControlStream.chunk(req.id, "{\"a\":2}\n"))
            ControlStream.end(req.id, mapOf("lines" to kotlinx.serialization.json.JsonPrimitive(2)))
        }
        val cap = Captured()
        val out = dir.resolve("export.jsonl")
        assertEquals(0, MeshCli(cap.env(), t, false).run(listOf("ledger", "export", out.toString())), cap.errText)
        assertEquals("{\"a\":1}\n{\"a\":2}\n", Files.readString(out))
        if (posix) assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(out))
        val cap2 = Captured()
        assertEquals(1, MeshCli(cap2.env(), t, false).run(listOf("ledger", "export", out.toString())))
        assertTrue("already exists" in cap2.errText, cap2.errText)
        assertEquals(1, asked, "the second export never reached the node")
        // a route log to a symlink is refused too
        if (canSymlink()) {
            val link = dir.resolve("log-link")
            Files.createSymbolicLink(link, out)
            val cap3 = Captured()
            assertEquals(1, MeshCli(cap3.env(), t, false).run(listOf("route-log", link.toString())))
        }
        assertEquals("{\"a\":1}\n{\"a\":2}\n", Files.readString(out))
    }

    @Test
    fun `no verb carries a path to the daemon`() {
        val seen = ArrayList<ControlRequest>()
        val t = ControlTransport { req, _ -> seen += req; ControlResponse(req.id, true, result = kotlinx.serialization.json.JsonObject(emptyMap())) }
        val cap = Captured()
        val target = dir.resolve("x.jsonl")
        for (words in listOf(listOf("ledger", "export", target.toString()), listOf("mesh", "trace", "export", dir.resolve("y").toString()), listOf("route-log", dir.resolve("z").toString()))) {
            MeshCli(cap.env(), t, false).run(words)
        }
        assertEquals(listOf(ControlCommand.LEDGER_EXPORT, ControlCommand.TRACE_EXPORT, ControlCommand.ROUTE_LOG), seen.map { it.command })
        assertTrue(seen.all { it.args.isEmpty() }, "the request carries no argument: the path stays with the CLI")
    }
}
