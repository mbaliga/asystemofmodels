package xyz.mdhv.asom.desktop.vault

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopKeyVaultTest {
    private val pass = "correct horse battery staple".toCharArray()
    private val key = "sk-live-CANARY-0123456789abcdef".toCharArray()

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun `positive control the vault decrypts to the key, and the file holds neither key nor passphrase in the clear`() {
        val dir = Files.createTempDirectory("vault")
        val f = dir.resolve("keys.vault")
        val v = FileKeyVault(f)
        v.create(pass)
        v.add("openai", key)
        val raw = f.readBytes()
        assertEquals(-1, indexOf(raw, String(key).toByteArray()), "key bytes must not appear in the file")
        assertEquals(-1, indexOf(raw, String(pass).toByteArray()), "passphrase bytes must not appear in the file")
        assertEquals(-1, indexOf(raw, "openai".toByteArray()), "even names are inside the ciphertext")
        v.lock()
        assertTrue(v.locked)
        assertFailsWith<VaultException> { v.names() }
        val again = FileKeyVault(f)
        again.unlock(pass)
        assertEquals(listOf("openai"), again.names())
        assertEquals(String(key), String(again.get("openai")!!), "positive control: the vault decrypts to the key")
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)))
        }
    }

    @Test
    fun `a wrong passphrase is refused and a removed key is gone`() {
        val f = Files.createTempDirectory("vault").resolve("keys.vault")
        val v = FileKeyVault(f)
        v.create(pass)
        v.add("a", key)
        v.add("b", "other".toCharArray())
        assertTrue(v.remove("a"))
        assertFalse(v.remove("a"))
        v.lock()
        assertFailsWith<VaultException> { FileKeyVault(f).unlock("wrong".toCharArray()) }
        val w = FileKeyVault(f)
        w.unlock(pass)
        assertEquals(listOf("b"), w.names())
    }

    @Test
    fun `the vault refuses a symlink, weak iteration counts and a second create`() {
        val dir = Files.createTempDirectory("vault")
        val target = dir.resolve("target")
        Files.write(target, byteArrayOf(1))
        val link = dir.resolve("keys.vault")
        val linked = try {
            Files.createSymbolicLink(link, target)
            true
        } catch (e: UnsupportedOperationException) {
            false
        } catch (e: java.io.IOException) {
            false // unprivileged symlink creation (Windows): the refusal case cannot be set up here
        }
        if (linked) assertFailsWith<VaultException> { FileKeyVault(link).create(pass) }
        assertFailsWith<IllegalArgumentException> { FileKeyVault(dir.resolve("x"), iterations = 1000) }
        val f = dir.resolve("ok.vault")
        FileKeyVault(f).create(pass)
        assertFailsWith<VaultException> { FileKeyVault(f).create(pass) }
    }
}
