package xyz.mdhv.asom.desktop.vault

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The vault whose data key is wrapped by the operating system (Windows DPAPI in production): table, files, refusals. The wrap itself is the platform module's test. */
class OsKeyVaultTest {
    private class MemoryDek : DekStore {
        var key: ByteArray? = null
        var failLoad = false
        override val protection = "memory (test)"
        override fun load(): ByteArray? { if (failLoad) throw VaultException("cannot open"); return key?.copyOf() }
        override fun store(dek: ByteArray) { key = dek.copyOf() }
    }

    @Test
    fun `round trip with no passphrase, names inside the ciphertext, reopen by a second instance`() {
        val dir = Files.createTempDirectory("os-vault")
        val dek = MemoryDek()
        val v = OsKeyVault(dir.resolve("keys.vault"), dek)
        assertFalse(v.needsPassphrase)
        assertFailsWith<VaultException> { v.names() }
        v.create(CharArray(0))
        v.add("anthropic", "sk-ant-0123456789".toCharArray())
        v.add("openai", "sk-oai-9876543210".toCharArray())
        assertEquals(listOf("anthropic", "openai"), v.names())
        val raw = String(Files.readAllBytes(dir.resolve("keys.vault")), Charsets.ISO_8859_1)
        assertFalse("sk-ant" in raw || "anthropic" in raw || "openai" in raw, "neither key nor name is on disk in the clear")
        val again = OsKeyVault(dir.resolve("keys.vault"), dek)
        assertTrue(again.locked)
        assertEquals("sk-oai-9876543210", String(assertNotNull(again.get("openai"))), "opens on first use, no passphrase")
        assertFalse(again.locked)
        assertTrue(again.remove("anthropic")); assertFalse(again.remove("anthropic"))
        assertEquals(listOf("openai"), OsKeyVault(dir.resolve("keys.vault"), dek).names())
        again.lock(); assertTrue(again.locked)
        assertNull(again.also { it.unlock(CharArray(0)) }.get("nothing"))
    }

    @Test
    fun `a lost data key leaves the vault closed, never empty, and a data key without a file is not overwritten`() {
        val dir = Files.createTempDirectory("os-vault2")
        val dek = MemoryDek()
        val v = OsKeyVault(dir.resolve("keys.vault"), dek)
        v.create(CharArray(0)); v.add("k", "secret-value".toCharArray())
        dek.key = null
        assertFailsWith<VaultException> { OsKeyVault(dir.resolve("keys.vault"), dek).names() }
        dek.key = ByteArray(32) { 1 } // another key: the GCM tag does not verify
        assertFailsWith<VaultException> { OsKeyVault(dir.resolve("keys.vault"), dek).names() }
        val d2 = Files.createTempDirectory("os-vault3")
        val dek2 = MemoryDek().also { it.key = ByteArray(32) }
        assertFailsWith<VaultException> { OsKeyVault(d2.resolve("keys.vault"), dek2).create(CharArray(0)) }
        assertFailsWith<VaultException> { OsKeyVault(dir.resolve("keys.vault"), MemoryDek()).create(CharArray(0)) }
    }

    @Test
    fun `symlinks and bad names are refused`() {
        val dir = Files.createTempDirectory("os-vault4")
        val target = dir.resolve("target"); Files.writeString(target, "x")
        val link = dir.resolve("keys.vault")
        val linked = runCatching { Files.createSymbolicLink(link, target) }.isSuccess
        if (linked) assertFailsWith<VaultException> { OsKeyVault(link, MemoryDek()).create(CharArray(0)) }
        val v = OsKeyVault(dir.resolve("ok.vault"), MemoryDek()); v.create(CharArray(0))
        assertFailsWith<IllegalArgumentException> { v.add("bad name", "x".toCharArray()) }
        assertFailsWith<IllegalArgumentException> { v.add("fine", CharArray(0)) }
    }
}
