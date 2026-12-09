package xyz.mdhv.asom.engine

/**
 * The native engine cannot be used in this build or on this host. Callers fall back to `NoopEngine` and the UI says
 * "No local engine in this build". [reason] is a short human-readable cause (no paths of user data).
 */
class EngineUnavailable(val reason: String, cause: Throwable? = null) : RuntimeException("local engine unavailable: $reason", cause)

/** Thrown by the JNI layer when a model cannot be loaded. No half-loaded handle exists after this (OD-14). */
class EngineLoadException(message: String) : RuntimeException(message)

/** Thrown by the JNI layer for any other native failure of a call. */
class EngineNativeException(message: String) : RuntimeException(message)
