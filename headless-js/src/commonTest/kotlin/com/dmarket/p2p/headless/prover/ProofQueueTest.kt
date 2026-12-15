package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.tracker.notary.ProvenReadKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The deadline-ordered proof queue: grant order, idempotency, and the backlog prediction behind AC-16 / AC-20. */
class ProofQueueTest {
    private var now = 0L
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun queue(poolSize: Int = 1) = ProofQueue(poolSize = poolSize, nowMs = { now })

    private fun ProofQueue.status(account: String, deal: String, deadline: Long?) =
        enqueue(RequestKey(account, deal, ProofKind.Status, null), deadline)

    /** Finishes one proof per duration so the queue knows how long this process's proofs take. */
    private fun ProofQueue.learn(vararg durations: Long) {
        durations.forEachIndexed { i, d ->
            val deal = "seed-$i"
            status("seed", deal, null)
            markProving(RequestKey("seed", deal, ProofKind.Status, null))
            complete(RequestKey("seed", deal, ProofKind.Status, null), d)
        }
    }

    private fun ProofQueue.drain(): List<String> = buildList {
        while (true) {
            val next = nextToGrant() ?: break
            add("${next.accountLabel}/${next.dealId}")
            markProving(next.key)
            complete(next.key, 1)
        }
    }

    @Test
    fun twentyRequestsAcrossAccountsAreGrantedByDeadline() {
        val q = queue(poolSize = 4)
        // Arrival order is the reverse of deadline order, spread over 5 accounts.
        for (i in 20 downTo 1) q.status("acc-${i % 5}", "deal-$i", deadline = i * minute)
        assertEquals((1..20).map { "acc-${it % 5}/deal-$it" }, q.drain())
    }

    @Test
    fun equalDeadlinesAreGrantedByArrival() {
        val q = queue()
        q.status("a", "late", 10 * minute)
        q.status("b", "first", 5 * minute)
        q.status("c", "second", 5 * minute)
        q.status("d", "third", 5 * minute)
        assertEquals(listOf("b/first", "c/second", "d/third", "a/late"), q.drain())
    }

    @Test
    fun requestWithoutDeadlineGoesAfterEveryDatedOne() {
        val q = queue()
        q.status("a", "none-1", null)
        q.status("a", "far", 1000 * hour)
        q.status("a", "none-2", null)
        q.status("a", "near", minute)
        assertEquals(listOf("a/near", "a/far", "a/none-1", "a/none-2"), q.drain())
    }

    @Test
    fun repeatedRequestKeepsOneEntryAndReturnsItsPosition() {
        val q = queue()
        q.status("a", "d1", 5 * minute)
        val second = q.status("a", "d2", 6 * minute)
        val again = q.status("a", "d2", 6 * minute)
        assertEquals(2, second.position)
        assertEquals(2, again.position)
        assertEquals(2, q.requests().size)
    }

    @Test
    fun statusAndHoldExpiryForOneDealAreTwoEntries() {
        val q = queue()
        q.enqueue(RequestKey("a", "d1", ProofKind.Status, null), 5 * minute)
        q.enqueue(RequestKey("a", "d1", ProofKind.HoldExpiry, null), 5 * minute)
        assertEquals(2, q.requests().size)
    }

    @Test
    fun twoReadsOfOneDealAndKindAreTwoEntriesAndEachLeavesAlone() {
        val q = queue()
        val offer = RequestKey("a", "d1", ProofKind.Status, ProvenReadKind.TRADE_OFFER)
        val history = RequestKey("a", "d1", ProofKind.Status, ProvenReadKind.TRADE_STATUS)
        q.enqueue(offer, 5 * minute)
        q.enqueue(history, 5 * minute)
        assertEquals(listOf(offer, history), q.requests().map { it.key })
        q.remove(offer)
        assertEquals(listOf(history), q.requests().map { it.key })
    }

    @Test
    fun cancelAccountDropsItsQueuedEntriesOnly() {
        val q = queue()
        q.status("a", "run", 1 * minute)
        q.markProving(RequestKey("a", "run", ProofKind.Status, null))
        q.status("a", "q1", 2 * minute)
        q.status("b", "q2", 3 * minute)
        q.status("a", "q3", 4 * minute)
        val dropped = q.cancelAccount("a")
        assertEquals(setOf("q1", "q3"), dropped.map { it.dealId }.toSet())
        assertEquals(listOf("a/run", "b/q2"), q.requests().map { "${it.accountLabel}/${it.dealId}" })
    }

    @Test
    fun removeDropsOneDealsRequest() {
        val q = queue()
        q.status("a", "d1", minute)
        q.status("a", "d2", 2 * minute)
        q.remove("a", "d1")
        assertEquals(listOf("d2"), q.requests().map { it.dealId })
    }

    @Test
    fun waitingNeverExpiresARequest() {
        val q = queue()
        q.status("a", "d1", 10 * minute)
        now += 48 * hour
        val r = q.requests().single()
        assertEquals(ProofState.Queued, r.state)
        assertEquals("a/d1", q.nextToGrant()?.let { "${it.accountLabel}/${it.dealId}" })
    }

