package com.dmarket.p2p.tracker.loop

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialises the read-modify-write folds into the report journal keys (`tracker_reported`,
 * `tracker_accepted_proofs`, `tracker_refused_proofs`, `tracker_unproven_claims`).
 *
 * Each fold loads a key, merges its own update and writes the whole value back with a storage await in the
 * middle, so two writers sharing no lock would both read the pre-merge value and the second `set` would
 * silently drop the first one's update. Once report submission runs beside the cycle (ADR-0004), the cycle
 * and the report coroutine are two such writers.
 *
 * One instance per tracker (per account), never process-wide: one account's fold never waits on another's.
 * Hold it across the read → merge → write of **one** fold only — never across a network call or a proof.
 * It is not reentrant: a block that takes the same lock again deadlocks.
 */
class ReportLock {
    private val mutex = Mutex()

    suspend fun <T> withReportLock(block: suspend () -> T): T = mutex.withLock { block() }
}
