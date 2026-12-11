package xyz.mdhv.asom.desktop.mesh

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ConfirmedNet(val ifaceId: String, val kind: String, val fingerprint: String)

/**
 * What the mesh keeps between runs, in `<stateDir>/mesh-state.json` (0600, atomic write, never through a symlink): whether the owner enabled the mesh, the
 * networks the owner confirmed (interface id, kind, fingerprint; never an address), the advisor model, the trace switch and the alias key.
 * Lending is deliberately NOT here: a node always starts with lending OFF.
 */
@Serializable
data class MeshStateDoc(
    val v: Int = 1,
    val enabled: Boolean = false,
    val confirmed: List<ConfirmedNet> = emptyList(),
    val advisorModel: String? = null,
    val trace: Boolean = false,
    /** 32 random bytes, base64: the local key of the per-app peer alias (`X-Asom-Served-By: peer:<alias>/<model>`). Never leaves the device. */
    val aliasKey: String? = null,
)

class MeshStateFile(private val file: Path) {
    private companion object {
        val POSIX = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    }
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    @Synchronized fun read(): MeshStateDoc {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return MeshStateDoc()
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "the mesh state path is not a regular file: $file" }
        return json.decodeFromString(MeshStateDoc.serializer(), Files.readString(file, Charsets.UTF_8))
    }

    @Synchronized fun write(doc: MeshStateDoc) {
        val dir = file.parent
        Files.createDirectories(dir)
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "the mesh state path is not a regular file: $file" }
        val tmp = if (POSIX) Files.createTempFile(dir, "mesh-state-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        else Files.createTempFile(dir, "mesh-state-", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(MeshStateDoc.serializer(), doc), Charsets.UTF_8)
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    @Synchronized fun update(f: (MeshStateDoc) -> MeshStateDoc): MeshStateDoc = f(read()).also { write(it) }

    @Synchronized fun aliasKey(): ByteArray {
        val cur = read()
        cur.aliasKey?.let { return Base64.getDecoder().decode(it) }
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        write(cur.copy(aliasKey = Base64.getEncoder().encodeToString(k)))
        return k
    }
}
