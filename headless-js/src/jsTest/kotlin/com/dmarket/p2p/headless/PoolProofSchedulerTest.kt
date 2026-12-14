package com.dmarket.p2p.headless

import com.dmarket.p2p.tracker.loop.ProofOutcome
import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.loop.ProofSession
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.notary.PROOF_WITHDRAWN_REASON
import com.dmarket.p2p.tracker.notary.ProofFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The loop's proof port over the pool (T5): a request returns at once, and the proof is made and told off the caller. */
class PoolProofSchedulerTest {
    private class Session(private val refusal: ProofFailure? = null, private val proving: suspend () -> ProofSubmission) : ProofSession {
        val outcomes = mutableListOf<ProofOutcome>()

        override suspend fun prove(): ProofSubmission = proving()

        override fun refuseAtGrant(): ProofFailure? = refusal

        override fun onOutcome(outcome: ProofOutcome) {
            outcomes += outcome
        }
    }

    private val proof = ProofSubmission(DealId("d1"), "bytes")

    @Test
    fun a_request_returns_before_its_proof_is_made_and_the_proof_is_told_when_it_is() = runTest {
        val slot = CompletableDeferred<ProofSubmission>()
        val session = Session { slot.await() }
        val scheduler = PoolProofScheduler(backgroundScope, queued = { 3 })

        val position = scheduler.request(DealId("d1"), ProofRequestKind.Status, deadlineMs = null, session = session)
        advanceUntilIdle()

        assertEquals(4, position, "behind the three requests already queued")
        assertTrue(session.outcomes.isEmpty(), "waiting for a slot ends nothing")
        slot.complete(proof)
        testScheduler.runCurrent()
        assertEquals(listOf<ProofOutcome>(ProofOutcome.Proved(proof)), session.outcomes)
    }

    @Test
    fun a_proof_that_failed_ends_the_request_whatever_its_deadline() = runTest {
        val before = Session { error("notary refused") }
        PoolProofScheduler(backgroundScope, queued = { 0 })
            .request(DealId("d1"), ProofRequestKind.Status, deadlineMs = 100L, session = before)
        val after = Session { error("notary refused") }
        PoolProofScheduler(backgroundScope, queued = { 0 })
            .request(DealId("d1"), ProofRequestKind.HoldExpiry, deadlineMs = 100L, session = after)
        testScheduler.runCurrent()

        assertEquals(listOf<ProofOutcome>(ProofOutcome.Failed), before.outcomes)
        assertEquals(listOf<ProofOutcome>(ProofOutcome.Failed), after.outcomes)
    }

    @Test
    fun a_withdrawn_request_stops_alone_and_its_siblings_of_the_deal_go_on() = runTest {
        val first = CompletableDeferred<ProofSubmission>()
        val second = CompletableDeferred<ProofSubmission>()
        val withdrawn = Session { first.await() }
        val sibling = Session { second.await() }
        val scheduler = PoolProofScheduler(backgroundScope, queued = { 0 })
        scheduler.request(DealId("d1"), ProofRequestKind.Status, deadlineMs = null, session = withdrawn)
        scheduler.request(DealId("d1"), ProofRequestKind.HoldExpiry, deadlineMs = null, session = sibling)
        testScheduler.runCurrent()

        scheduler.withdraw(DealId("d1"), withdrawn)
        first.complete(proof)
        second.complete(proof)
        testScheduler.runCurrent()

        assertTrue(withdrawn.outcomes.isEmpty(), "a withdrawn request is never told")
        assertEquals(listOf<ProofOutcome>(ProofOutcome.Proved(proof)), sibling.outcomes, "the deal's other request is not touched")
    }

    @Test
    fun the_host_that_grants_the_slot_asks_the_session_through_the_request_context() = runTest {
        val asked = CompletableDeferred<ProofFailure?>()
        val withdrawn = ProofFailure.NotStarted(PROOF_WITHDRAWN_REASON)
        val session = Session(refusal = withdrawn) {
            asked.complete(currentCoroutineContext()[ProofRequestContext]?.refuseAtGrant?.invoke())
            proof
        }
        PoolProofScheduler(backgroundScope, queued = {
            0
        }).request(DealId("d1"), ProofRequestKind.Status, deadlineMs = null, session = session)
        testScheduler.runCurrent()

        assertEquals(withdrawn, asked.await())
    }
}
