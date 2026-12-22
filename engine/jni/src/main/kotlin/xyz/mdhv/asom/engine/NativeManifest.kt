package xyz.mdhv.asom.engine

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One staged native file with its sha256 (lowercase hex). */
@Serializable
data class NativeFile(val name: String, val sha256: String)

/**
 * `native-manifest.json`, written by engine/tools/build_native.* next to the staged libraries:
 * `{lock commit, tree, files:[{name, sha256}], loadOrder, backendDl, cmakeOptions, compiler}`.
 * [loadOrder] is the dependency order in which every library is `System.load`ed by full path: the JDK's LoadLibrary
 * on Windows does not search the loading DLL's own directory (ggml variant DLLs are loaded by full path from
 * `asom_load_backends`, and resolve ggml-base by its already-loaded module name).
 */
@Serializable
data class NativeManifest(
    val schema: String = SCHEMA,
    val lockCommit: String,
    val lockTree: String,
    val os: String = "",
    val arch: String = "",
    val profile: String = "",
    val files: List<NativeFile>,
    val loadOrder: List<String>,
    val backendDl: Boolean,
    val cmakeOptions: List<String> = emptyList(),
    val compiler: String = "",
) {
    companion object {
        const val SCHEMA = "asom.engine-native/1"
        const val FILE_NAME = "native-manifest.json"
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): NativeManifest = json.decodeFromString(serializer(), text)

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun sha256(file: File): String = file.inputStream().use { sha256(it) }

        fun sha256(input: InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            return hex(md.digest())
        }

        private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    }

    /** Structural problems (empty string list = fine). */
    fun problems(): List<String> {
        val out = mutableListOf<String>()
        if (schema != SCHEMA) out += "unknown manifest schema '$schema'"
        if (loadOrder.isEmpty()) out += "empty loadOrder"
        val names = files.map { it.name }.toSet()
        loadOrder.filter { it !in names }.forEach { out += "loadOrder entry '$it' is not in files" }
        files.filter { it.name.contains('/') || it.name.contains('\\') || it.name.contains("..") }
            .forEach { out += "file name '${it.name}' is not a plain file name" }
        files.filter { !Regex("[0-9a-f]{64}").matches(it.sha256) }.forEach { out += "bad sha256 for '${it.name}'" }
        return out
    }

    /** A stable key for the extraction cache: the sha256 of the canonical (sorted) file list. */
    fun cacheKey(): String =
        sha256(files.sortedBy { it.name }.joinToString("\n") { "${it.name} ${it.sha256}" }.toByteArray(Charsets.UTF_8))
}
