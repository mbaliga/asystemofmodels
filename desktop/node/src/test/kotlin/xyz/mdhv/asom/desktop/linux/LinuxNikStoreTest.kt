package xyz.mdhv.asom.desktop.linux

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.KeyStorage
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.mesh.identity.LeafIssuer
import xyz.mdhv.asom.mesh.identity.NikStoreException

class LinuxNikStoreTest {
    private fun paths(mode: HostMode = HostMode.USER): NodePaths {
        val base = Files.createTempDirectory("nik")
        return NodePaths(mode, base.resolve("state"), base.resolve("data"), base.resolve("state/ledger"), base.resolve("data/identity"), base.resolve("run"), base.resolve("run/ctl.sock"))
    }

    @Test
    fun `nothing is created until the first mesh enable and then the file is 0600`() {
        val p = paths()
        val s = LinuxNikStore(p)
        assertEquals(KeyStorage.FILE, s.keyStorage)
        assertNull(s.nikSigner(createIfAbsent = false))
        assertTrue(!p.identityDir.exists(), "no identity directory was made by looking")
        val nik = assertNotNull(s.nikSigner(createIfAbsent = true))
        assertEquals("file", nik.keyStorage)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p.identityDir.resolve("nik.p8"))))
        assertEquals(nik.pin, s.nikSigner(createIfAbsent = false)!!.pin, "the same identity is read back")
    }

    @Test
    fun `a wrapped NIK needs its passphrase and the identity must not sit in the ledger directory`() {
        val p = paths()
        val s = LinuxNikStore(p)
        val pin = s.nikSigner(true, "pw-pw-pw".toCharArray())!!.pin
        assertFailsWith<NikStoreException> { s.nikSigner(false, null) }
        assertFailsWith<NikStoreException> { s.nikSigner(false, "wrong".toCharArray()) }
        assertEquals(pin, s.nikSigner(false, "pw-pw-pw".toCharArray())!!.pin)
        val bad = p.copy(identityDir = p.ledgerDir.resolve("identity"))
        assertFailsWith<NikStoreException> { LinuxNikStore(bad).nikSigner(true) }
    }

    @Test
    fun `the TLS leaf key never reaches a file after the leaf is issued`() {
        val p = paths()
        val nik = LinuxNikStore(p).nikSigner(true)!!
        val leaf = LeafIssuer(nik).current()
        val keyBytes = leaf.identity.leafKey.encoded
        val all = listOf(p.stateDir, p.dataDir, p.identityDir, p.runtimeDir).filter { Files.exists(it) }
        for (root in all) {
            Files.walk(root).use { w ->
                w.filter { Files.isRegularFile(it) }.forEach { f: Path ->
                    val b = f.readBytes()
                    assertTrue(indexOf(b, keyBytes) < 0, "leaf key found in $f")
                    assertTrue(f.fileName.toString() == "nik.p8", "unexpected file ${f.fileName}: only the NIK may exist")
                }
            }
        }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
