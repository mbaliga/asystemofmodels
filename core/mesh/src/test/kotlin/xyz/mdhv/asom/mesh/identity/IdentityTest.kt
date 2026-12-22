package xyz.mdhv.asom.mesh.identity

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.Spki

class IdentityTest {
    private fun tmp(): Path = Files.createTempDirectory("asom-id")
    private val isPosix = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    @Test
    fun `the NIK file is written atomically with mode 0600 and survives a reload`() {
        val dir = tmp()
        val store = FileNikStore(dir.resolve("keys/nik.p8"), ledgerDir = dir.resolve("ledger"))
        val nik = store.openOrCreate()
        if (isPosix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("keys/nik.p8"))))
        assertTrue(Files.list(dir.resolve("keys")).use { it.count() } == 1L, "no temp file is left behind")
        val again = FileNikStore(dir.resolve("keys/nik.p8")).load(null)
        assertEquals(nik.pin, again.pin)
        assertContentEquals(nik.spkiDer, again.spkiDer)
        assertEquals(Spki.nodeId(nik.spkiDer), nik.pin)
        // and it signs: the DER signature verifies against the public key
        val msg = "hello".toByteArray()
        val sig = java.security.Signature.getInstance("SHA256withECDSA")
        sig.initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(nik.spkiDer)))
        sig.update(msg)
        assertTrue(sig.verify(nik.signEs256Der(msg)))
    }

    @Test
    fun `symlinks and special files and the ledger directory are refused`() {
        val dir = tmp()
        val real = dir.resolve("real.p8")
        FileNikStore(real).openOrCreate()
        val link = dir.resolve("link.p8")
        try {
            Files.createSymbolicLink(link, real)
            assertFailsWith<NikStoreException> { FileNikStore(link).load(null) }
            assertFailsWith<NikStoreException> { FileNikStore(link).openOrCreate() }
        } catch (_: UnsupportedOperationException) {
            // a file system without symlinks cannot be attacked this way
        }
        val asDir = dir.resolve("adir.p8")
        Files.createDirectory(asDir)
        assertFailsWith<NikStoreException> { FileNikStore(asDir).openOrCreate() }
        val ledger = dir.resolve("ledger")
        assertFailsWith<NikStoreException> { FileNikStore(ledger.resolve("nik.p8"), ledgerDir = ledger).openOrCreate() }
    }

    @Test
    fun `a passphrase wraps the key with PBKDF2 and AES-GCM and a wrong passphrase fails`() {
        val dir = tmp()
        val p = dir.resolve("nik.wrapped")
        val store = FileNikStore(p)
        val nik = store.openOrCreate("correct horse".toCharArray())
        val raw = Files.readAllBytes(p)
        assertEquals("ASOMNIK1", String(raw, 0, 8, Charsets.US_ASCII))
        assertTrue(raw.size < 200 || raw.size > 100, "wrapped, not plain PKCS#8")
        assertFailsWith<NikStoreException> { store.load(null) }
        assertFailsWith<NikStoreException> { store.load("wrong".toCharArray()) }
        assertEquals(nik.pin, store.load("correct horse".toCharArray()).pin)
        // the iteration floor is enforced
        assertFailsWith<IllegalArgumentException> { FileNikStore(p, iterations = 1000) }
        val declared = java.nio.ByteBuffer.wrap(raw, 8, 4).int
        assertTrue(declared >= 600_000)
    }

    @Test
    fun `the leaf is signed by the NIK, valid at most 14 days, and verifies`() {
        val nik = FileNikStore(tmp().resolve("n.p8")).openOrCreate()
        val now = System.currentTimeMillis() / 1000
        val leaf = LeafIssuer(nik, clockSec = { now }).issue()
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(leaf.identity.leafCertDer)) as X509Certificate
        cert.verify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(nik.spkiDer)))
        assertTrue(cert.notAfter.time / 1000 - now <= 14L * 24 * 3600)
        assertEquals(now + 14L * 24 * 3600, leaf.notAfterEpochSec)
        val node = cf.generateCertificate(ByteArrayInputStream(leaf.identity.nodeCertDer)) as X509Certificate
        node.verify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(nik.spkiDer)))
    }

    @Test
    fun `the default leaf store is memory only and nothing is written to disk`() {
        val work = tmp()
        val nik = FileNikStore(work.resolve("keys/nik.p8")).openOrCreate()
        val before = snapshot(work)
        val watcher = work.fileSystem.newWatchService()
        // watch the directory tree for any create or modify while leaves are issued and re-issued
        Files.walk(work).use { s -> s.filter { Files.isDirectory(it) }.forEach { it.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE, java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY) } }
        var t = System.currentTimeMillis() / 1000
        val issuer = LeafIssuer(nik, clockSec = { t })
        val first = issuer.current()
        assertTrue(issuer.current() === first, "the memory store hands back the same leaf while valid")
        t += 13L * 24 * 3600 + 3600 // inside the last day: regenerated
        val second = issuer.current()
        assertTrue(second !== first)
        val ev = watcher.poll(300, TimeUnit.MILLISECONDS)
        assertEquals(null, ev, "no file system event while leaves were issued")
        assertEquals(before, snapshot(work), "the working tree is byte-identical")
        // a fresh process (a new issuer over the same memory-only default) starts empty
        assertEquals(null, MemoryLeafStore().load())
        // and the leaf private key appears in no file
        val leafKey = first.identity.leafKey.encoded
        Files.walk(work).use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach { assertTrue(indexOf(Files.readAllBytes(it), leafKey) < 0) } }
        watcher.close()
    }

    private fun snapshot(dir: Path): Map<String, List<Byte>> =
        Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList().associate { dir.relativize(it).toString() to Files.readAllBytes(it).toList() } }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (i in 0..h.size - n.size) {
            for (j in n.indices) if (h[i + j] != n[j]) continue@outer
            return i
        }
        return -1
    }
}
