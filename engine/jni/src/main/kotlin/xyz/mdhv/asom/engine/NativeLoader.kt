package xyz.mdhv.asom.engine

import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** What loading produced: where the libraries live (null on Android), the manifest (null on Android) and the backend report. */
data class LoadedNative(val libDir: File?, val manifest: NativeManifest?, val backendInfo: String)

/** Everything the loader touches outside the JVM, so every decision is unit-testable without a native library. */
interface LoaderEnv {
    fun property(name: String): String?
    fun getenv(name: String): String?
    fun loadAbsolute(path: String)
    fun loadLibrary(name: String)
    fun resource(path: String): InputStream?
    fun loadBackends(dir: String?): Int
    fun backendInfo(): String
}

/** The real environment: System properties, System.load and the JNI entry points of [LlamaNative]. */
object SystemLoaderEnv : LoaderEnv {
    override fun property(name: String): String? = System.getProperty(name)
    override fun getenv(name: String): String? = System.getenv(name)
    override fun loadAbsolute(path: String) = System.load(path)
    override fun loadLibrary(name: String) = System.loadLibrary(name)
    override fun resource(path: String): InputStream? = NativeLoader::class.java.classLoader?.getResourceAsStream(path)
    override fun loadBackends(dir: String?): Int = LlamaNative.nativeLoadBackends(dir)
    override fun backendInfo(): String = LlamaNative.nativeBackendInfo()
}

/** How the libraries are found (decided before anything is loaded). */
sealed interface LoadPlan {
    /** Android: System.loadLibrary("asom_engine"), backends from [NativeLoader.backendDir]. */
    data object Android : LoadPlan

    /** `asom.engine.lib.dir` is set: verify against its native-manifest.json, load from there in loadOrder. */
    data class Directory(val dir: File) : LoadPlan

    /** Extract the classpath resources of [platform] to a per-user cache dir, then load. */
    data class Classpath(val platform: String) : LoadPlan
}

object HostPlatform {
    /** `linux`, `windows` or `macos`; null when unsupported. */
    fun os(name: String): String? {
        val n = name.lowercase()
        return when {
            n.startsWith("linux") -> "linux"
            n.startsWith("windows") -> "windows"
            n.startsWith("mac") || n.startsWith("darwin") -> "macos"
            else -> null
        }
    }

    /** `x86_64` or `aarch64`; null when unsupported. */
    fun arch(name: String): String? = when (name.lowercase()) {
        "amd64", "x86_64", "x64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> null
    }
}

/**
 * Finds, verifies and loads the native engine. Every failure is an [EngineUnavailable]; callers then use `NoopEngine`
 * and the UI says "No local engine in this build".
 *
 * Order of preference: Android mode, then `asom.engine.lib.dir`, then classpath resources
 * `xyz/mdhv/asom/engine/native/<os>-<arch>/` (every file in it).
 */
