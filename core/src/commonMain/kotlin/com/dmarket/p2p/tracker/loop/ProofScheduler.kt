package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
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
 */
class ProofRequestContext(
    val kind: ProofRequestKind,
    val deadlineMs: Long?,
    val onStarted: () -> Unit = {},
    val onFailing: () -> Unit = {},
    val onAttemptFailed: () -> Unit = {},
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ProofRequestContext>
}
