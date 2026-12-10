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
import com.dmarket.p2p.tracker.port.host.ElapsedClock
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.FakeCredentialVault
import com.dmarket.p2p.tracker.support.FakeDeviceIdStore
import com.dmarket.p2p.tracker.support.FakeMarketplaceClient
import com.dmarket.p2p.tracker.support.FakeScheduler
import com.dmarket.p2p.tracker.support.FakeSteamReadClient
import com.dmarket.p2p.tracker.support.FakeSteamSessionScraper
import com.dmarket.p2p.tracker.support.fakeSteamCredential
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `tracker_reported` and `tracker_handled_directives` are journals of the deals the backend still tracks: a cycle
 * drops what belongs to a deal that left the tracked set and keeps what belongs to a deal still tracked (AC-21's
 * memory-growth companion, spec section 8).
 */
class TrackerJournalPruningTest {
    private fun deal(id: String) = TrackedDeal(DealId(id), watch = setOf(WatchTarget.GET_TRADE_OFFER), proofRequired = false)

    private fun loop(progress: TrackerProgressStore, tracking: List<TrackedDeal>, clock: FakeClock = FakeClock()): TradeTrackerLoop {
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

        val clock = FakeClock()
        val l = loop(progress, listOf(deal("kept")), clock)
        l.runOnce()
        assertEquals(3, progress.loadReported().size, "a deal missing from the tracked set keeps its row through the grace")

        clock.advance(TradeTrackerLoop.REPORTED_ABSENCE_GRACE)
        l.forceHeartbeatNow()
        l.runOnce()

        assertEquals(setOf(DealId("kept")), progress.loadReported().keys, "only the tracked deal's report is left")
        assertEquals(3, progress.loadReported().getValue(DealId("kept")).lastOfferCode, "its entry is untouched")
    }

    /** A store whose pruning write is cancelled once [cancelled] is set, as a write awaited by a stopped coroutine is. */
    private class CancellingStore(private val real: InMemoryTrackerProgressStore = InMemoryTrackerProgressStore()) :
        TrackerProgressStore by real {
        var cancelled = false

        override suspend fun retainHandledDirectives(ids: Set<DirectiveId>) {
            if (cancelled) throw CancellationException("stopped")
            real.retainHandledDirectives(ids)
        }
    }

    @Test
    fun a_cancelled_journal_write_while_pruning_cancels_the_cycle_instead_of_being_swallowed() = runTest {
        val progress = CancellingStore()
        val directive = Directive(
            directiveId = DirectiveId("dir-gone"),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("gone"),
            steamOfferId = OfferId("offer-9"),
        )
        progress.recordHandledDirectives(setOf(directive.directiveId))
        val clock = FakeClock()
        val marketplace = FakeMarketplaceClient(
            heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("gone")), directives = listOf(directive), ttlSeconds = 60),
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
        l.runOnce()

        // The deal leaves: the next cycle's pruning writes the handled set, and that write is cancelled.
        marketplace.heartbeatResponse = HeartbeatResponse(ttlSeconds = 60)
        progress.cancelled = true
        clock.advance(60.seconds)
        l.forceHeartbeatNow()

        assertFailsWith<CancellationException> { l.runOnce() }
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

    private class Instance(val loop: TradeTrackerLoop, val clock: FakeClock, val marketplace: FakeMarketplaceClient)

    private fun instance(
        progress: TrackerProgressStore,
        tracking: List<TrackedDeal>,
        directives: List<Directive> = emptyList(),
        clock: FakeClock = FakeClock(),
        leaseClock: ElapsedClock? = null,
    ): Instance {
        val marketplace = FakeMarketplaceClient(
            heartbeatResponse = HeartbeatResponse(activeTracking = tracking, directives = directives, ttlSeconds = 60),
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
            leaseClock = leaseClock,
        )
        return Instance(l, clock, marketplace)
    }

