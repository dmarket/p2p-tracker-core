package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.credential.steam.SteamCredentialProvider
import com.dmarket.p2p.tracker.engine.ProofIntent
import com.dmarket.p2p.tracker.engine.ReportedStatus
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.LifecycleEvent
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.TradeId
import com.dmarket.p2p.tracker.model.marketplace.DealRole
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.WatchTarget
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.model.steam.SteamTransfer
import com.dmarket.p2p.tracker.notary.HostedProofException
import com.dmarket.p2p.tracker.notary.ProvenReadBinding
import com.dmarket.p2p.tracker.notary.ProvenReadKind
import com.dmarket.p2p.tracker.notary.proofWithdrawn
import com.dmarket.p2p.tracker.port.host.EventObserver
import com.dmarket.p2p.tracker.port.notary.NotaryProver
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.FakeCredentialVault
import com.dmarket.p2p.tracker.support.FakeDeviceIdStore
import com.dmarket.p2p.tracker.support.FakeMarketplaceClient
import com.dmarket.p2p.tracker.support.FakeNotaryProver
import com.dmarket.p2p.tracker.support.FakeScheduler
import com.dmarket.p2p.tracker.support.FakeSteamReadClient
import com.dmarket.p2p.tracker.support.FakeSteamSessionScraper
import com.dmarket.p2p.tracker.support.RecordingEventObserver
import com.dmarket.p2p.tracker.support.fakeSteamCredential
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * T5 (ADR-0004): the cycle hands a proof to the [ProofScheduler] and returns; the finished proof is reported by
 * the tracker's own coroutine. The scheduler is a fake that holds every request until the test grants it a slot.
 */
class ProofOffCycleTest {

    /** Records requests and never grants a slot by itself: a pool whose only slot is taken. */
    private class HeldScheduler : ProofScheduler {
        class Request(val dealId: DealId, val kind: ProofRequestKind, val deadlineMs: Long?, val session: ProofSession)

        val requests = mutableListOf<Request>()
        val cancelled = mutableListOf<DealId>()

        override fun cancel(dealId: DealId) {
            cancelled += dealId
        }

        val withdrawn = mutableListOf<ProofSession>()

        override fun withdraw(dealId: DealId, session: ProofSession): Boolean {
            withdrawn += session
            return false
        }

        override fun request(dealId: DealId, kind: ProofRequestKind, deadlineMs: Long?, session: ProofSession): Int {
            requests += Request(dealId, kind, deadlineMs, session)
            return requests.size
        }
    }

    private val interval = 60.seconds
    private val deadline = Instant.fromEpochMilliseconds(1_781_611_200_000L + 120_000L)

    private fun deal(deadline: Instant? = this.deadline, proofRequired: Boolean = true) = TrackedDeal(
        dealId = DealId("d1"),
        steamOfferId = OfferId("offer-1"),
        watch = setOf(WatchTarget.GET_TRADE_OFFER),
        proofRequired = proofRequired,
        role = DealRole.UNKNOWN,
        deadline = deadline,
    )

