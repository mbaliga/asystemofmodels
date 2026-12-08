package xyz.mdhv.asom.desktop.ui

import java.io.File
import java.security.MessageDigest

internal object Support {
    val moduleDir: File = File(System.getProperty("asom.moduleDir") ?: error("asom.moduleDir not set"))
    val mainSrc: File = File(moduleDir, "src/main")

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun kotlinMainFiles(): List<File> = mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Files under the vendored Hyle packages: tokens, Argb. */
    fun isVendored(f: File): Boolean = f.invariantSeparatorsPath.contains("/com/asystemofcells/hyle/")
}