class NativeLoaderCore(
    private val env: LoaderEnv,
    private val androidMode: Boolean,
    private val backendDir: String?,
) {
    fun plan(): LoadPlan {
        if (androidMode || env.property("java.vendor")?.contains("Android", ignoreCase = true) == true) return LoadPlan.Android
        env.property(LIB_DIR_PROPERTY)?.takeIf { it.isNotBlank() }?.let { return LoadPlan.Directory(File(it)) }
        val os = HostPlatform.os(env.property("os.name").orEmpty()) ?: throw EngineUnavailable("unsupported OS '${env.property("os.name")}'")
        val arch = HostPlatform.arch(env.property("os.arch").orEmpty()) ?: throw EngineUnavailable("unsupported CPU architecture '${env.property("os.arch")}'")
        return LoadPlan.Classpath("$os-$arch")
    }

    fun load(): LoadedNative {
        try {
            val loaded = when (val p = plan()) {
                LoadPlan.Android -> loadAndroid()
                is LoadPlan.Directory -> loadDirectory(p.dir)
                is LoadPlan.Classpath -> loadDirectory(extract(p.platform))
            }
            return loaded
        } catch (e: EngineUnavailable) {
            throw e
        } catch (e: UnsatisfiedLinkError) {
            throw EngineUnavailable("native library did not load: ${e.message}", e)
        } catch (e: Exception) {
            throw EngineUnavailable("native library setup failed: ${e.message}", e)
        }
    }

    private fun loadAndroid(): LoadedNative {
        val dir = backendDir ?: throw EngineUnavailable("NativeLoader.backendDir is not set (the app sets it to applicationInfo.nativeLibraryDir)")
        env.loadLibrary("asom_engine")
        env.loadBackends(dir)
        return LoadedNative(null, null, requireCpu(env.backendInfo()))
    }

    private fun loadDirectory(dir: File): LoadedNative {
        val manifestFile = File(dir, NativeManifest.FILE_NAME)
        if (!manifestFile.isFile) throw EngineUnavailable("no ${NativeManifest.FILE_NAME} in $dir")
        val manifest = try {
            NativeManifest.parse(manifestFile.readText())
        } catch (e: Exception) {
            throw EngineUnavailable("unreadable ${NativeManifest.FILE_NAME}: ${e.message}", e)
        }
        manifest.problems().firstOrNull()?.let { throw EngineUnavailable("bad ${NativeManifest.FILE_NAME}: $it") }
        verify(dir, manifest)
        for (name in manifest.loadOrder) env.loadAbsolute(File(dir, name).absolutePath)
        env.loadBackends(dir.absolutePath)
        return LoadedNative(dir, manifest, requireCpu(env.backendInfo()))
    }

    /** Every manifest file must exist and match its sha256 (the DL CPU variants included). */
    fun verify(dir: File, manifest: NativeManifest) {
        for (f in manifest.files) {
            val file = File(dir, f.name)
            if (!file.isFile) throw EngineUnavailable("missing native file ${f.name}")
            val actual = NativeManifest.sha256(file)
            if (actual != f.sha256) throw EngineUnavailable("sha256 mismatch for native file ${f.name}")
        }
    }

    private fun requireCpu(info: String): String {
        if (!Regex("backends=([^;]*,)?CPU(,[^;]*)?(;|$)").containsMatchIn(info)) throw EngineUnavailable("no CPU backend")
        return info
    }

    // -------------------------------------------------------------- classpath extraction

    fun cacheRoot(): File {
        env.property(CACHE_DIR_PROPERTY)?.takeIf { it.isNotBlank() }?.let { return File(it) }
        val home = env.property("user.home") ?: "."
        val os = HostPlatform.os(env.property("os.name").orEmpty())
        val base = when (os) {
            "windows" -> env.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "$home/AppData/Local"
            "macos" -> "$home/Library/Caches"
            else -> env.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.cache"
        }
        return File(base, "asom/engine")
    }

    private fun extract(platform: String): File {
        val prefix = "xyz/mdhv/asom/engine/native/$platform/"
        val manifestBytes = env.resource(prefix + NativeManifest.FILE_NAME)?.use { it.readBytes() }
            ?: throw EngineUnavailable("no native engine for $platform in this build")
        val manifest = NativeManifest.parse(manifestBytes.toString(Charsets.UTF_8))
        manifest.problems().firstOrNull()?.let { throw EngineUnavailable("bad ${NativeManifest.FILE_NAME}: $it") }
        val root = cacheRoot()
        val target = File(root, manifest.cacheKey())
        if (target.isDirectory && runCatching { verify(target, manifest) }.isSuccess) return target
        // A cache directory that fails verification (truncated, poisoned) is never loaded: it is replaced.
        if (target.exists()) target.deleteRecursively()

        root.mkdirs()
        val tmp = File(root, "${manifest.cacheKey()}.tmp-${UUID.randomUUID()}")
        if (!tmp.mkdirs()) throw EngineUnavailable("cannot create cache dir $tmp")
        try {
            File(tmp, NativeManifest.FILE_NAME).writeBytes(manifestBytes)
            for (f in manifest.files) {
                val bytes = env.resource(prefix + f.name)?.use { it.readBytes() }
                    ?: throw EngineUnavailable("native resource ${f.name} missing for $platform")
                if (NativeManifest.sha256(bytes) != f.sha256) throw EngineUnavailable("sha256 mismatch for packaged ${f.name}")
                File(tmp, f.name).writeBytes(bytes)
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath())
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                // another process won the race; use its copy if it verifies
            } catch (e: java.io.IOException) {
                if (!(target.isDirectory && runCatching { verify(target, manifest) }.isSuccess)) throw e
            }
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
        if (!(target.isDirectory && runCatching { verify(target, manifest) }.isSuccess)) {
            throw EngineUnavailable("extracted native engine failed verification in $target")
        }
        return target
    }

    companion object {
        const val LIB_DIR_PROPERTY = "asom.engine.lib.dir"
        const val CACHE_DIR_PROPERTY = "asom.engine.cache.dir"
    }
}

/**
 * Process-wide loader. A native library can be loaded once per JVM, so success is sticky; a failure is not (a caller may
 * fix `asom.engine.lib.dir` and retry).
 */
object NativeLoader {
    /** Android apps set this (or rely on java.vendor containing "Android"). */
    @Volatile
    var androidMode: Boolean = false

    /** Android apps set this to `applicationInfo.nativeLibraryDir` BEFORE the first [ensureLoaded]. */
    @Volatile
    var backendDir: String? = null

    @Volatile
    private var loaded: LoadedNative? = null

    @Volatile
    var lastFailure: String? = null
        private set

    @Synchronized
    fun ensureLoaded(env: LoaderEnv = SystemLoaderEnv): LoadedNative {
        loaded?.let { return it }
        try {
            val r = NativeLoaderCore(env, androidMode, backendDir).load()
            loaded = r
            lastFailure = null
            return r
        } catch (e: EngineUnavailable) {
            lastFailure = e.reason
            throw e
        }
    }

    /** True when the native engine loads (loads it on the first call). */
    fun isAvailable(): Boolean = try {
        ensureLoaded()
        true
    } catch (e: EngineUnavailable) {
        false
    }
}
