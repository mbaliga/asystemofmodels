package xyz.mdhv.asom

/**
 * Decides whether CI-only models (the tiny `stories*` test models, no licence) may be listed. They are never offered to
 * users: only a DEBUG build run by an instrumented test passing `-e asom.ci.allowCiOnly true` lists them.
 */
object CiGate {
    const val ARGUMENT = "asom.ci.allowCiOnly"

    fun allowCiOnly(debugBuild: Boolean, argument: String?): Boolean = debugBuild && argument == "true"
}
