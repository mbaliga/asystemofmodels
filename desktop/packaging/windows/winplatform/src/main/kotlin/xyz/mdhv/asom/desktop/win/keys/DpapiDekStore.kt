package xyz.mdhv.asom.desktop.win.keys

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import xyz.mdhv.asom.desktop.vault.DekStore
import xyz.mdhv.asom.desktop.vault.VaultException
import xyz.mdhv.asom.desktop.win.api.DpapiPort

/**
 * The BYOK vault's data key on Windows (OD-S3-2): 32 random bytes wrapped by `CryptProtectData` in the OWNER's scope (flags 0, never the machine
 * scope), kept in `keys.dek` beside the vault. The wrapped blob opens only for the same user on the same machine; a copy of both files elsewhere is
 * useless. It does NOT stop code running as the owner from calling `CryptUnprotectData`, which is why keys are entered only in-process (the Keys
 * screen or `asom-node --interactive`) and never arrive as socket frames. A roaming profile can carry the DPAPI master key to another machine of the
 * same account: stated limit, not a defence.
 */
class DpapiDekStore(private val file: Path, private val dpapi: DpapiPort) : DekStore {
    override val protection: String = "Windows DPAPI, this user account only (not the machine scope)"

    override fun load(): ByteArray? {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw VaultException("the data key path is not a regular file")
        val wrapped = Files.readAllBytes(file)
        val plain = try {
            dpapi.unprotect(wrapped)
        } catch (e: Exception) {
            throw VaultException("the data key does not open for this user on this machine", e)
        }
        if (plain.size != 32) {
            plain.fill(0)
            throw VaultException("the data key has the wrong length")
        }
        return plain
    }

    override fun store(dek: ByteArray) {
        require(dek.size == 32) { "the data key is 32 bytes" }
        val wrapped = dpapi.protect(dek)
        Files.createDirectories(file.toAbsolutePath().parent)
        if (Files.isSymbolicLink(file)) throw VaultException("the data key path is a symlink")
        val tmp = Files.createTempFile(file.toAbsolutePath().parent, ".dek", ".tmp")
        try {
            Files.write(tmp, wrapped)
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: IOException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
