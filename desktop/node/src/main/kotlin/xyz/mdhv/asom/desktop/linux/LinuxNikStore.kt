package xyz.mdhv.asom.desktop.linux

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import xyz.mdhv.asom.desktop.KeyStorage
import xyz.mdhv.asom.desktop.NikStore
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.mesh.identity.FileNikStore

/**
 * The Linux node identity (S3_PLAN 4.8): the core file tier. System mode keeps it in `/var/lib/asom/identity`, user mode in
 * `$XDG_DATA_HOME/asom/identity` (both come from [NodePaths.identityDir], outside the ledger directory). The file is 0600. It is excluded from
 * backups only by documented convention (desktop/docs/LINUX.md, "Backups"): no package marks the directory, and nothing here can enforce a backup tool's rules.
 *
 * The key is created only by `nikSigner(createIfAbsent = true)`, which the mesh-enable path calls. Construction and `keyStorage` touch nothing.
 * A passphrase-wrapped key (T17(f), `asom identity wrap`) needs the passphrase to load; "serve while logged out" requires it unwrapped.
 */
class LinuxNikStore(private val paths: NodePaths) : NikStore {
    override val keyStorage: KeyStorage = KeyStorage.FILE

    private val file: Path get() = paths.identityDir.resolve("nik.p8")
    private val store: FileNikStore get() = FileNikStore(file, paths.ledgerDir)

    fun exists(): Boolean = Files.exists(file, LinkOption.NOFOLLOW_LINKS)

    override fun nikSigner(createIfAbsent: Boolean, passphrase: CharArray?): NikSigner? {
        if (!exists() && !createIfAbsent) return null
        return store.openOrCreate(passphrase, KeyStorage.FILE.wire)
    }

    /** Whether this node reports the `shared-uid` label (a user-mode node, T17(b)). Carried as the manifest device-facts label, not as a key tier. */
    fun selfReportedHostLabel(): String = paths.mode.label
}