    @Test
    fun failingRequestStaysInTheQueuePastItsDeadline() {
        val q = queue()
        q.status("a", "d1", minute)
        q.markProving(RequestKey("a", "d1", ProofKind.Status, null))
        q.markFailing(RequestKey("a", "d1", ProofKind.Status, null))
        now += hour
        assertEquals(ProofState.Failing, q.requests().single().state)
    }

    @Test
    fun nothingIsPredictedBeforeAnyProofFinished() {
        val q = queue()
        val r = q.status("a", "d1", 10 * minute)
        assertNull(q.recentProofDurationMs)
        assertNull(r.predictedFinishMs)
        assertFalse(r.atRisk)
    }

    @Test
    fun predictionCountsTheRequestsAheadAndFreeSlots() {
        val q = queue(poolSize = 1)
        q.learn(10 * minute)
        q.status("a", "d1", 100 * hour)
        q.status("a", "d2", 101 * hour)
        val d3 = q.status("a", "d3", 102 * hour)
        assertEquals(3, d3.position)
        assertEquals(now + 3 * 10 * minute, d3.predictedFinishMs)

        val wide = queue(poolSize = 4)
        wide.learn(10 * minute)
        for (i in 1..5) wide.status("a", "d$i", (100 + i) * hour)
        val states = wide.requests().associateBy { it.dealId }
        assertEquals(now + 10 * minute, states.getValue("d4").predictedFinishMs)
        assertEquals(now + 20 * minute, states.getValue("d5").predictedFinishMs)
    }

    @Test
    fun sixHourWindowIsFlaggedOnlyPastDeadlineMinus15Minutes() {
        val threshold = 6 * hour - 15 * minute
        val ok = queue().apply {
            learn(threshold)
            status("a", "d", 6 * hour)
        }
        assertFalse(ok.requests().single { it.dealId == "d" }.atRisk)
        val late = queue().apply {
            learn(threshold + 1)
            status("a", "d", 6 * hour)
        }
        assertTrue(late.requests().single { it.dealId == "d" }.atRisk)
    }

    @Test
    fun twoMinuteWindowIsFlaggedOnlyPastDeadlineMinus1Minute() {
        val threshold = 2 * minute - minute
        val ok = queue().apply {
            learn(threshold)
            status("a", "d", 2 * minute)
        }
        assertFalse(ok.requests().single { it.dealId == "d" }.atRisk)
        val late = queue().apply {
            learn(threshold + 1)
            status("a", "d", 2 * minute)
        }
        assertTrue(late.requests().single { it.dealId == "d" }.atRisk)
    }

    @Test
    fun requestWithoutDeadlineIsNeverFlagged() {
        val q = queue()
        q.learn(1000 * hour)
        q.status("a", "dated", 10 * hour)
        q.status("a", "none", null)
        val none = q.requests().single { it.dealId == "none" }
        assertFalse(none.atRisk)
        assertEquals(listOf("dated", "none"), q.requests().map { it.dealId })
    }

    @Test
    fun predictionEqualToTheThresholdIsNotFlagged() {
        now = 1_000_000L
        val q = queue()
        q.learn(30 * minute)
        val r = q.status("a", "d", now + hour) // margin 15 min -> threshold now + 45 min
        assertEquals(now + 30 * minute, r.predictedFinishMs)
        assertFalse(r.atRisk)
        val tight = queue().apply {
            learn(45 * minute)
            status("a", "d", now + hour)
        }
        assertFalse(tight.requests().single { it.dealId == "d" }.atRisk)
        val over = queue().apply {
            learn(45 * minute + 1)
            status("a", "d", now + hour)
        }
        assertTrue(over.requests().single { it.dealId == "d" }.atRisk)
    }

    @Test
    fun durationRingKeepsTheLast20AndFeedsTheMedian() {
        val q = queue()
        q.learn(*LongArray(25) { (it + 1).toLong() })
        assertEquals(20, q.recentDurationsMs.size)
        assertEquals((6L..25L).toList(), q.recentDurationsMs)
        assertEquals(15L, q.recentProofDurationMs) // median of 6..25
    }

    @Test
    fun failingRequestsAreCountedAheadOfTheQueuedOnes() {
        val q = queue(poolSize = 1)
        q.learn(10 * minute)
        q.status("a", "f1", 100 * hour)
        q.status("a", "f2", 101 * hour)
        for (i in 1..3) q.status("a", "q$i", (110 + i) * hour)
        q.markFailing(RequestKey("a", "f1", ProofKind.Status, null))
        q.markFailing(RequestKey("a", "f2", ProofKind.Status, null))
        val queued = q.requests().filter { it.state == ProofState.Queued }.associateBy { it.dealId }
        // Both failing requests are granted first, so the first queued one finishes after them.
        assertEquals(now + 3 * 10 * minute, queued.getValue("q1").predictedFinishMs)
        assertEquals(now + 4 * 10 * minute, queued.getValue("q2").predictedFinishMs)
        assertEquals(now + 5 * 10 * minute, queued.getValue("q3").predictedFinishMs)
    }
}
