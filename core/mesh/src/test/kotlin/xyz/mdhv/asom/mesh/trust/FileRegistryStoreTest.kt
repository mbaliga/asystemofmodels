package xyz.mdhv.asom.mesh.trust

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.mesh.policy.PeerStatus

class FileRegistryStoreTest {
    private fun pin(): Pin = (Pin.fromSpki(Es256.generate().spki, productionKeys = true) as PinImport.Ok).pin

    private fun row(p: Pin, status: Int = 1) = StoredRow(
        p, "Surface", "windows", "own", status, "[\"infer\",\"state\"]", 1, "D2", byteArrayOf(1, 2, 3), true, "paired", 1_700_000_000_000,
    )

    @Test
    fun `rows and endpoints round trip through the file, which is 0600 and has no temp leftovers`() {
        val dir = Files.createTempDirectory("reg")
        val f = dir.resolve("state/peers.json")
        val s = FileRegistryStore(f)
        val p = pin()
        assertTrue(s.read(p) is StoreRead.Absent)
        assertTrue(s.write(row(p)))
        val back = (FileRegistryStore(f).read(p) as StoreRead.Present).row
        assertEquals("Surface", back.label)
        assertEquals("[\"infer\",\"state\"]", back.inboundScopesJson)
        assertContentEquals(byteArrayOf(1, 2, 3), back.pairTranscript)
        assertTrue(back.confirmedByPeer)
        val eps = listOf(
            StoredEndpoint("192.168.1.20", 11436, "lan", StoredEndpointSource.QR, 5), StoredEndpoint("10.0.0.2", 11500, "lan", StoredEndpointSource.LAST_KNOWN, null),
            StoredEndpoint("fd7a::1", 11436, "overlay", StoredEndpointSource.HELLO, 9), StoredEndpoint("192.168.1.9", 11436, "lan", StoredEndpointSource.USER, null),
        )
        assertTrue(s.setEndpoints(p, eps))
        assertEquals(eps, FileRegistryStore(f).endpoints(p))
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)))
        }
        assertEquals(1L, Files.list(f.parent).use { it.count() })
        assertTrue(s.delete(p))
        assertTrue(s.read(p) is StoreRead.Absent)
        assertTrue(s.endpoints(p).isEmpty())
    }

    @Test
    fun `a corrupt file is Unreadable and never absent, and writes fail closed`() {
        val dir = Files.createTempDirectory("reg")
        val f = dir.resolve("peers.json")
        val s = FileRegistryStore(f)
        val p = pin()
        s.write(row(p))
        Files.writeString(f, "{ this is not json")
        assertTrue(s.read(p) is StoreRead.Unreadable)
        assertFalse(s.write(row(p)), "a write over an unreadable file must not silently replace it")
        Files.writeString(f, "{\"endpoints\":{},\"rows\":[{\"pin\":\"x\"}],\"v\":1}")
        assertTrue(s.read(p) is StoreRead.Unreadable)
    }

    @Test
    fun `a symlink or a directory in place of the file is refused`() {
        val dir = Files.createTempDirectory("reg")
        val real = dir.resolve("real.json")
        FileRegistryStore(real).write(row(pin()))
        val link = dir.resolve("link.json")
        try {
            Files.createSymbolicLink(link, real)
            val s = FileRegistryStore(link)
            assertTrue(s.read(pin()) is StoreRead.Unreadable)
            assertFalse(s.write(row(pin())))
        } catch (_: UnsupportedOperationException) {
            // no symlinks on this file system
        }
        val asDir = dir.resolve("d.json")
        Files.createDirectory(asDir)
        assertTrue(FileRegistryStore(asDir).read(pin()) is StoreRead.Unreadable)
        assertNull(null)
    }

    @Test
    fun `the registry on a file store revokes a corrupt row and the revocation survives a reload`() {
        val dir = Files.createTempDirectory("reg")
        val f = dir.resolve("peers.json")
        val store = FileRegistryStore(f)
        val p = pin()
        store.write(row(p, status = 99)) // an unknown status column value is corrupt
        val reg = PeerRegistry(store)
        assertTrue(reg.statusLookup(p) is StatusLookup.Corrupt)
        assertTrue(reg.revokeCorrupt(p, 1L) is RegistryResult.Changed)
        val reloaded = PeerRegistry(FileRegistryStore(f))
        assertEquals(PeerStatus.REVOKED, (reloaded.statusLookup(p) as StatusLookup.Known).status)
    }
}
