package xyz.mdhv.asom.desktop.vault

import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Where the 32-byte data key of an [OsKeyVault] lives. The platform decides how it is protected: on Windows the key is wrapped by DPAPI in the
 * owner's scope (`winplatform`, `DpapiDekStore`); a store that cannot protect it does not exist, so there is no plaintext implementation here.
 */
interface DekStore {
    /** A short, human-readable statement of how the key is protected, shown on the Keys screen. */
    val protection: String

    /** The data key, or null when none is stored. A key that exists but cannot be opened (another user, another machine) throws [VaultException]. */
    fun load(): ByteArray?

    /** Stores [dek] (32 bytes). Replaces nothing silently: the caller checks [load] first. */
    fun store(dek: ByteArray)
}

/**
 * The BYOK vault for a host whose operating system can wrap a key for the signed-in owner without a typed passphrase (Windows DPAPI, user scope;
 * OD-S3-2). One random AES-256 data key encrypts the whole table (names included) under AES-GCM; the file holds only ciphertext and the data key is
 * held by the [DekStore]. Copying the file to another account or machine yields nothing. It does NOT stop code that runs as the owner from asking
 * the operating system to unwrap the key: that is the documented limit of a same-user store, and the reason keys are only ever entered in-process.
 */
class OsKeyVault(private val file: Path, private val dekStore: DekStore) : DesktopKeyVault {
    private val rnd = SecureRandom()
    private var table: LinkedHashMap<String, CharArray>? = null
    private var dek: ByteArray? = null

    override val needsPassphrase: Boolean get() = false

    val protection: String get() = dekStore.protection

    override fun exists(): Boolean = Files.exists(file, LinkOption.NOFOLLOW_LINKS)

    @get:Synchronized
    override val locked: Boolean get() = table == null

    @Synchronized
    override fun create(pass: CharArray) {
        checkPath()
        if (exists()) throw VaultException("a vault already exists")
        if (dekStore.load() != null) throw VaultException("a data key exists without a vault file; remove it deliberately, it is not overwritten")
        val k = ByteArray(32).also(rnd::nextBytes)
        dekStore.store(k)
        dek = k
        table = LinkedHashMap()
        persist()
    }

    /** [passphrase] is ignored: the operating system unwraps the data key. */
    @Synchronized
    override fun unlock(passphrase: CharArray) {
        checkPath()
        if (!exists()) throw VaultException("no vault exists")
        val bytes = Files.readAllBytes(file)
        if (bytes.size < MAGIC.size + 12 + 16 || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw VaultException("not a vault file")
        val k = dekStore.load() ?: throw VaultException("the key that wraps this vault is gone (another account or machine, or it was removed); the vault cannot be opened")
        val b = ByteBuffer.wrap(bytes).position(MAGIC.size) as ByteBuffer
        val iv = ByteArray(12).also { b.get(it) }
        val ct = ByteArray(b.remaining()).also { b.get(it) }
        val plain = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            c.updateAAD(MAGIC)
            c.doFinal(ct)
        } catch (e: Exception) {
            k.fill(0)
            throw VaultException("the vault does not open with its key (corrupt file or a different key)", e)
        }
        table = VaultTable.decode(plain)
        plain.fill(0)
        dek?.fill(0)
        dek = k
    }

    @Synchronized
    override fun lock() {
        table?.values?.forEach { it.fill('\u0000') }
        table = null
        dek?.fill(0)
        dek = null
    }

    @Synchronized
    override fun names(): List<String> = requireOpen().keys.toList()

    @Synchronized
    override fun add(name: String, key: CharArray) {
        require(NAME.matches(name)) { "key names are 1 to 64 of letters, digits, '.', '_' and '-'" }
        require(key.isNotEmpty()) { "an empty key is refused" }
        val t = requireOpen()
        t.put(name, key.copyOf())?.fill('\u0000')
        persist()
    }

    @Synchronized
    override fun remove(name: String): Boolean {
        val t = requireOpen()
        val old = t.remove(name) ?: return false
        old.fill('\u0000')
        persist()
        return true
    }

    @Synchronized
    override fun get(name: String): CharArray? = requireOpen()[name]?.copyOf()

    /** Opens on first use: nothing is typed, so there is nothing to wait for. A missing vault is still an error, not an implicit create. */
    private fun requireOpen(): LinkedHashMap<String, CharArray> {
        if (table == null && exists()) unlock(CharArray(0))
        return table ?: throw VaultException("no vault exists; add a key to create it")
    }

    private fun checkPath() {
        val abs = file.toAbsolutePath()
        Files.createDirectories(abs.parent)
        if (Files.isSymbolicLink(file)) throw VaultException("the vault path is a symlink")
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw VaultException("the vault path is not a regular file")
    }

    private fun persist() {
        val k = dek ?: throw VaultException("the vault is locked")
        val plain = VaultTable.encode(table!!)
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        val ct = c.doFinal(plain)
        plain.fill(0)
        val out = ByteBuffer.allocate(MAGIC.size + iv.size + ct.size).put(MAGIC).put(iv).put(ct).array()
        val tmp = Files.createTempFile(file.toAbsolutePath().parent, ".vault", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            Files.write(tmp, out)
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        private val MAGIC = "ASOMKEYO".toByteArray(Charsets.US_ASCII)
        private val NAME = Regex("[A-Za-z0-9._-]{1,64}")
    }
}
