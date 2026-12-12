package xyz.mdhv.asom.desktop.vault

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class VaultException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The desktop BYOK vault (OD-S3-2). Keys are entered only through the daemon's own tty handoff or the in-process Keys screen, never as socket
 * frames, and the vault file is written by the daemon (so it works in dedicated-user mode). Names are listable; key bytes are only ever
 * returned to the cloud executor in process, never to the control socket, a log, the ledger or a trace.
 */
interface DesktopKeyVault {
    /** True when a typed passphrase protects the vault (the Linux file vault); false when the operating system wraps the key (DPAPI on Windows). */
    val needsPassphrase: Boolean
    val locked: Boolean
    fun exists(): Boolean

    /** Creates an empty vault. [pass] is the passphrase of a passphrase vault and is ignored by one the operating system wraps. Refuses to overwrite. */
    fun create(pass: CharArray)
    fun unlock(passphrase: CharArray)
    fun lock()
    fun names(): List<String>
    fun add(name: String, key: CharArray)
    fun remove(name: String): Boolean

    /** In-process only (the CloudExecutor). Returns a copy; the caller wipes it. */
    fun get(name: String): CharArray?
}

/**
 * Linux file vault: one file, `PBKDF2WithHmacSHA256` (at least 600 000 iterations) into AES-256-GCM. The whole key table, names included, is
 * inside the ciphertext. The file is written atomically with mode 0600 and a symlink or non-regular file at the path is refused. The file
 * lives in the daemon's own data directory (system mode `/var/lib/asom`).
 */
class FileKeyVault(private val file: Path, private val iterations: Int = DEFAULT_ITERATIONS) : DesktopKeyVault {
    init {
        require(iterations >= MIN_ITERATIONS) { "PBKDF2 needs at least $MIN_ITERATIONS iterations" }
    }

    private val rnd = SecureRandom()
    private var table: LinkedHashMap<String, CharArray>? = null
    private var passphrase: CharArray? = null

    override val needsPassphrase: Boolean get() = true

    override fun exists(): Boolean = Files.exists(file, LinkOption.NOFOLLOW_LINKS)

    @get:Synchronized
    override val locked: Boolean get() = table == null

    /** Creates an empty vault with [pass]; refuses to overwrite an existing one. */
    @Synchronized
    override fun create(pass: CharArray) {
        checkPath()
        if (exists()) throw VaultException("a vault already exists")
        table = LinkedHashMap()
        passphrase = pass.copyOf()
        persist()
    }

    @Synchronized
    override fun unlock(passphrase: CharArray) {
        checkPath()
        if (!exists()) throw VaultException("no vault exists")
        val bytes = Files.readAllBytes(file)
        if (bytes.size < MAGIC.size + 4 + 16 + 12 + 16 || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw VaultException("not a vault file")
        val b = ByteBuffer.wrap(bytes).position(MAGIC.size) as ByteBuffer
        val iter = b.int
        if (iter < MIN_ITERATIONS) throw VaultException("the vault declares too few PBKDF2 iterations")
        val salt = ByteArray(16).also { b.get(it) }
        val iv = ByteArray(12).also { b.get(it) }
        val ct = ByteArray(b.remaining()).also { b.get(it) }
        val plain = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, derive(passphrase, salt, iter), GCMParameterSpec(128, iv))
            c.updateAAD(MAGIC)
            c.doFinal(ct)
        } catch (e: Exception) {
            throw VaultException("wrong passphrase or a corrupt vault", e)
        }
        table = VaultTable.decode(plain)
        plain.fill(0)
        this.passphrase = passphrase.copyOf()
    }

    @Synchronized
    override fun lock() {
        table?.values?.forEach { it.fill('\u0000') }
        table = null
        passphrase?.fill('\u0000')
        passphrase = null
    }

    @Synchronized
    override fun names(): List<String> = requireUnlocked().keys.toList()

    @Synchronized
    override fun add(name: String, key: CharArray) {
        require(NAME.matches(name)) { "key names are 1 to 64 of letters, digits, '.', '_' and '-'" }
        require(key.isNotEmpty()) { "an empty key is refused" }
        val t = requireUnlocked()
        t.put(name, key.copyOf())?.fill('\u0000')
        persist()
    }

    @Synchronized
    override fun remove(name: String): Boolean {
        val t = requireUnlocked()
        val old = t.remove(name) ?: return false
        old.fill('\u0000')
        persist()
        return true
    }

    @Synchronized
    override fun get(name: String): CharArray? = requireUnlocked()[name]?.copyOf()

    private fun requireUnlocked(): LinkedHashMap<String, CharArray> = table ?: throw VaultException("the vault is locked; run unlock")

    private fun checkPath() {
        val abs = file.toAbsolutePath()
        Files.createDirectories(abs.parent)
        if (Files.isSymbolicLink(file)) throw VaultException("the vault path is a symlink")
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw VaultException("the vault path is not a regular file")
    }

    private fun persist() {
        val pass = passphrase ?: throw VaultException("the vault is locked")
        val plain = VaultTable.encode(table!!)
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, derive(pass, salt, iterations), GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        val ct = c.doFinal(plain)
        plain.fill(0)
        val out = ByteBuffer.allocate(MAGIC.size + 4 + salt.size + iv.size + ct.size).put(MAGIC).putInt(iterations).put(salt).put(iv).put(ct).array()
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
        runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
    }

    private fun derive(pass: CharArray, salt: ByteArray, iter: Int): SecretKeySpec {
        val spec = PBEKeySpec(pass, salt, iter, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        const val MIN_ITERATIONS = 600_000
        const val DEFAULT_ITERATIONS = 600_000
        private val MAGIC = "ASOMKEY1".toByteArray(Charsets.US_ASCII)
        private val NAME = Regex("[A-Za-z0-9._-]{1,64}")
    }
}

/** The key table inside a vault's ciphertext, shared by the passphrase vault and the OS-wrapped vault. Binary, so no JSON escaping can mangle a key. */
internal object VaultTable {
    /** `count:int` then per entry `nameLen:short name keyLen:int keyUtf8`. Binary, so no JSON escaping can mangle a key. */
    fun encode(t: Map<String, CharArray>): ByteArray {
        val parts = t.map { (n, k) -> n.toByteArray(Charsets.UTF_8) to Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(k)).let { bb -> ByteArray(bb.remaining()).also { bb.get(it) } } }
        val size = 4 + parts.sumOf { 2 + it.first.size + 4 + it.second.size }
        val b = ByteBuffer.allocate(size).putInt(parts.size)
        for ((n, k) in parts) {
            b.putShort(n.size.toShort()).put(n).putInt(k.size).put(k)
            k.fill(0)
        }
        return b.array()
    }

    fun decode(bytes: ByteArray): LinkedHashMap<String, CharArray> {
        val b = ByteBuffer.wrap(bytes)
        val out = LinkedHashMap<String, CharArray>()
        try {
            repeat(b.int) {
                val n = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
                val k = ByteArray(b.int).also { b.get(it) }
                out[String(n, Charsets.UTF_8)] = String(k, Charsets.UTF_8).toCharArray()
                k.fill(0)
            }
        } catch (e: Exception) {
            throw VaultException("the vault table is corrupt", e)
        }
        return out
    }
}
