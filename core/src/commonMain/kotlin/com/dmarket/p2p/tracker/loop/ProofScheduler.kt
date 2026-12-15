package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.notary.ProofFailure
import com.dmarket.p2p.tracker.notary.isWithdrawal
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Why a proof is wanted; one request per (deal, kind). */
enum class ProofRequestKind {
    /** The proof of a status transition the cycle read from Steam. */
    Status,

    /** The proof the backend demanded once a deal's protection hold ended (`proveAfter`). */
    HoldExpiry,
}

/** How a request the loop handed to a [ProofScheduler] stands, told through [ProofSession.onOutcome]. */
sealed interface ProofOutcome {
    /** The proof was made: the loop's own coroutine delivers it. */
    data class Proved(val submission: ProofSubmission) : ProofOutcome

    /**
     * Retries keep failing and the request is still held: the loop says so ([com.dmarket.p2p.tracker.model.LifecycleEvent.ProofFailing])
     * and does not ask again while the deal is tracked.
     */
    data object Failing : ProofOutcome

    /** The attempt ended with no proof and the request is gone: a later cycle asks again. */
    data object Failed : ProofOutcome
}

/** One proof the loop wants, as the scheduler sees it. */
interface ProofSession {
    /** Makes the proof; the scheduler calls it when it grants the request a slot. Throws when none was made. */
    suspend fun prove(): ProofSubmission

    /** The scheduler granted the request its slot and the proof is about to run: time spent waiting before is not the proof's. */
    fun onStarted() {}

    /**
     * An attempt at the proof failed and the request is held for another one: the report the proof would corroborate
     * need not wait for it any more.
     */
    fun onAttemptFailed() {}

    /** Hears how the request ended or stands; never suspends and never throws. */
    fun onOutcome(outcome: ProofOutcome)

    /**
     * Asked when the request is granted a slot, before its prover starts: why not to start it after all, or `null`. A
     * refused request ends with no proof; a withdrawal ([isWithdrawal]) is reported as no failure. Never suspends and
     * never throws.
     */
    fun refuseAtGrant(): ProofFailure? = null
}

/**
 * The loop's proof port: it hands a proof to the scheduler and returns, never awaiting it (ADR-0004). The scheduler
 * decides when a proof runs; the cycle sees the request pending and does not ask again.
 */
interface ProofScheduler {
    /**
     * Queues a proof for [dealId] and returns its place in the queue (1-based; best effort), without waiting for it.
     *
     * @param deadlineMs `TrackedDeal.deadline` in epoch milliseconds, never a tracker-side constant; `null` when the
     *   deal has none.
     */
    fun request(dealId: DealId, kind: ProofRequestKind, deadlineMs: Long?, session: ProofSession): Int

    /**
     * Drops every request for [dealId], queued or running: the deal left the loop's active tracking. A running proof is
     * stopped and a late proof is never told through [ProofSession.onOutcome].
     */
    fun cancel(dealId: DealId)

    /**
     * Drops [session]'s request of [dealId], queued or running: the loop no longer wants it. A running proof is stopped
     * and a late proof is never told through [ProofSession.onOutcome]. Returns whether the deal's other requests were
     * dropped with it.
     *
     * By default it falls back to [cancel] of the whole deal and returns `true`, for a scheduler written before this
     * method: the loop then lets go of every request of the deal and asks again, on its next pass, for those it still
     * wants. Override it to drop the one request alone and return `false`, as the pool's scheduler does.
     */
    fun withdraw(dealId: DealId, session: ProofSession): Boolean {
        cancel(dealId)
        return true
    }
}

/**
 * What a [ProofScheduler] tells the host that runs a [ProofSession]'s proof, through the coroutine context of
 * [ProofSession.prove]: which request the proof is for, and when its deal is due. A host that queues proofs reads it
 * to key and order them.
 *
 * @property kind why the proof is wanted.
 * @property deadlineMs `TrackedDeal.deadline` in epoch milliseconds; `null` when the deal has none.
 * @property onStarted the host calls it when the request is granted a slot ([ProofSession.onStarted]).
 * @property onFailing the host calls it once when retries keep failing past the deadline and the request stays held
 *   ([ProofOutcome.Failing]).
 * @property onAttemptFailed the host calls it each time an attempt fails and the request is held for another one
 *   ([ProofSession.onAttemptFailed]).
 *
 * The constructor is 2.0.0-beta's, unchanged, so every call of 2.0.0-beta still binds its lambdas as it did; a context
 * that refuses at grant is made with [refusingAtGrant].
 */
class ProofRequestContext(
    val kind: ProofRequestKind,
    val deadlineMs: Long?,
    val onStarted: () -> Unit = {},
    val onFailing: () -> Unit = {},
    val onAttemptFailed: () -> Unit = {},
) : AbstractCoroutineContextElement(Key) {
    /**
     * The host asks it as it grants the request a slot, before any prover starts: why not to start it after all
     * ([ProofSession.refuseAtGrant]), or `null`. Never refuses unless given.
     */
    var refuseAtGrant: () -> ProofFailure? = { null }
        private set

    companion object Key : CoroutineContext.Key<ProofRequestContext> {
        /** A context whose host asks [refuseAtGrant] as it grants the request a slot; the other parameters are the constructor's. */
        fun refusingAtGrant(
            kind: ProofRequestKind,
            deadlineMs: Long?,
            refuseAtGrant: () -> ProofFailure?,
            onStarted: () -> Unit = {},
            onFailing: () -> Unit = {},
            onAttemptFailed: () -> Unit = {},
        ): ProofRequestContext = ProofRequestContext(kind, deadlineMs, onStarted, onFailing, onAttemptFailed).also {
            it.refuseAtGrant = refuseAtGrant
        }
    }
}
