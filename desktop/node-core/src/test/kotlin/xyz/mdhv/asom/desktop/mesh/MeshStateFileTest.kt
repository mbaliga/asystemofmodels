package xyz.mdhv.asom.desktop.mesh

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The state file is written atomically and owner-only where the file system has POSIX modes; on Windows (no posix view) it is written without a mode attribute. */
class MeshStateFileTest {
    @Test
    fun `the state round-trips on any file system, and is 0600 where POSIX modes exist`() {
        val dir = Files.createTempDirectory("asom-meshstate-")
        val f = dir.resolve("sub/mesh-state.json")
        val s = MeshStateFile(f)
        s.update { it.copy(enabled = true, trace = true) }
        assertTrue(s.read().enabled)
        assertEquals(s.aliasKey().toList(), MeshStateFile(f).aliasKey().toList())
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(f))
        }
        assertEquals(listOf("mesh-state.json"), Files.list(f.parent).use { st -> st.map { it.fileName.toString() }.toList() }, "no temp file is left behind")
    }
}