    private fun marketplace(deal: TrackedDeal) =
        FakeMarketplaceClient(heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal), ttlSeconds = 60))

    private fun loop(
        marketplace: FakeMarketplaceClient,
        scheduler: ProofScheduler,
        scope: CoroutineScope,
        clock: FakeClock,
        events: EventObserver = RecordingEventObserver(),
        progress: TrackerProgressStore = InMemoryTrackerProgressStore(),
        unproven: UnprovenClaimStore = PersistedUnprovenClaimStore(),
        steamReader: FakeSteamReadClient = FakeSteamReadClient(initialOffers = mapOf(OfferId("offer-1") to 3)),
        notary: NotaryProver = FakeNotaryProver(),
        config: LoopConfig = LoopConfig("1.0.0", RuntimeSurface.WebChrome, TrackerMode.Background),
        vault: FakeCredentialVault = FakeCredentialVault(steamCredential = fakeSteamCredential()),
        scraper: FakeSteamSessionScraper = FakeSteamSessionScraper(result = fakeSteamCredential()),
    ) = TradeTrackerLoop(
        config = config,
        marketplace = marketplace,
        steamReader = steamReader,
        credentials = SteamCredentialProvider(
            vault = vault,
            scraper = scraper,
            clock = clock,
        ),
        scheduler = FakeScheduler(),
        clock = clock,
        deviceId = FakeDeviceIdStore(),
        notary = notary,
        progress = progress,
        unprovenClaims = unproven,
        eventObserver = events,
        proofScheduler = scheduler,
        reportScope = scope,
    )

    private suspend fun TradeTrackerLoop.cycle(clock: FakeClock, every: Duration = interval) {
        clock.advance(every)
        forceHeartbeatNow()
        runOnce()
    }

    @Test
    fun heartbeats_keep_their_pace_while_a_proof_waits_ten_intervals_for_a_slot() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)

        val sentAt = mutableListOf<Instant>()
        repeat(11) {
            val before = mp.heartbeatsSent.size
            loop.cycle(clock)
            if (mp.heartbeatsSent.size > before) sentAt += clock.now()
        }

        assertEquals(11, sentAt.size, "every cycle heartbeated: none waited for the proof slot")
        val worstGap = sentAt.zipWithNext { a, b -> b - a }.max()
        assertTrue(worstGap <= interval * 2, "gap $worstGap is longer than 2 x the interval")
        assertEquals(1, held.requests.size, "the proof is asked for once and the cycle moves on")
    }

    @Test
    fun cycles_over_a_pending_deal_make_one_request() = runTest {
        val clock = FakeClock()
        val held = HeldScheduler()
        val loop = loop(marketplace(deal()), held, backgroundScope, clock)

        repeat(5) { loop.cycle(clock) }

        assertEquals(1, held.requests.size)
    }

    @Test
    fun a_request_carries_the_deals_deadline_and_a_deal_without_one_carries_null() = runTest {
        val withDeadline = HeldScheduler()
        loop(marketplace(deal()), withDeadline, backgroundScope, FakeClock()).runOnce()
        assertEquals(deadline.toEpochMilliseconds(), withDeadline.requests.single().deadlineMs)

        val without = HeldScheduler()
        loop(marketplace(deal(deadline = null)), without, backgroundScope, FakeClock()).runOnce()
        assertNull(without.requests.single().deadlineMs)
    }

    @Test
    fun a_restart_re_requests_the_proof_still_owed_in_the_journal() = runTest {
        val clock = FakeClock()
        val progress = InMemoryTrackerProgressStore()
        val unproven = PersistedUnprovenClaimStore()
        val first = HeldScheduler()
        loop(marketplace(deal()), first, backgroundScope, clock, progress = progress, unproven = unproven).runOnce()
        assertEquals(1, first.requests.size)

        // The process restarts: a new loop and a new, empty queue over the same journal.
        val second = HeldScheduler()
        loop(marketplace(deal()), second, backgroundScope, clock, progress = progress, unproven = unproven).cycle(clock)

        assertEquals(1, second.requests.size, "the queue is not persisted, so the next cycle asks again")
        assertEquals(deadline.toEpochMilliseconds(), second.requests.single().deadlineMs)
    }

    @Test
    fun a_finished_proof_is_reported_by_its_own_coroutine_not_by_the_cycle() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)
        loop.runOnce()
        assertTrue(mp.proofsSubmitted.isEmpty(), "nothing is sent while the proof waits")

        val request = held.requests.single()
        val proof: ProofSubmission = request.session.prove()
        request.session.onOutcome(ProofOutcome.Proved(proof))
        advanceUntilIdle()

        assertEquals(1, mp.proofsSubmitted.size)
    }

    @Test
    fun a_proof_that_keeps_failing_raises_proof_failing_with_the_deadline() = runTest {
        val clock = FakeClock()
        val events = RecordingEventObserver()
        val held = HeldScheduler()
        loop(marketplace(deal()), held, backgroundScope, clock, events).runOnce()

        held.requests.single().session.onOutcome(ProofOutcome.Failing)
        advanceUntilIdle()

        val failing = events.events.filterIsInstance<LifecycleEvent.ProofFailing>().single()
        assertEquals("d1", failing.dealId)
        assertEquals(deadline.toEpochMilliseconds(), failing.deadlineMs)
    }

    @Test
    fun a_deal_that_leaves_tracking_is_cancelled_in_the_scheduler_and_a_late_proof_is_not_reported() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)
        loop.runOnce()
        val request = held.requests.single()

        mp.heartbeatResponse = HeartbeatResponse(activeTracking = emptyList(), ttlSeconds = 60)
        loop.cycle(clock)
        assertEquals(listOf(DealId("d1")), held.cancelled, "the scheduler is told in the same pass")

        val proof: ProofSubmission = request.session.prove()
        request.session.onOutcome(ProofOutcome.Proved(proof))
        advanceUntilIdle()
        assertTrue(mp.proofsSubmitted.isEmpty(), "bytes for an untracked deal are dropped")
    }

    @Test
    fun a_new_offer_withdraws_the_old_offers_request_and_its_late_verdict_settles_nothing() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val progress = InMemoryTrackerProgressStore()
        val reader = FakeSteamReadClient(initialOffers = mapOf(OfferId("offer-1") to 3, OfferId("offer-2") to 3))
        val loop = loop(mp, held, backgroundScope, clock, progress = progress, steamReader = reader)
        loop.runOnce()
        val old = held.requests.single()
        // The old offer's proof was made and is on its way; the deal id now carries another offer at the same code.
        val proof = old.session.prove()

        mp.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal().copy(steamOfferId = OfferId("offer-2"))), ttlSeconds = 60)
        loop.cycle(clock)

        assertEquals(listOf(DealId("d1")), held.cancelled, "the old offer's request is withdrawn in the same pass")
        assertEquals(2, held.requests.size, "the new offer's transition is asked for, not left waiting on the old verdict")
        old.session.onOutcome(ProofOutcome.Proved(proof))
        advanceUntilIdle()
        assertTrue(mp.proofsSubmitted.isEmpty(), "the old offer's bytes are dropped")
        assertTrue(progress.loadAcceptedProofs().isEmpty(), "no verdict of the old offer stands for the new one")
    }

    @Test
    fun a_deal_that_moves_to_both_axes_withdraws_its_offer_proof_alone_and_keeps_its_history_proof() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val notary = FakeNotaryProver()
        val events = RecordingEventObserver()
        // Steam shows the offer accepted and its trade complete: an offer proof first, then the history one.
        val reader = FakeSteamReadClient(
            initialOffers = mapOf(OfferId("offer-1") to 3),
            initialTransfers = listOf(SteamTransfer(partnerSteamId = null, assetIds = emptySet(), status = 3, tradeId = TradeId("t-1"))),
        ).apply { offerTradeIds = mapOf(OfferId("offer-1") to TradeId("t-1")) }
        val loop = loop(mp, held, backgroundScope, clock, events = events, notary = notary, steamReader = reader)
        loop.runOnce()
        val offer = held.requests.single()

        // Steam's hold took the trade: the backend now watches both axes and verifies the transfer axis only.
        val escrowed = deal().copy(watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY))
        mp.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(escrowed), ttlSeconds = 60)
        loop.cycle(clock)

        assertEquals(listOf(offer.session), held.withdrawn, "the offer request alone is withdrawn")
        assertTrue(held.cancelled.isEmpty(), "the deal's requests are not cancelled as a whole")
        val history = held.requests.drop(1).single()
        assertTrue(
            events.events.filterIsInstance<LifecycleEvent.ProofSuppressed>().any { it.dealId == "d1" && it.source == "offer" },
            "the withdrawal is said",
        )
        loop.cycle(clock)
        assertEquals(2, held.requests.size, "the history request stands: it is not asked again, nor left an orphan")

        // A slot granted to the withdrawn request anyway is refused before any prover starts.
        assertEquals(proofWithdrawn(), offer.session.refuseAtGrant())
        assertFailsWith<RuntimeException> { offer.session.prove() }
        assertNull(history.session.refuseAtGrant(), "the admitted axis is granted its slot")
        history.session.onOutcome(ProofOutcome.Proved(history.session.prove()))
        advanceUntilIdle()
        assertEquals(1, mp.proofsSubmitted.size, "the history proof goes; the offer one never ran")
        assertEquals(1, notary.proven.size)
    }

    /** A scheduler written before [ProofScheduler.withdraw]: it can only cancel a deal as a whole. */
    private class DealOnlyScheduler : ProofScheduler {
        val requests = mutableListOf<ProofSession>()
        val cancelled = mutableListOf<DealId>()

        override fun request(dealId: DealId, kind: ProofRequestKind, deadlineMs: Long?, session: ProofSession): Int {
            requests += session
            return requests.size
        }

        override fun cancel(dealId: DealId) {
            cancelled += dealId
        }
    }

    @Test
    fun with_a_scheduler_that_only_cancels_deals_a_withdrawal_leaves_no_request_of_the_deal_waiting() = runTest {
        val clock = FakeClock()
        // A demanded proof of the deal's trade beside its offer proof: two requests of one deal.
        val marked = deal().copy(steamTradeId = TradeId("744935517744884653"), proveAfter = clock.now())
        val mp = marketplace(marked)
        val scheduler = DealOnlyScheduler()
        val loop = loop(mp, scheduler, backgroundScope, clock)
        loop.runOnce()
        assertEquals(2, scheduler.requests.size, "the offer proof and the demand")

        val escrowed = marked.copy(watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY))
        mp.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(escrowed), ttlSeconds = 60)
        loop.cycle(clock)

        assertEquals(listOf(DealId("d1")), scheduler.cancelled, "the default withdraw cancels the deal, once")
        assertEquals(3, scheduler.requests.size, "the demand the cancel took with it is asked for again, not left waiting")
    }

    @Test
    fun a_proof_its_scheduler_withdrew_at_grant_is_no_failure() = runTest {
        val clock = FakeClock()
        val held = HeldScheduler()
        val events = RecordingEventObserver()
        // The host refused the request as its slot was granted, as the pool does when the session asks it to.
        val withdrawing = object : NotaryProver {
            override val maxConcurrency = 1

            override suspend fun proveRead(binding: ProvenReadBinding, kind: ProvenReadKind, credential: SteamCredential): ProofSubmission =
                throw HostedProofException(proofWithdrawn())
        }
        loop(marketplace(deal()), held, backgroundScope, clock, events = events, notary = withdrawing).runOnce()

        assertFailsWith<RuntimeException> { held.requests.single().session.prove() }
        advanceUntilIdle()
        assertTrue(events.events.none { it is LifecycleEvent.ProofFailed }, "a withdrawal is no proof failure: ${events.events}")
    }

    @Test
    fun a_proof_told_after_the_heartbeat_withdrew_it_for_the_other_axis_is_not_sent() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        var onHeartbeat: (() -> Unit)? = null
        // HeartbeatSent is told once the new tracking is installed, which has already withdrawn the off-axis request: the
        // outcome finds it no longer pending.
        val observer = EventObserver { event ->
            if (event is LifecycleEvent.HeartbeatSent) onHeartbeat?.also { onHeartbeat = null }?.invoke()
        }
        val loop = loop(mp, held, backgroundScope, clock, events = observer)
        loop.runOnce()
        val request = held.requests.single()
        val proof = request.session.prove()

        onHeartbeat = { request.session.onOutcome(ProofOutcome.Proved(proof)) }
        val escrowed = deal().copy(watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY))
        mp.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(escrowed), ttlSeconds = 60)
        loop.cycle(clock)
        advanceUntilIdle()

        assertTrue(onHeartbeat == null, "the proof was told after the heartbeat")
        assertEquals(listOf(request.session), held.withdrawn)
        assertTrue(mp.proofsSubmitted.isEmpty(), "the backend would verify it on the transfer axis and refuse it")
    }

    @Test
    fun a_proof_told_while_the_heartbeat_withdraws_another_deals_request_is_not_sent() = runTest {
        val clock = FakeClock()
        val second = deal().copy(dealId = DealId("d2"), steamOfferId = OfferId("offer-2"))
        val mp = FakeMarketplaceClient(heartbeatResponse = HeartbeatResponse(activeTracking = listOf(deal(), second), ttlSeconds = 60))
        val reader = FakeSteamReadClient(initialOffers = mapOf(OfferId("offer-1") to 3, OfferId("offer-2") to 3))
        val held = HeldScheduler()
        var onWithdrawn: ((String) -> Unit)? = null
        // The heartbeat installs the tracking that moves both deals to both axes, then withdraws their requests one by one.
        // The first withdrawal's ProofSuppressed is told while the other request is still pending on an axis no longer
        // admitted: only the check before delivery keeps its bytes from going.
        val observer = EventObserver { event ->
            if (event is LifecycleEvent.ProofSuppressed) onWithdrawn?.also { onWithdrawn = null }?.invoke(event.dealId)
        }
        val loop = loop(mp, held, backgroundScope, clock, events = observer, steamReader = reader)
        loop.runOnce()
        assertEquals(setOf(DealId("d1"), DealId("d2")), held.requests.map { it.dealId }.toSet())
        val proofs = held.requests.associate { it.dealId.value to (it.session to it.session.prove()) }

        onWithdrawn = { first ->
            val (session, proof) = proofs.getValue(if (first == "d1") "d2" else "d1")
            session.onOutcome(ProofOutcome.Proved(proof))
        }
        val bothAxes = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY)
        mp.heartbeatResponse = HeartbeatResponse(
            activeTracking = listOf(deal().copy(watch = bothAxes), second.copy(watch = bothAxes)),
            ttlSeconds = 60,
        )
        loop.cycle(clock)
        advanceUntilIdle()

        assertTrue(onWithdrawn == null, "the proof was told during the withdrawals")
        assertTrue(mp.proofsSubmitted.isEmpty(), "neither deal's offer proof goes: ${mp.proofsSubmitted}")
    }

    @Test
    fun a_heartbeat_with_no_steam_session_withdraws_a_proof_whose_axis_it_no_longer_admits() = runTest {
        val clock = FakeClock()
        val linked = HeartbeatResponse(activeTracking = listOf(deal()), ttlSeconds = 60, linkedSteamId = SteamId("76561198000000001"))
        val mp = FakeMarketplaceClient(heartbeatResponse = linked)
        val held = HeldScheduler()
        val config = LoopConfig("1.0.0", RuntimeSurface.WebChrome, TrackerMode.Background, heartbeatWithoutCredential = true)
        val vault = FakeCredentialVault(steamCredential = fakeSteamCredential())
        val scraper = FakeSteamSessionScraper(result = fakeSteamCredential())
        val events = RecordingEventObserver()
        val loop = loop(mp, held, backgroundScope, clock, events = events, config = config, vault = vault, scraper = scraper)
        loop.runOnce()
        val request = held.requests.single()

        // The Steam session is gone; the next heartbeat goes out without it and moves the deal to both axes.
        vault.clearSteamCredential()
        scraper.result = null
        val escrowed = deal().copy(watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY))
        mp.heartbeatResponse = linked.copy(activeTracking = listOf(escrowed))
        val sent = mp.heartbeatsSent.size
        loop.cycle(clock)

        assertEquals(sent + 1, mp.heartbeatsSent.size, "the credentialless heartbeat went out")
        assertEquals(false, mp.heartbeatsSent.last().foreground, "without a Steam session: foreground false")
        assertEquals(listOf(request.session), held.withdrawn, "withdrawn as the tracking came in, with no pass to watch")
    }

    @Test
    fun undelivered_bytes_of_an_axis_the_deal_has_left_are_not_kept_for_a_resend() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)
        loop.runOnce()
        val request = held.requests.single()
        // The proof is made; its delivery fails in transit, so its bytes are kept for a resend within the hour.
        mp.submitProofThrowable = RuntimeException("connection reset")
        request.session.onOutcome(ProofOutcome.Proved(request.session.prove()))
        advanceUntilIdle()
        assertTrue(loop.hasUndeliveredProof(DealId("d1")), "kept after a failed delivery")
        val tried = mp.proofsSubmitted.size

        mp.submitProofThrowable = null
        val escrowed = deal().copy(watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY))
        mp.heartbeatResponse = HeartbeatResponse(activeTracking = listOf(escrowed), ttlSeconds = 60)
        loop.cycle(clock)

        assertFalse(loop.hasUndeliveredProof(DealId("d1")), "the offer axis is no longer admitted: its bytes are gone")
        assertEquals(tried, mp.proofsSubmitted.size, "and never sent again")
    }

    @Test
    fun a_failed_attempt_releases_the_report_once_unproven_and_the_proof_that_verifies_later_sends_it_again() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)
        loop.runOnce()
        val request = held.requests.single()
        assertTrue(mp.tradeStatusReports.isEmpty(), "the report waits while the proof waits for its slot")

        // The pool tried, failed, and holds the request for another attempt.
        request.session.onAttemptFailed()
        loop.cycle(clock)
        assertEquals(1, mp.tradeStatusReports.size, "no verdict is coming soon: the report goes out unproven")
        assertEquals(1, held.requests.size, "the proof is not asked for twice")

        loop.cycle(clock)
        assertEquals(1, mp.tradeStatusReports.size, "once: the spent claim holds it after that")

        val proof = request.session.prove()
        request.session.onOutcome(ProofOutcome.Proved(proof))
        advanceUntilIdle()
        loop.cycle(clock)
        assertEquals(1, mp.proofsSubmitted.size)
        assertEquals(2, mp.tradeStatusReports.size, "the proof that verified sends the report again, proven")
    }

    @Test
    fun a_request_that_ends_with_no_proof_releases_the_report_and_is_asked_again() = runTest {
        val clock = FakeClock()
        val mp = marketplace(deal())
        val held = HeldScheduler()
        val loop = loop(mp, held, backgroundScope, clock)
        loop.runOnce()
        // A closed pool or a prover that cannot start ends the request at once, with no proof.
        held.requests.single().session.onOutcome(ProofOutcome.Failed)

        loop.cycle(clock)

        assertEquals(1, mp.tradeStatusReports.size, "the report goes out unproven")
        assertEquals(2, held.requests.size, "and the proof is asked for again")
    }

    @Test
    fun a_hold_expiry_request_carries_the_deadline_of_the_deal_too() = runTest {
        val clock = FakeClock()
        val progress = InMemoryTrackerProgressStore()
        progress.recordReported(mapOf(DealId("d1") to ReportedStatus(lastOfferCode = 3, lastHistoryCode = 3, offerId = OfferId("offer-1"))))
        val marked = deal().copy(steamTradeId = TradeId("744935517744884653"), proveAfter = clock.now())
        val held = HeldScheduler()

        loop(marketplace(marked), held, backgroundScope, clock, progress = progress).runOnce()

        val request = held.requests.single()
        assertEquals(ProofRequestKind.HoldExpiry, request.kind)
        assertEquals(deadline.toEpochMilliseconds(), request.deadlineMs)
    }

    /** A real store whose accepted-proofs read hands back its snapshot and then lets the test run what the report coroutine would. */
    private class MidPassStore(private val real: InMemoryTrackerProgressStore) : TrackerProgressStore by real {
        var afterAcceptedLoad: (suspend () -> Unit)? = null

        override suspend fun loadAcceptedProofs(): Map<ProofIntent, Instant> {
            val snapshot = real.loadAcceptedProofs()
            afterAcceptedLoad?.also { afterAcceptedLoad = null }?.invoke()
            return snapshot
        }
    }

    @Test
    fun a_verdict_that_lands_mid_pass_does_not_get_a_second_proof_request() = runTest {
        val clock = FakeClock()
        val held = HeldScheduler()
        val store = MidPassStore(InMemoryTrackerProgressStore())
        val loop = loop(marketplace(deal()), held, backgroundScope, clock, progress = store)
        loop.runOnce()
        val first = held.requests.single()

        // The next pass loads its snapshots; then the backend's accept for the first request settles before the pass checks.
        store.afterAcceptedLoad = {
            val proof = first.session.prove()
            first.session.onOutcome(ProofOutcome.Proved(proof))
        }
        loop.cycle(clock)
        advanceUntilIdle()

        assertEquals(1, held.requests.size, "the transition the backend just accepted is not proven again")
    }
}
