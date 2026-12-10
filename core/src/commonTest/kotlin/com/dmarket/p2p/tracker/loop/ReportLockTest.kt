package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.adapter.host.InMemoryDeviceKeyValueStore
import com.dmarket.p2p.tracker.engine.ProofIntent
import com.dmarket.p2p.tracker.engine.ReportedStatus
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusSource
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * T4 (AC-18 precondition): the report journal keys are folded by the cycle and, once proofs leave the cycle
 * (ADR-0004), by the report coroutine too. Each fold is read -> merge -> write with suspension points in
 * between, so two writers sharing no lock silently drop each other's update.
 *
 * The two writers are modelled as two store instances over one storage handed the same [ReportLock]; the
 * suspending [SlowStore] forces every interleaving point.
 */
class ReportLockTest {

    private class SlowStore(private val delegate: DeviceKeyValueStore = InMemoryDeviceKeyValueStore()) : DeviceKeyValueStore {
        override suspend fun get(key: String): String? {
            val v = delegate.get(key)
            repeat(3) { yield() }
            return v
        }

        override suspend fun set(key: String, value: String) {
            repeat(3) { yield() }
            delegate.set(key, value)
        }

        override suspend fun remove(key: String) {
            repeat(3) { yield() }
            delegate.remove(key)
        }
    }

    private val at = Instant.fromEpochMilliseconds(1_000)

    @Test
    fun two_folds_into_tracker_reported_both_survive() = runTest {
        val storage = SlowStore()
        val lock = ReportLock()
        val cycle = PersistedTrackerProgressStore(storage, lock)
        val report = PersistedTrackerProgressStore(storage, lock)

        val a = launch { cycle.recordReported(mapOf(DealId("a") to ReportedStatus(lastOfferCode = 1))) }
        val b = launch { report.recordReported(mapOf(DealId("b") to ReportedStatus(lastOfferCode = 2))) }
        a.join()
        b.join()

        assertEquals(setOf(DealId("a"), DealId("b")), PersistedTrackerProgressStore(storage).loadReported().keys)
    }

    @Test
    fun two_folds_into_tracker_accepted_proofs_both_survive() = runTest {
        val storage = SlowStore()
        val lock = ReportLock()
        val cycle = PersistedTrackerProgressStore(storage, lock)
        val report = PersistedTrackerProgressStore(storage, lock)
        val ia = ProofIntent(DealId("a"), TradeStatusSource.OFFER, 3)
        val ib = ProofIntent(DealId("b"), TradeStatusSource.OFFER, 3)

        val a = launch { cycle.recordAcceptedProof(ia, at) }
        val b = launch { report.recordAcceptedProof(ib, at) }
        a.join()
        b.join()

        assertEquals(setOf(ia, ib), PersistedTrackerProgressStore(storage).loadAcceptedProofs().keys)
    }

    @Test
    fun two_folds_into_tracker_unproven_claims_both_survive() = runTest {
        val storage = SlowStore()
        val lock = ReportLock()
        val cycle = PersistedUnprovenClaimStore(storage, reportLock = lock)
        val report = PersistedUnprovenClaimStore(storage, reportLock = lock)
        val ia = ProofIntent(DealId("a"), TradeStatusSource.OFFER, 6)
        val ib = ProofIntent(DealId("b"), TradeStatusSource.OFFER, 6)

        val a = launch { cycle.claim(ia) }
        val b = launch { report.claim(ib) }
        a.join()
        b.join()

        assertEquals(setOf(ia, ib), PersistedUnprovenClaimStore(storage).load())
    }

    @Test
    fun the_lock_admits_one_holder_at_a_time() = runTest {
        val lock = ReportLock()
        var inside = 0
        var maxInside = 0
        List(5) {
            async {
                lock.withReportLock {
                    inside++
                    maxInside = maxOf(maxInside, inside)
                    repeat(3) { yield() }
                    inside--
                }
            }
        }.awaitAll()

        assertEquals(1, maxInside)
    }

    @Test
    fun two_accounts_have_independent_locks() = runTest {
        val first = ReportLock()
        val second = ReportLock()
        val firstHeld = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            first.withReportLock {
                firstHeld.complete(Unit)
                release.await()
            }
        }
        firstHeld.await()

        // Would hang (and fail the test on timeout) if the lock were process-wide.
        val got = async { second.withReportLock { "ran" } }.await()
        assertEquals("ran", got)

        release.complete(Unit)
        holder.join()
    }
}
