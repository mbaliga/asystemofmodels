package xyz.mdhv.asom.desktop.cli

import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Where an export (ledger, trace, route log) ends up. The CLI creates the file as ITS OWN uid, exclusively (O_CREAT|O_EXCL), without following a symlink
 * (O_NOFOLLOW) and mode 0600, so an existing path or a planted symlink is refused and the daemon never sees the path (S3_PLAN 4.7: no command takes a daemon-side path).
 */
object ExportFile {
    class Refused(message: String, cause: Throwable? = null) : IOException(message, cause)

    private val POSIX = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    fun create(path: Path): SeekableByteChannel {
        try {
            val opts = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            // Windows (no POSIX attribute view) rejects the mode attribute with UnsupportedOperationException; the file then inherits the
            // owner-only ACL of the user's profile directory instead.
            return if (POSIX) Files.newByteChannel(path, opts, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else Files.newByteChannel(path, opts)
        } catch (e: FileAlreadyExistsException) {
            throw Refused("refusing to write $path: it already exists (or is a symbolic link)", e)
        } catch (e: IOException) {
            // O_NOFOLLOW on a symlink is ELOOP, which the JDK reports as a FileSystemException
            throw Refused("cannot create $path: ${e.message}", e)
        }
    }
}
