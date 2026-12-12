package xyz.mdhv.asom.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Collect a Flow into Compose state with every state write made on the main thread.
 *
 * A plain `collectAsState()` runs the collector in the composition's context, and under the Compose test frame clock
 * that context resumes the collector inline on whichever thread emitted. Room flows emit on the query executor and
 * download/verify StateFlows are set from worker threads, so the snapshot write, the recomposition and
 * `measureAndLayoutForTest` then ran on that worker while the main thread was mid-layout:
 * "IllegalArgumentException: performMeasureAndLayout called during measure layout" (OneClickE2ETest, CI run
 * 48615087738, thrown from Room's CoroutinesRoom.createFlow). Pinning the collector to Main removes the race.
 */
@Composable
fun <T> Flow<T>.collectOnMain(initial: T): State<T> = collectAsState(initial, Dispatchers.Main.immediate)

@Composable
fun <T> StateFlow<T>.collectOnMain(): State<T> = collectAsState(Dispatchers.Main.immediate)
