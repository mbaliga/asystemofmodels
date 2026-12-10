package xyz.mdhv.asom.mesh.ledger

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.ParseResult
import xyz.mdhv.asom.manifest.json.StrictJson

/** An append that did not become durable. The caller sends nothing further that depends on the row (LAB_SPEC 7.7). */
class LedgerWriteException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The only operation a sink offers is `append`: rows are never updated or deleted (law L-L6, principle P4). `append` returns only
 * after the row is durable and throws [LedgerWriteException] when it is not.
 */
interface RowSink {
    @Throws(LedgerWriteException::class)
    fun append(row: LabRouteRecord)
}

class MemorySink : RowSink {
    private val rows = ArrayList<LabRouteRecord>()

    @Synchronized
    override fun append(row: LabRouteRecord) {
        rows += row.requireWellFormed()
    }

    @Synchronized
    fun all(): List<LabRouteRecord> = rows.toList()
}

/**
 * The desktop and lab ledger (LAB_SPEC 7.5): one JCS row per line, UTF-8, `\n`; `FileChannel.write` then `force(false)` per append, and
 * the append returns only after `force`. It throws on failure. Only process death is claimed, never power loss.
 *
 * Opening a file whose last byte is not `\n` truncates the torn tail (a write cut by process death; `append` never returned for it, so it
 * was never reported durable) before the first append, so a new row can never merge onto it. An append that fails after any byte was
 * written truncates the file back to its length before the append (ERRATA ERR-FX-1). A rollback that itself fails POISONS the sink: every
 * later append throws until the file is reopened (LAB_SPEC R4-L-24, ERRATA ERR-FX4-LG-1), because acknowledging a row glued onto torn
 * bytes would make the whole file unreadable.
 */
class JsonlSink(
    val path: Path,
    private val force: (FileChannel) -> Unit = DEFAULT_FORCE,
    opener: (Path) -> FileChannel = ::openChannel,
) : RowSink, Closeable {
    private val channel: FileChannel = opener(path)
    private var poisoned: Throwable? = null

    @Synchronized
    override fun append(row: LabRouteRecord) {
        row.requireWellFormed()
        poisoned?.let { throw LedgerWriteException("sink poisoned by an earlier rollback failure: ${it.message}", it) }
        val line = row.toRowBytes() + '\n'.code.toByte()
        var start = -1L
        try {
            start = channel.size()
            val buf = ByteBuffer.wrap(line)
            while (buf.hasRemaining()) channel.write(buf)
            force(channel)
        } catch (e: IOException) {
            if (start >= 0) {
                try {
                    channel.truncate(start)
                } catch (t: IOException) {
                    t.addSuppressed(e)
                    poisoned = t
                }
            }
            throw LedgerWriteException("append failed: ${e.message}", e)
        }
    }

    override fun close() = channel.close()

    companion object {
        internal val DEFAULT_FORCE: (FileChannel) -> Unit = { it.force(false) }

        private const val SCAN_BLOCK = 8192

        /**
         * The ledger file is owner-only (contract.md 4.10). A new file is created 0600 where the file system has POSIX permissions; an EXISTING
         * file is tightened to 0600 there too (the open fails if that is not possible), and where the file system has an ACL view instead
         * (Windows) the file's ACL is replaced by a single entry for its owner. A symbolic link (or anything but a regular file) is refused: the
         * open-time tail truncation would otherwise be applied to its target (ERRATA ERR-FX4-LG-2).
         */
        internal fun openChannel(path: Path): FileChannel {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                } catch (_: UnsupportedOperationException) {
                    // no POSIX permissions here (Windows): create the file without them, or the tail scan below would find no file
                    try {
                        Files.createFile(path)
                    } catch (_: java.nio.file.FileAlreadyExistsException) {
                    }
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                }
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("the ledger path is not a regular file (a symbolic link or a directory is refused): $path")
            ownerOnly(path)
            truncateTornTail(path)
            return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
        }

        private fun ownerOnly(path: Path) {
            val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            if (posix != null) {
                val want = PosixFilePermissions.fromString("rw-------")
                if (posix.readAttributes().permissions() != want) posix.setPermissions(want)
                return
            }
            val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
            val only = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.owner).setPermissions(AclEntryPermission.values().toSet()).build()
            if (acl.acl != listOf(only)) acl.acl = listOf(only)
        }

        private fun truncateTornTail(path: Path) {
            FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { ch ->
                val size = ch.size()
                if (size == 0L) return
                val block = ByteBuffer.allocate(SCAN_BLOCK)
                var end = size
                while (end > 0) {
                    val from = maxOf(0L, end - SCAN_BLOCK)
                    block.clear().limit((end - from).toInt())
                    while (block.hasRemaining()) if (ch.read(block, from + block.position()) < 0) break
                    for (i in (end - from).toInt() - 1 downTo 0) {
                        if (block.get(i) == '\n'.code.toByte()) {
                            val keep = from + i + 1
                            if (keep < size) ch.truncate(keep)
                            return
                        }
                    }
                    end = from
                }
                ch.truncate(0)
            }
        }
    }
}

class CorruptRowException(val lineNo: Int, message: String) : Exception(message)

class JsonlRead(val rows: List<LabRouteRecord>, val tornTailBytes: Int)

object JsonlReader {
    /**
     * Every complete line must be a valid row. Bytes after the last `\n` are a torn tail (a write cut by process death): they are
     * reported, never parsed and never counted as a row.
     */
    fun read(path: Path): JsonlRead {
        val bytes = if (Files.exists(path)) Files.readAllBytes(path) else ByteArray(0)
        val rows = ArrayList<LabRouteRecord>()
        var start = 0
        var lineNo = 0
        for (i in bytes.indices) {
            if (bytes[i] == '\n'.code.toByte()) {
                lineNo++
                val line = bytes.copyOfRange(start, i)
                val parsed = StrictJson.parse(line)
                if (parsed !is ParseResult.Ok || parsed.value !is JObject) throw CorruptRowException(lineNo, "line $lineNo is not a JSON object: $parsed")
                rows += try {
                    LabRouteRecord.fromRow(parsed.value as JObject)
                } catch (e: IllegalArgumentException) {
                    throw CorruptRowException(lineNo, "line $lineNo is not a row: ${e.message}")
                }
                start = i + 1
            }
        }
        return JsonlRead(rows, bytes.size - start)
    }
}

/** Where in an append the injected failure strikes. */
enum class FailMode {
    /** The append throws before anything is written: the row is absent. */
    BEFORE_WRITE,

    /** The row is written and then the append throws (a crash between write and force): the row may be present, the caller must act as if it is not durable. */
    AFTER_WRITE,
}

/**
 * Wraps a sink and throws at the append indexes in [failAt] (0-based, counted over every append attempt). With [sticky] every append from
 * the first injected failure on throws too (a full disk); otherwise only the listed appends fail and the next one succeeds.
 */
class CrashInjectingSink(
    private val inner: RowSink,
    private val failAt: Set<Int>,
    private val mode: FailMode = FailMode.BEFORE_WRITE,
    private val sticky: Boolean = false,
) : RowSink {
    var attempts: Int = 0
        private set
    var failures: Int = 0
        private set

    @Synchronized
    override fun append(row: LabRouteRecord) {
        val index = attempts++
        val failing = index in failAt || (sticky && failures > 0)
        if (failing) {
            failures++
            if (mode == FailMode.AFTER_WRITE && index in failAt) inner.append(row)
            throw LedgerWriteException("injected failure at append #$index")
        }
        inner.append(row)
    }
}
