package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.steam.SteamCredentialProvider
import com.dmarket.p2p.tracker.engine.ReportedStatus
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DirectiveId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.marketplace.Directive
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAction
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.WatchTarget
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.FakeCredentialVault
import com.dmarket.p2p.tracker.support.FakeDeviceIdStore
import com.dmarket.p2p.tracker.support.FakeMarketplaceClient
import com.dmarket.p2p.tracker.support.FakeScheduler
import com.dmarket.p2p.tracker.support.FakeSteamReadClient
import com.dmarket.p2p.tracker.support.FakeSteamSessionScraper
import com.dmarket.p2p.tracker.support.fakeSteamCredential
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * `tracker_reported` and `tracker_handled_directives` are journals of the deals the backend still tracks: a cycle
 * drops what belongs to a deal that left the tracked set and keeps what belongs to a deal still tracked (AC-21's
 * memory-growth companion, spec section 8).
 */
class TrackerJournalPruningTest {
    private fun deal(id: String) = TrackedDeal(DealId(id), watch = setOf(WatchTarget.GET_TRADE_OFFER), proofRequired = false)

    private fun loop(progress: TrackerProgressStore, tracking: List<TrackedDeal>): TradeTrackerLoop {
        val clock = FakeClock()
        return TradeTrackerLoop(
            config = LoopConfig("1.0.0", RuntimeSurface.Headless, TrackerMode.Background, TrackerConfig.defaults()),
            marketplace = FakeMarketplaceClient(heartbeatResponse = HeartbeatResponse(activeTracking = tracking, ttlSeconds = 60)),
            steamReader = FakeSteamReadClient(),
            credentials = SteamCredentialProvider(
                vault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
                scraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
                clock = clock,
            ),
            scheduler = FakeScheduler(),
            clock = clock,
            deviceId = FakeDeviceIdStore(),
            progress = progress,
            directivesEnabled = true,
        )
    }

    @Test
    fun deals_that_left_the_tracked_set_leave_the_reported_journal_and_a_tracked_deal_keeps_its_entry() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordReported(
            mapOf(
                DealId("kept") to ReportedStatus(lastOfferCode = 3),
                DealId("gone-1") to ReportedStatus(lastOfferCode = 3),
                DealId("gone-2") to ReportedStatus(lastOfferCode = 9),
            ),
        )

        loop(progress, listOf(deal("kept"))).runOnce()