    /** Runs a heartbeat cycle every minute for [minutes] minutes. */
    private suspend fun Instance.beatEveryMinute(minutes: Int) {
        repeat(minutes) {
            clock.advance(60.seconds)
            loop.forceHeartbeatNow()
            loop.runOnce()
        }
    }

    private val stored = DirectiveId("dir-create-not-yet-acked")

    @Test
    fun after_a_restart_a_stored_directive_survives_an_empty_first_heartbeat_and_the_following_ones_inside_the_window() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(stored))
        val i = instance(progress, emptyList())

        i.loop.runOnce()
        assertEquals(setOf(stored), progress.loadHandledDirectives(), "an empty first heartbeat does not drop an unacknowledged create")

        // Three lease TTLs are six minutes; five minutes in, the id is still inside the window.
        i.beatEveryMinute(5)
        assertEquals(setOf(stored), progress.loadHandledDirectives(), "still inside the window")
    }

    @Test
    fun after_a_restart_a_stored_directive_never_served_is_dropped_once_the_window_has_passed_even_while_deals_are_tracked() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(stored))
        val i = instance(progress, listOf(deal("a")))

        i.loop.runOnce()
        i.beatEveryMinute(5)
        assertEquals(setOf(stored), progress.loadHandledDirectives(), "inside the window")

        i.beatEveryMinute(2)
        assertEquals(emptySet(), progress.loadHandledDirectives(), "a window of three lease TTLs has passed without it being served")
    }

    @Test
    fun after_a_restart_a_stored_directive_served_again_inside_the_window_is_kept_past_it_while_its_deal_is_tracked() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(stored))
        val reLeased = Directive(
            directiveId = stored,
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("a"),
            steamOfferId = OfferId("offer-9"),
        )
        val i = instance(progress, listOf(deal("a")))

        i.loop.runOnce()
        i.marketplace.heartbeatResponse =
            HeartbeatResponse(activeTracking = listOf(deal("a")), directives = listOf(reLeased), ttlSeconds = 60)
        i.beatEveryMinute(1)
        i.marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("a")), ttlSeconds = 60)
        i.beatEveryMinute(8)

        assertEquals(
            setOf(stored),
            progress.loadHandledDirectives(),
            "an id the backend served is tied to its tracked deal, not to the window",
        )
    }

    @Test
    fun an_id_left_over_across_repeated_restarts_is_gone_one_window_after_the_first_heartbeat_of_an_instance_that_lives_that_long() =
        runTest {
            val progress = InMemoryTrackerProgressStore()
            progress.recordHandledDirectives(setOf(DirectiveId("dir-old")))

            // Four short-lived instances, each tracking the same deal and never serving the id.
            repeat(4) {
                val i = instance(progress, listOf(deal("a")))
                i.loop.runOnce()
                i.beatEveryMinute(1)
            }
            assertEquals(setOf(DirectiveId("dir-old")), progress.loadHandledDirectives(), "restarts alone do not settle it")

            val last = instance(progress, listOf(deal("a")))
            last.loop.runOnce()
            last.beatEveryMinute(7)

            assertEquals(emptySet(), progress.loadHandledDirectives(), "a held deal does not keep a leftover id beyond the window")
        }

    @Test
    fun on_one_clock_instances_shorter_than_the_window_keep_a_leftover_id_and_the_first_that_lives_the_window_drops_it() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-old")))
        val clock = FakeClock()

        // A restart every five minutes for an hour: each instance lives less than the six-minute window.
        repeat(12) {
            val i = instance(progress, listOf(deal("a")), clock = clock)
            i.loop.runOnce()
            i.beatEveryMinute(4)
            clock.advance(60.seconds)
        }
        assertEquals(
            setOf(DirectiveId("dir-old")),
            progress.loadHandledDirectives(),
            "the window is per instance: an hour of short-lived instances keeps the id",
        )

        val long = instance(progress, listOf(deal("a")), clock = clock)
        long.loop.runOnce()
        long.beatEveryMinute(5)
        assertEquals(setOf(DirectiveId("dir-old")), progress.loadHandledDirectives(), "still inside this instance's window")
        long.beatEveryMinute(1)
        assertEquals(emptySet(), progress.loadHandledDirectives(), "dropped at the window's boundary by the first instance that lives it")
    }

    @Test
    fun a_forward_wall_clock_jump_does_not_drop_a_leftover_id_early_on_a_loop_with_a_lease_clock() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-old")))
        val elapsed = object : ElapsedClock {
            var now = 10.hours
            override fun elapsed(): Duration = now
        }
        val i = instance(progress, listOf(deal("a")), leaseClock = elapsed)

        i.loop.runOnce()
        // The wall clock is set an hour forward; one minute passes on the lease clock.
        i.clock.advance(1.hours)
        elapsed.now += 1.minutes
        i.loop.forceHeartbeatNow()
        i.loop.runOnce()
        assertEquals(
            setOf(DirectiveId("dir-old")),
            progress.loadHandledDirectives(),
            "the window is measured on the lease clock, so a wall-clock jump does not end it",
        )

        // Six minutes on the lease clock end it, whatever the wall clock says.
        elapsed.now += 5.minutes
        i.loop.forceHeartbeatNow()
        i.loop.runOnce()
        assertEquals(emptySet(), progress.loadHandledDirectives(), "three lease TTLs on the lease clock")
    }

    @Test
    fun a_directive_served_with_a_longer_lease_ttl_stretches_the_window_to_three_of_that_ttl() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-old")))
        val longLease = Directive(
            directiveId = DirectiveId("dir-long-lease"),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("a"),
            steamOfferId = OfferId("offer-9"),
            leaseTtl = 5.minutes,
        )
        val i = instance(progress, listOf(deal("a")))

        i.loop.runOnce()
        i.beatEveryMinute(1)
        // Served after the window began: a lease of five minutes, longer than the two-minute default.
        i.marketplace.heartbeatResponse =
            HeartbeatResponse(activeTracking = listOf(deal("a")), directives = listOf(longLease), ttlSeconds = 60)
        i.beatEveryMinute(1)
        i.marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("a")), ttlSeconds = 60)
        i.beatEveryMinute(12)
        assertTrue(
            DirectiveId("dir-old") in progress.loadHandledDirectives(),
            "fourteen minutes in, inside three five-minute lease TTLs",
        )

        i.beatEveryMinute(1)
        assertTrue(
            DirectiveId("dir-old") !in progress.loadHandledDirectives(),
            "dropped once three of the longest lease TTL served have passed",
        )
    }

    @Test
    fun a_directive_served_with_a_shorter_lease_ttl_does_not_shrink_the_window_below_three_of_the_configured_ttl() = runTest {
        val progress = InMemoryTrackerProgressStore()
        progress.recordHandledDirectives(setOf(DirectiveId("dir-old")))
        val shortLease = Directive(
            directiveId = DirectiveId("dir-short-lease"),
            action = DirectiveAction.CANCEL_OFFER,
            dealId = DealId("a"),
            steamOfferId = OfferId("offer-9"),
            leaseTtl = 30.seconds,
        )
        val i = instance(progress, listOf(deal("a")))

        i.loop.runOnce()
        // Served at minute one: a lease of thirty seconds, shorter than the two-minute default.
        i.marketplace.heartbeatResponse =
            HeartbeatResponse(activeTracking = listOf(deal("a")), directives = listOf(shortLease), ttlSeconds = 60)
        i.beatEveryMinute(1)
        i.marketplace.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal("a")), ttlSeconds = 60)
        i.beatEveryMinute(4)
        assertTrue(
            DirectiveId("dir-old") in progress.loadHandledDirectives(),
            "five minutes in, inside three two-minute lease TTLs: a shorter lease served does not shrink the window",
        )

        i.beatEveryMinute(1)
        assertTrue(
            DirectiveId("dir-old") !in progress.loadHandledDirectives(),
            "dropped once three of the configured lease TTL have passed",
        )
    }
}
