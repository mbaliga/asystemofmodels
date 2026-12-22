package xyz.mdhv.asom.models

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xyz.mdhv.asom.inference.conformance.CheckResult

/**
 * Load-and-verify runs, held outside the Models list: a lazy row that scrolls away leaves composition, and a run (and
 * its result) tied to the row's own scope and state would be cancelled and lost with it.
 */
class VerifyRuns(private val scope: CoroutineScope) {
    private val _running = MutableStateFlow<Set<String>>(emptySet())
    private val _results = MutableStateFlow<Map<String, List<CheckResult>>>(emptyMap())
    val running: StateFlow<Set<String>> = _running
    val results: StateFlow<Map<String, List<CheckResult>>> = _results
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    /** A run that threw (engine load failure, out of memory): its message, shown instead of a result; never a crash. */
    val errors: StateFlow<Map<String, String>> = _errors

    /** Starts a run for [modelId] unless one is already running; the result replaces any earlier one. */
    fun start(modelId: String, run: suspend () -> List<CheckResult>) {
        if (modelId in _running.value) return
        _running.update { it + modelId }
        scope.launch {
            try {
                _errors.update { it - modelId }
                val r = run()
                _results.update { it + (modelId to r) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _errors.update { it + (modelId to (t.message ?: t.javaClass.simpleName)) }
            } finally {
                _running.update { it - modelId }
            }
        }
    }

    fun forget(modelId: String) {
        _results.update { it - modelId }
        _errors.update { it - modelId }
    }
}
