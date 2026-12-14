package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.credential.steam.SteamCredentialProvider
import com.dmarket.p2p.tracker.engine.FreshProofProgress
import com.dmarket.p2p.tracker.engine.ReportedStatus
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.TradeId
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.WatchTarget
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.FakeCredentialVault
import com.dmarket.p2p.tracker.support.FakeDeviceIdStore
import com.dmarket.p2p.tracker.support.FakeMarketplaceClient
import com.dmarket.p2p.tracker.support.FakeNotaryProver
import com.dmarket.p2p.tracker.support.FakeScheduler
import com.dmarket.p2p.tracker.support.FakeSteamReadClient
import com.dmarket.p2p.tracker.support.FakeSteamSessionScraper
import com.dmarket.p2p.tracker.support.fakeSteamCredential
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A freshness demand whose proof settles while a cycle is already running must not get a second MPC session: the
 * cycle's journal snapshot predates the verdict, and the live pending set no longer holds the request.
 */
class ProofDemandRaceTest {
    private class HeldScheduler : ProofScheduler {
        val sessions = mutableListOf<ProofSession>()

        override fun request(dealId: DealId, kind: ProofRequestKind, deadlineMs: Long?, session: ProofSession): Int {
            sessions += session
            return sessions.size
        }

        override fun cancel(dealId: DealId) = Unit

        override fun withdraw(dealId: DealId, session: ProofSession) = false
    }

    /** The journal as it stood when the cycle read it, with a hook that runs right after, as a verdict landing would. */
    private class SnapshotThenSettleStore(private val inner: InMemoryTrackerProgressStore) : TrackerProgressStore by inner {
        var afterSnapshot: (suspend () -> Unit)? = null

        override suspend fun loadFreshProofProgress(): Map<DealId, FreshProofProgress> {
            val stale = inner.loadFreshProofProgress()
            afterSnapshot?.let {
                afterSnapshot = null
                it()
            }
            return stale
        }
    }

    @Test
    fun a_demand_verdict_that_settles_between_the_snapshot_and_the_check_gets_no_second_proof_request() = runTest {
        val clock = FakeClock()
        val deal = TrackedDeal(
            dealId = DealId("deal-1"),
            steamOfferId = OfferId("offer-1"),
            watch = setOf(WatchTarget.GET_TRADE_STATUS),
            proofRequired = true,
            steamTradeId = TradeId("744935517744884653"),
            proveAfter = clock.now() + 1.hours,
        )
        val marketplace = FakeMarketplaceClient(heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal), ttlSeconds = 60))
        val store = SnapshotThenSettleStore(InMemoryTrackerProgressStore())
        store.recordReported(
            mapOf(DealId("deal-1") to ReportedStatus(lastOfferCode = 3, lastHistoryCode = 3, offerId = OfferId("offer-1"))),
        )
        val held = HeldScheduler()
        val loop = TradeTrackerLoop(
            config = LoopConfig("1.0.0", RuntimeSurface.WebChrome, TrackerMode.Background),
            marketplace = marketplace,
            steamReader = FakeSteamReadClient(initialOffers = mapOf(OfferId("offer-1") to 3)),
            credentials = SteamCredentialProvider(
                vault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
                scraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
                clock = clock,
            ),
            scheduler = FakeScheduler(),
            clock = clock,
            deviceId = FakeDeviceIdStore(),
            notary = FakeNotaryProver(),
            progress = store,
            proofScheduler = held,
            reportScope = backgroundScope,
        )

        loop.runOnce()
        assertEquals(1, held.sessions.size, "the first pass asks once")

        // The second pass reads the journal, and only then does the first request's verdict land.
        store.afterSnapshot = {
            val session = held.sessions.single()
            session.onStarted()
            session.onOutcome(ProofOutcome.Proved(session.prove()))
            testScheduler.runCurrent()
        }
        clock.advance(60.seconds)
        loop.forceHeartbeatNow()
        loop.runOnce()
        testScheduler.runCurrent()

        assertEquals(1, marketplace.proofsSubmitted.size, "the settled demand's proof reached the backend")
        assertEquals(1, held.sessions.size, "a demand that settled mid-pass must not be asked for again")
    }
}
