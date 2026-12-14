package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.tracker.notary.ProvenReadKind

/** Why a proof is wanted; part of the idempotency key. [HoldExpiry]'s deadline is the end of the backend's release grace. */
enum class ProofKind { Status, HoldExpiry }

enum class ProofState { Queued, Proving, Failing }

/**
 * A request's identity: one per (account, deal, [kind], [read]). [read] is the Steam read the proof is of, its axis: two
 * proofs of one deal and kind on different axes are two requests. `null` when the read is not one this build knows.
 */
data class RequestKey(val accountLabel: String, val dealId: String, val kind: ProofKind, val read: ProvenReadKind?)

/** One request as the queue sees it at the moment of the call. */
data class ProofRequest(
    val accountLabel: String,
    val dealId: String,
    val kind: ProofKind,
    val state: ProofState,
    /** `TrackedDeal.deadline`; `null` when the deal has none: ordered last, never [atRisk]. */
    val deadlineMs: Long?,
    /** 1-based place while [ProofState.Queued], else `null`. */
    val position: Int?,
    /** From the requests ahead and the recent proof durations; `null` while queued with no duration known, or not queued. */
    val predictedFinishMs: Long?,
    /** `predictedFinishMs > deadlineMs - min(15 min, (deadlineMs - sinceMs) / 2)`; `false` without a deadline. */
    val atRisk: Boolean,
    /** When the request entered the queue. */
    val sinceMs: Long,
    /** The Steam read the proof is of: its axis, part of its identity ([RequestKey]). */
    val read: ProvenReadKind?,
) {
    val key: RequestKey get() = RequestKey(accountLabel, dealId, kind, read)
}

/**
 * The in-memory queue the prover pool grants slots from: earliest deadline first, ties by arrival, requests without a
 * deadline last, one request per [RequestKey]. Waiting never expires, fails or removes a request; nothing is
 * persisted. Not thread-safe; the host serialises access.
 */
class ProofQueue(private val poolSize: Int, private val nowMs: () -> Long) {
    private class Entry(
        val key: RequestKey,
        val deadlineMs: Long?,
        val sinceMs: Long,
        val arrival: Long,
        var state: ProofState = ProofState.Queued,
    ) {
        val accountLabel: String get() = key.accountLabel
        val dealId: String get() = key.dealId
    }

    private val entries = mutableListOf<Entry>()
    private val durations = ArrayDeque<Long>()
    private var arrivals = 0L

    init {
        require(poolSize > 0) { "poolSize must be positive, was $poolSize" }
    }

    /** The last [MAX_DURATIONS] proof durations, oldest first. */
    val recentDurationsMs: List<Long> get() = durations.toList()

    /** Median of [recentDurationsMs] (the two middle values averaged, integer division, when even); `null` when empty. */
    val recentProofDurationMs: Long?
        get() {
            if (durations.isEmpty()) return null
            val sorted = durations.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
        }

    /** Adds the request, or answers with the existing one for the same [key]. */
    fun enqueue(key: RequestKey, deadlineMs: Long?): ProofRequest {
        val entry = find(key) ?: Entry(key, deadlineMs, nowMs(), arrivals++).also { entries += it }
        return snapshot(entry)
    }

    /** The request a free slot goes to next, without removing it: a failing one is retried like a queued one. */
    fun nextToGrant(): ProofRequest? = grantable().firstOrNull()?.let(::snapshot)

    /** [nextToGrant] among the accounts [skip] does not hold back. */
    fun nextToGrant(skip: (accountLabel: String) -> Boolean): ProofRequest? =
        grantable().firstOrNull { !skip(it.accountLabel) }?.let(::snapshot)

    private fun snapshot(entry: Entry) = requests().first { it.key == entry.key }

    fun markProving(key: RequestKey) {
        find(key)?.state = ProofState.Proving
    }

    fun markFailing(key: RequestKey) {
        find(key)?.state = ProofState.Failing
    }

    /** Removes the finished request and records how long its proof took. */
    fun complete(key: RequestKey, durationMs: Long) {
        val entry = find(key) ?: return
        entries -= entry
        durations.addLast(durationMs)
        while (durations.size > MAX_DURATIONS) durations.removeFirst()
    }

    /** Drops the account's queued requests and returns them; a proving or failing one is the host's to stop. */
    fun cancelAccount(accountLabel: String): List<ProofRequest> {
        val dropped = requests().filter { it.accountLabel == accountLabel && it.state == ProofState.Queued }
        entries.removeAll { it.accountLabel == accountLabel && it.state == ProofState.Queued }
        return dropped
    }

    /** Drops the one request of [key]. */
    fun remove(key: RequestKey) {
        entries.removeAll { it.key == key }
    }

    /** Drops the deal's requests, whatever their kind or state (the deal left active tracking). */
    fun remove(accountLabel: String, dealId: String) {
        entries.removeAll { it.accountLabel == accountLabel && it.dealId == dealId }
    }

    /** Running and failing requests, then the queued ones in grant order. */
    fun requests(): List<ProofRequest> {
        // A failing request is granted before any queued one (its deadline has passed), so it is ahead like a running one.
        val ahead = entries.count { it.state != ProofState.Queued }
        val held = entries.filter { it.state != ProofState.Queued }.sortedBy { it.arrival }
        val queued = queuedInGrantOrder()
        val now = nowMs()
        val median = recentProofDurationMs
        return held.map { it.toRequest(null, null, false) } + queued.mapIndexed { index, entry ->
            val position = index + 1
            val predicted = median?.let { now + ((ahead + position - 1) / poolSize + 1) * it }
            entry.toRequest(position, predicted, atRisk(entry, predicted))
        }
    }

    private fun find(key: RequestKey) = entries.firstOrNull { it.key == key }

    private fun queuedInGrantOrder() = inGrantOrder(entries.filter { it.state == ProofState.Queued })

    private fun grantable() = inGrantOrder(entries.filter { it.state != ProofState.Proving })

    private fun inGrantOrder(list: List<Entry>) =
        list.sortedWith(compareBy<Entry> { it.deadlineMs == null }.thenBy { it.deadlineMs ?: 0L }.thenBy { it.arrival })

    private fun atRisk(entry: Entry, predictedFinishMs: Long?): Boolean {
        val deadline = entry.deadlineMs ?: return false
        val predicted = predictedFinishMs ?: return false
        return predicted > deadline - minOf(MAX_MARGIN_MS, (deadline - entry.sinceMs) / 2)
    }

    private fun Entry.toRequest(position: Int?, predictedFinishMs: Long?, atRisk: Boolean) =
        ProofRequest(key.accountLabel, key.dealId, key.kind, state, deadlineMs, position, predictedFinishMs, atRisk, sinceMs, key.read)

    private companion object {
        const val MAX_DURATIONS = 20
        const val MAX_MARGIN_MS = 15 * 60_000L
    }
}