        assertEquals(setOf(DealId("kept")), progress.loadReported().keys, "only the tracked deal's report is left")
        assertEquals(3, progress.loadReported().getValue(DealId("kept")).lastOfferCode, "its entry is untouched")
    }

    @Test
    fun handled_directives_of_deals_that_left_the_tracked_set_leave_the_journal_and_a_tracked_deals_stay() = runTest {
        val progress = InMemoryTrackerProgressStore()
        fun directive(id: String, deal: String) = Directive(
            directiveId = DirectiveId(id),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId(deal),
            steamOfferId = OfferId("offer-9"),
        )
        val kept = directive("dir-kept", "kept")
        val served = listOf(kept, directive("dir-gone-1", "gone-1"), directive("dir-gone-2", "gone-2"))
        progress.recordHandledDirectives(served.mapTo(HashSet()) { it.directiveId })
        val clock = FakeClock()
        val marketplace = FakeMarketplaceClient(
            heartbeatResponse = HeartbeatResponse(
                activeTracking = listOf(deal("kept"), deal("gone-1"), deal("gone-2")),
                directives = served,
                ttlSeconds = 60,
            ),
        )
        val l = TradeTrackerLoop(
            config = LoopConfig("1.0.0", RuntimeSurface.Headless, TrackerMode.Background, TrackerConfig.defaults()),
            marketplace = marketplace,
            steamReader = FakeSteamReadClient(),
            credentials = SteamCredentialProvider(
                vault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
                scraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
                clock = clock,
            ),
            scheduler = FakeScheduler(),
            clock = clock,
            deviceId = FakeDeviceIdStore(),
            progress = progress,
            directivesEnabled = true,
        )

        // This instance is served all three, each tied to its deal, while all three are tracked.
        l.runOnce()
        assertEquals(served.mapTo(HashSet()) { it.directiveId }, progress.loadHandledDirectives())

        // Then two of the deals leave the tracked set.
        marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("kept")), directives = listOf(kept), ttlSeconds = 60)
        clock.advance(60.seconds)
        l.forceHeartbeatNow()
        l.runOnce()

        assertEquals(setOf(DirectiveId("dir-kept")), progress.loadHandledDirectives())
    }

    @Test
    fun after_a_restart_a_directive_of_a_still_tracked_deal_keeps_its_handled_entry_when_a_heartbeat_does_not_serve_it() = runTest {
        val progress = InMemoryTrackerProgressStore()
        val directive = Directive(
            directiveId = DirectiveId("dir-1"),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("kept"),
            steamOfferId = OfferId("offer-9"),
        )
        progress.recordHandledDirectives(setOf(DirectiveId("dir-1")))

        // A new instance on the same journal: its first heartbeat tracks the deal but does not serve the directive.
        loop(progress, listOf(deal("kept"))).runOnce()

        assertEquals(setOf(directive.directiveId), progress.loadHandledDirectives(), "the entry of a tracked deal survives the restart")
    }

    @Test
    fun after_a_restart_a_stored_directive_of_a_tracked_deal_survives_a_first_heartbeat_that_serves_another_directive() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-stored")))
        val served = Directive(
            directiveId = DirectiveId("dir-served"),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("other"),
            steamOfferId = OfferId("offer-9"),
        )
        val clock = FakeClock()
        val l = TradeTrackerLoop(
            config = LoopConfig("1.0.0", RuntimeSurface.Headless, TrackerMode.Background, TrackerConfig.defaults()),
            marketplace = FakeMarketplaceClient(
                heartbeatResponse = HeartbeatResponse(
                    activeTracking = listOf(deal("kept"), deal("other")),
                    directives = listOf(served),
                    ttlSeconds = 60,
                ),
            ),
            steamReader = FakeSteamReadClient(),
            credentials = SteamCredentialProvider(
                vault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
                scraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
                clock = clock,
            ),
            scheduler = FakeScheduler(),
            clock = clock,
            deviceId = FakeDeviceIdStore(),
            progress = progress,
            directivesEnabled = true,
        )

        l.runOnce()

        assertEquals(
            true,
            DirectiveId("dir-stored") in progress.loadHandledDirectives(),
            "a stored id this instance has not mapped to a deal is kept, so it is not planned again when re-served",
        )
    }

    @Test
    fun after_a_restart_a_stored_directive_never_served_again_is_pruned_once_the_deals_tracked_at_load_are_all_gone() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-old-1"), DirectiveId("dir-old-2")))
        val clock = FakeClock()
        val marketplace =
            FakeMarketplaceClient(heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("a"), deal("b")), ttlSeconds = 60))
        val l = TradeTrackerLoop(
            config = LoopConfig("1.0.0", RuntimeSurface.Headless, TrackerMode.Background, TrackerConfig.defaults()),
            marketplace = marketplace,
            steamReader = FakeSteamReadClient(),
            credentials = SteamCredentialProvider(
                vault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
                scraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
                clock = clock,
            ),
            scheduler = FakeScheduler(),
            clock = clock,
            deviceId = FakeDeviceIdStore(),
            progress = progress,
            directivesEnabled = true,
        )

        // First heartbeat after the restart: deals a and b are tracked; nothing serves the stored ids.
        l.runOnce()
        assertEquals(setOf(DirectiveId("dir-old-1"), DirectiveId("dir-old-2")), progress.loadHandledDirectives())

        // One of them leaves, the other is still tracked: the stored ids may still belong to it, so they stay.
        marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("b"), deal("c")), ttlSeconds = 60)
        clock.advance(60.seconds)
        l.forceHeartbeatNow()
        l.runOnce()
        assertEquals(setOf(DirectiveId("dir-old-1"), DirectiveId("dir-old-2")), progress.loadHandledDirectives(), "b is still tracked")

        // None of the deals tracked at load is tracked any more: the ids nothing served are dropped.
        marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("c")), ttlSeconds = 60)
        clock.advance(60.seconds)
        l.forceHeartbeatNow()
        l.runOnce()

        assertEquals(emptySet(), progress.loadHandledDirectives(), "stored ids left from before the restart are pruned")
    }
}
