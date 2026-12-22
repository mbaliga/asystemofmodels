package xyz.mdhv.asom.mesh.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** S3_PLAN 4.2: a lender replies PEER_BUSY (with its estStartMs, for its own row) when estStart > min(the offer's deadline, lenderAdmitMaxWaitMs). */
class LenderAdmissionTest {
    private val interactive = OfferView("AAAAAAAAAAAAAAAAAAAAAA", "qwen3-8b", "chat", 1_200, 512, 60_000, true)
    private val batch = interactive.copy(deadlineMs = 600_000)
    private val fine = LenderSituation(
        PeerStatus.PAIRED, inferScopeGranted = true, attemptSeenWithin24h = false, modelAllowedAndLoadable = true, limits = LenderLimits(), servingConditionsOk = true,
        presenceActive = false, presenceHoldRemainingMs = 0, predictedThermalHold = false, estStartMs = 0, inflight = 0, requestsThisMinute = 0,
    )

    private fun decide(o: OfferView, est: Long, wait: Long) = LenderDecisionTable.decide(o, fine.copy(estStartMs = est, admitMaxWaitMs = wait))

    @Test
    fun `the class of an offer is read from its deadline`() {
        assertEquals(15_000L, LenderAdmission.maxWaitMs(60_000))
        assertEquals(15_000L, LenderAdmission.maxWaitMs(1_000))
        assertEquals(120_000L, LenderAdmission.maxWaitMs(60_001))
        assertEquals(120_000L, LenderAdmission.maxWaitMs(600_000))
        assertEquals(7L, LenderAdmission.maxWaitMs(60_000, interactive = 7, batch = 9))
    }

    @Test
    fun `an interactive offer is busy past 15 s, a batch offer past 120 s, and the offer's own deadline still wins when it is shorter`() {
        val wi = LenderAdmission.maxWaitMs(interactive.deadlineMs)
        assertEquals("8", decide(interactive, 15_000, wi).row)
        decide(interactive, 15_001, wi).let {
            assertEquals("6b", it.row)
            assertEquals(LenderReply.Decline(DeclineCode.PEER_BUSY, 5_000), it.reply)
            assertEquals(15_001L, it.estStartMs, "the estimate that made it busy is kept for the lender's own row")
        }
        val wb = LenderAdmission.maxWaitMs(batch.deadlineMs)
        assertEquals("8", decide(batch, 120_000, wb).row)
        assertEquals("6b", decide(batch, 120_001, wb).row)
        val short = interactive.copy(deadlineMs = 10_000)
        assertEquals("8", decide(short, 10_000, LenderAdmission.maxWaitMs(10_000)).row)
        assertEquals("6b", decide(short, 10_001, LenderAdmission.maxWaitMs(10_000)).row, "min(deadline 10 s, 15 s) = 10 s")
    }

    @Test
    fun `with no admission bound the lab behaviour is unchanged and no estStart is carried`() {
        val d = LenderDecisionTable.decide(interactive, fine.copy(estStartMs = 60_000))
        assertEquals("8", d.row)
        assertNull(d.estStartMs)
        assertEquals("6b", LenderDecisionTable.decide(interactive, fine.copy(estStartMs = 60_001)).row)
    }
}
