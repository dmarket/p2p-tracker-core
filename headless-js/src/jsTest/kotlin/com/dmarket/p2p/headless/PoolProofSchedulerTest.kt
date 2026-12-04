package com.dmarket.p2p.headless

import com.dmarket.p2p.tracker.loop.ProofOutcome
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.loop.ProofSession
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The loop's proof port over the pool (T5): a request returns at once, and the proof is made and told off the caller. */
class PoolProofSchedulerTest {
    private class Session(private val proving: suspend () -> ProofSubmission) : ProofSession {
        val outcomes = mutableListOf<ProofOutcome>()

        override suspend fun prove(): ProofSubmission = proving()

        override fun onOutcome(outcome: ProofOutcome) {
            outcomes += outcome
        }
    }

    private val proof = ProofSubmission(DealId("d1"), "bytes")

    @Test
    fun a_request_returns_before_its_proof_is_made_and_the_proof_is_told_when_it_is() = runTest {
        val slot = CompletableDeferred<ProofSubmission>()
        val session = Session { slot.await() }
        val scheduler = PoolProofScheduler(backgroundScope, nowMs = { 0L }, queued = { 3 })

        val position = scheduler.request(DealId("d1"), ProofRequestKind.Status, deadlineMs = null, session = session)
        advanceUntilIdle()

        assertEquals(4, position, "behind the three requests already queued")
        assertTrue(session.outcomes.isEmpty(), "waiting for a slot ends nothing")
        slot.complete(proof)
        testScheduler.runCurrent()
        assertEquals(listOf<ProofOutcome>(ProofOutcome.Proved(proof)), session.outcomes)
    }

    @Test
    fun a_proof_that_failed_is_over_before_its_deadline_and_failing_after_it() = runTest {
        val before = Session { error("notary refused") }
        PoolProofScheduler(backgroundScope, nowMs = { 99L }, queued = { 0 })
            .request(DealId("d1"), ProofRequestKind.Status, deadlineMs = 100L, session = before)
        val after = Session { error("notary refused") }
        PoolProofScheduler(backgroundScope, nowMs = { 100L }, queued = { 0 })
            .request(DealId("d1"), ProofRequestKind.HoldExpiry, deadlineMs = 100L, session = after)
        testScheduler.runCurrent()

        assertEquals(listOf<ProofOutcome>(ProofOutcome.Failed), before.outcomes)
        assertEquals(listOf<ProofOutcome>(ProofOutcome.Failing), after.outcomes)
    }
}
