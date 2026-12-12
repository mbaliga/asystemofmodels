package xyz.mdhv.asom.mesh.android

import xyz.mdhv.asom.mesh.net.ConfirmationState
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.NetworkConfirmations

/**
 * Reconfirm-on-Network-change (S3_PLAN 4.6, Android). The confirmation binds the interface AND the `Network` handle (the handle is inside the fingerprint,
 * [AndroidInterfaces.toIface]); when the OS hands out a different `Network` for the confirmed interface, [NetworkConfirmations] reports CHANGED and the core
 * listener closes itself on its next refresh. This class only READS that state and says WHY in words the UI and the local notification can show; it never
 * confirms anything. The one-tap reconfirm is `MeshNode.confirmNetwork(ifaceId)` from the Devices screen, an owner act.
 */
class NetworkChangeWatch(private val interfaces: InterfaceProvider, private val confirmations: NetworkConfirmations) {

    /** One confirmed network that needs the owner. [why] is the text of the local notification and of the Devices banner. */
    class Pending(val ifaceId: String, val state: ConfirmationState, val why: String)

    /** Confirmed networks whose state is not MATCH. Empty means every confirmed network is the same Network the owner confirmed. */
    fun pending(): List<Pending> {
        val now = interfaces.list()
        return confirmations.states(now).filter { it.value != ConfirmationState.MATCH }.map { (id, st) ->
            Pending(
                id, st,
                when (st) {
                    ConfirmationState.GONE -> "The network you confirmed ($id) is gone. Sharing with your devices is paused. Confirm the network you are on to resume."
                    else -> "You are on a different network than the one you confirmed ($id). Sharing with your devices is paused until you confirm this network again."
                },
            )
        }
    }

    val needsReconfirm: Boolean get() = pending().isNotEmpty()
}

/** What the owner has set for lending (the Lend screen). Every default is OFF. */
data class LendSettings(
    /** The master switch of the Lend screen. */
    val lending: Boolean = false,
    /** "Lend while charging": lend automatically while on the charger (needs [serveWhileLocked]). */
    val whileCharging: Boolean = false,
    /** T9: without it the leaf key demands an unlocked device, so a locked phone cannot serve. */
    val serveWhileLocked: Boolean = false,
    /** The owner read and accepted the T9 text next to the switch. */
    val acknowledgedT9: Boolean = false,
)

/** The facts the gate reads. */
data class LendInputs(
    val charging: Boolean,
    val confirmedNetwork: Boolean,
    val networkNeedsReconfirm: Boolean,
    val pairingWindowOpen: Boolean,
    val meshEnabled: Boolean,
)

sealed interface LendDecision {
    /** The mesh listener may be open, and [why] says which of the two lawful reasons applies. */
    class Open(val why: String) : LendDecision

    /** The listener must be closed. [code] is a typed word; [text] is what the owner reads. */
    class Closed(val code: String, val text: String) : LendDecision
}

/**
 * When may the phone's mesh listener be open? Only while lending or inside a pairing window, never otherwise (S3 brief C; quiescence by construction). The
 * "while charging" mode additionally needs "serve while locked" AND the owner's acknowledgement of the T9 text, because a charging phone is usually locked and
 * an unlock-bound key could not serve at all, so the switch would silently do nothing.
 */
object LendGate {
    const val T9_TEXT = "Serving while locked: while this is on, this phone's mesh key works with the screen locked, so a process that runs on this phone can use it " +
        "without you unlocking. Off (the default): the key needs the phone unlocked, so a locked phone cannot lend."

    fun decide(s: LendSettings, i: LendInputs): LendDecision {
        if (!i.meshEnabled) return LendDecision.Closed("MESH_OFF", "Use my devices is off.")
        if (!i.confirmedNetwork) return LendDecision.Closed("NO_CONFIRMED_NETWORK", "No network is confirmed yet.")
        if (i.networkNeedsReconfirm) return LendDecision.Closed("RECONFIRM_NETWORK", "The network changed. Confirm it again to continue.")
        if (i.pairingWindowOpen) return LendDecision.Open("pairing-window")
        if (!s.lending && !s.whileCharging) return LendDecision.Closed("NOT_LENDING", "Lending is off.")
        if (s.whileCharging && !s.lending) {
            if (!s.serveWhileLocked || !s.acknowledgedT9) return LendDecision.Closed("T9_NOT_ACCEPTED", "Lend while charging needs Serve while locked, with its warning accepted.")
            if (!i.charging) return LendDecision.Closed("NOT_CHARGING", "Waiting for the charger.")
        }
        return LendDecision.Open(if (s.lending) "lending" else "lending-while-charging")
    }
}
