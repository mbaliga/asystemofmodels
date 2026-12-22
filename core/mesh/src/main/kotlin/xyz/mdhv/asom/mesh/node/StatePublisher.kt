package xyz.mdhv.asom.mesh.node

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.policy.StateBuilder
import xyz.mdhv.asom.mesh.session.LivePort

/**
 * The state publisher: it turns the platform's [SituationProbe] into the banded `asom.state/1` document the sessions serve and piggyback (`st`), and notices band
 * changes. It is the `LivePort` of the session layer. It sends nothing itself: a band change is a LOCAL event, and a peer learns of it only inside a session that
 * is already open or because that peer asks (`STATE_REQ`). That is the "banded state" the design allows to flow without a user act (state scope only).
 */
class StatePublisher(private val probe: SituationProbe, private val clock: Clock) : LivePort {
    private val seq = AtomicLong(0)
    private val listeners = CopyOnWriteArrayList<(LenderLocalView) -> Unit>()
    @Volatile private var lastBands: String? = null
    @Volatile private var sampledAt: Long = clock.nowMs()

    override fun view(): LenderLocalView = probe.view().also { sampledAt = clock.nowMs() }

    override fun nextSeq(): Long = seq.incrementAndGet()

    override fun sampledAgeMs(): Long = (clock.nowMs() - sampledAt).coerceIn(0, 60_000)

    /** The current document as JCS text, with the sequence and the sample age fixed so that only the bands can differ. */
    fun bandSignature(v: LenderLocalView = probe.view()): String = StateBuilder.jcs(StateBuilder.build(v, 1, 0))

    /** Samples the probe; true (and every listener called, once) when a band differs from the last sample. Local only. */
    fun refresh(): Boolean {
        val v = probe.view()
        sampledAt = clock.nowMs()
        val sig = bandSignature(v)
        val changed = lastBands != null && lastBands != sig
        lastBands = sig
        if (changed) listeners.forEach { runCatching { it(v) } }
        return changed
    }

    fun onBandChange(l: (LenderLocalView) -> Unit) { listeners += l }
}
