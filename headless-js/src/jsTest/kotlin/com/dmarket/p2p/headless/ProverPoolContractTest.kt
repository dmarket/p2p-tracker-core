package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.tempDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The pool's contract through the facade, on a fake prover package (the prover processes are real, their proofs fake):
 * the handle and its state, a closed pool, `stop` cancelling a tracker's proofs, two trackers on one slot, the start
 * delay, the switch on Steam writes and the account label on every event. DMarket and Steam are a mock.
 */
class ProverPoolContractTest {
    private val host = TestHost()
    private val backend = host.backend
    private val handles = mutableListOf<Any>()
    private val pools = mutableListOf<Any>()

    /** Everything the host was handed, in order: `outcome <label> <json>`, `event <json>`. */
    private val seen = mutableListOf<String>()

    @AfterTest
    fun stopAll() {
        handles.forEach { runCatching { stop(it) } }
        pools.forEach { runCatching { closeProverPool(it) } }
    }

    private fun pool(root: String, vararg fields: Pair<String, Any>): Any {
        val o: dynamic = js("({})")
        fields.forEach { (key, value) -> o[key] = value }
        return createProverPoolForTest(o, root).also { pools += it }
    }

    private suspend fun tracker(
        pool: Any?,
        label: String? = null,
        steamWrites: Boolean? = null,
        startDelayMs: Int? = null,
        dataDir: String? = null,
    ): Any {
        val options = host.options(dataDir ?: tempDir(), steamWrites)
        if (pool != null) options.proverPool = pool
        if (label != null) options.accountLabel = label
        if (startDelayMs != null) options.startDelayMs = startDelayMs
        options.onProofOutcome = { outcome: dynamic -> seen += "outcome ${js("JSON.stringify")(outcome)}" }
        val onEvent = options.onEvent
        options.onEvent = { json: String ->
            onEvent(json)
            seen += "event $json"
        }
        return createHeadlessTrackerForTest(options, backend.engine, idleScope()).also { handles += it }
    }

    private fun dealToProve() {
        backend.heartbeatBody = """
            {"activeTracking":[{"dealId":"deal-1","steamOfferId":"555","watch":["GetTradeOffer"],"proofRequired":true,"role":"seller"}],
             "directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}
        """.trimIndent()
        backend.offerBody = """{"response":{"offer":{"tradeofferid":"555","accountid_other":1,"trade_offer_state":3,
            "time_created":1,"time_updated":2}}}"""
    }

    private suspend fun ready(handle: Any) {
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken()).await()
    }

    private fun events(name: String): List<dynamic> = seen.filter { it.startsWith("event ") }
        .map { js("JSON.parse")(it.removePrefix("event ")) }
        .filter { it.event == name }

    private fun outcomes(): List<dynamic> = seen.filter { it.startsWith("outcome ") }.map { js("JSON.parse")(it.removePrefix("outcome ")) }

    private suspend fun waitFor(timeout: Duration = 10.seconds, what: () -> Boolean) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        while (!what()) {
            check(started.elapsedNow() < timeout) { "timed out: $seen" }
            delay(20.milliseconds)
        }
    }

    @Test
    fun a_pool_handle_is_an_empty_frozen_object_and_its_state_starts_empty() = runTest {
        val pool = pool(fakeProverPackage("prove"), "size" to 2)
        assertTrue(js("Object.isFrozen")(pool) as Boolean)
        assertEquals(0, (js("Object.keys")(pool) as Array<String>).size)
        val state = proverPoolState(pool)
        assertEquals(
            mapOf(
                "size" to "number",
                "processes" to "number",
                "running" to "number",
                "queued" to "number",
                "notaryBackoffUntilMs" to "null",
                "recentProofDurationMs" to "null",
                "requests" to "array",
            ),
            shapeOf(state),
        )
        assertEquals(listOf(2, 0, 0, 0), listOf(state.size, state.processes, state.running, state.queued))
    }

    @Test
    fun a_closed_pool_rejects_every_later_call_and_a_tracker_refuses_it() = runTest {
        val pool = pool(fakeProverPackage("prove"))
        closeProverPool(pool).await()
        assertEquals("unknown prover pool", runCatching { closeProverPool(pool).await() }.exceptionOrNull()?.message)
        assertEquals("unknown prover pool", runCatching { proverPoolState(pool) }.exceptionOrNull()?.message)
        val options = host.options(tempDir())
        options.proverPool = pool
        val refused = runCatching { createHeadlessTracker(options) }.exceptionOrNull()?.message.orEmpty()
        assertTrue("proverPool" in refused, refused)
    }

    @Test
    fun a_pool_whose_files_are_missing_is_refused_naming_them() = runTest {
        val noPkg = tempDir()
        val options: dynamic = js("({})")
        options.assetsDir = noPkg
        val error = runCatching { createProverPoolForTest(options, fakeProverPackage("prove")) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("prover files not found: "), error?.message)
    }

    @Test
    fun a_tracker_without_a_pool_makes_no_proof() = runTest {
        dealToProve()
        val handle = tracker(null)
        ready(handle)
        cycle(handle).await()
        assertTrue(outcomes().isEmpty())
        assertFalse(backend.requested.contains("POST /exchange/v1/p2p/ext/notary"))
    }

    @Test
    fun every_event_carries_the_trackers_account_label_and_the_pool_adds_its_own() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("prove"))
        val handle = tracker(pool, label = "acct-7.eu_1")
        ready(handle)
        cycle(handle).await()
        // The proof is made off the cycle: the cycle returns once it is handed over.
        waitFor { outcomes().isNotEmpty() }

        val all = seen.filter { it.startsWith("event ") }.map { js("JSON.parse")(it.removePrefix("event ")) }
        assertTrue(all.isNotEmpty() && all.all { it.accountLabel == "acct-7.eu_1" }, "$seen")
        val queued = events("ProofQueued").single()
        assertEquals(listOf("deal-1", "status", 1), listOf(queued.dealId, queued.kind, queued.position))
        assertTrue(queued.deadlineMs == null || queued.deadlineMs is Double)
        val started = events("ProofStarted").single()
        assertEquals("deal-1", started.dealId)
        assertTrue((started.waitedMs as Double) >= 0.0)
        assertNull(outcomes().single().failure)
    }

    @Test
    fun a_stop_kills_the_running_proof_frees_the_slot_for_the_next_tracker_and_reports_it_cancelled() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("hang-after-connect"), "size" to 1, "sessionDeadlineMs" to 60_000)
        val first = tracker(pool, label = "first")
        val second = tracker(pool, label = "second")
        ready(first)
        ready(second)
        cycle(first).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        cycle(second).catch { }
        waitFor { events("ProofQueued").any { it.accountLabel == "second" } }
        val queued = events("ProofQueued").single { it.accountLabel == "second" }
        assertEquals(1, queued.position, "the second tracker waits behind the first")
        assertEquals(1, proverPoolState(pool).queued)

        stop(first).await()

        assertEquals(listOf("first"), events("ProofCancelled").map { it.accountLabel as String })
        val cancelled = outcomes().single { it.dealId == "deal-1" }.failure
        assertEquals(listOf("prover_killed", "cancelled"), listOf(cancelled.type, cancelled.cause))
        waitFor { events("ProofStarted").any { it.accountLabel == "second" } }
        val state = proverPoolState(pool)
        assertTrue(state.processes <= 1, "never more than the pool's size: ${state.processes}")
        assertEquals(listOf("second"), (state.requests as Array<dynamic>).map { it.accountLabel as String })
    }

    @Test
    fun a_stop_drops_the_trackers_queued_request_and_leaves_its_journal_on_disk() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("hang-after-connect"), "size" to 1, "sessionDeadlineMs" to 60_000)
        val first = tracker(pool, label = "first")
        val secondDir = tempDir()
        val second = tracker(pool, label = "second", dataDir = secondDir)
        ready(first)
        ready(second)
        cycle(first).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        cycle(second).catch { }
        waitFor { events("ProofQueued").any { it.accountLabel == "second" } }
        val journal = filesUnder(secondDir)
        assertTrue(journal.isNotEmpty(), "the second tracker kept its loop state on disk")

        stop(second).await()

        assertEquals(listOf("second"), events("ProofCancelled").map { it.accountLabel as String })
        assertTrue(outcomes().none { it.failure?.cause == "cancelled" }, "a queued request was never running: $seen")
        val state = proverPoolState(pool)
        assertEquals(listOf(1, 0), listOf(state.running, state.queued), "the first tracker's proof runs on")
        assertEquals(listOf("first"), (state.requests as Array<dynamic>).map { it.accountLabel as String })
        assertEquals(journal, filesUnder(secondDir), "stop leaves the journal on disk as it was")
    }

    private val noDeals = """{"activeTracking":[],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}"""

    private fun dealWithDeadline(deadline: String) {
        dealToProve()
        backend.heartbeatBody = backend.heartbeatBody.replace(""""role":"seller"""", """"role":"seller","deadlineTime":"$deadline"""")
    }

    private fun requestsOf(pool: Any): List<dynamic> = (proverPoolState(pool).requests as Array<dynamic>).toList()

    @Test
    fun a_deal_that_leaves_tracking_while_its_proof_runs_kills_the_prover_frees_the_slot_and_reports_it_cancelled() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("hang-after-connect"), "size" to 1, "sessionDeadlineMs" to 60_000)
        val handle = tracker(pool, label = "first")
        ready(handle)
        cycle(handle).catch { }
        waitFor { proverPoolState(pool).running == 1 }

        backend.heartbeatBody = noDeals
        host.advance(2.minutes)
        cycle(handle).await()

        waitFor { events("ProofCancelled").isNotEmpty() }
        assertEquals(listOf("first"), events("ProofCancelled").map { it.accountLabel as String })
        waitFor { proverPoolState(pool).running == 0 }
        assertEquals(emptyList(), requestsOf(pool).map { it.dealId as String }, "no request is left in the pool")
        assertTrue(outcomes().none { it.failure == null }, "no proof is reported for an untracked deal: $seen")
    }

    @Test
    fun a_deal_that_leaves_tracking_while_its_request_is_queued_drops_it_and_never_spends_a_slot() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("hang-after-connect"), "size" to 1, "sessionDeadlineMs" to 60_000)
        val first = tracker(pool, label = "first")
        val second = tracker(pool, label = "second")
        ready(first)
        ready(second)
        cycle(first).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        cycle(second).catch { }
        waitFor { events("ProofQueued").any { it.accountLabel == "second" } }

        backend.heartbeatBody = noDeals
        host.advance(2.minutes)
        cycle(second).await()

        waitFor { events("ProofCancelled").any { it.accountLabel == "second" } }
        assertEquals(listOf("first"), requestsOf(pool).map { it.accountLabel as String }, "only the running request is left")
        assertTrue(events("ProofStarted").none { it.accountLabel == "second" }, "its slot was never spent")
    }

    @Test
    fun a_notary_that_stays_down_past_the_deadline_turns_the_request_failing_and_keeps_it_queued() = runTest {
        dealWithDeadline("2026-06-16T12:05:00Z")
        val pool = pool(fakeProverPackage("refuse-503"), "size" to 1, "nowMs" to { host.now.toEpochMilliseconds().toDouble() })
        val handle = tracker(pool, label = "first")
        ready(handle)
        cycle(handle).catch { }
        waitFor { proverPoolState(pool).notaryBackoffUntilMs != null }
        assertEquals(listOf("queued"), requestsOf(pool).map { it.state as String }, "before the deadline it is only retried")
        assertTrue(events("ProofFailing").isEmpty())

        host.advance(10.minutes)
        waitFor { events("ProofFailing").isNotEmpty() }

        assertEquals("deal-1", events("ProofFailing").first().dealId)
        assertEquals(listOf("failing"), requestsOf(pool).map { it.state as String }, "failing, and still in the pool")
        waitFor { outcomes().isNotEmpty() }
        assertEquals("upgrade_refused", outcomes().first().failure.type, "onProofOutcome heard the failure")
    }

    @Test
    fun a_notary_that_refuses_the_upgrade_lets_the_report_go_out_unproven_while_the_proof_is_retried() = runTest {
        dealWithDeadline("2026-06-16T18:00:00Z")
        val pool = pool(fakeProverPackage("refuse-503"), "size" to 1, "nowMs" to { host.now.toEpochMilliseconds().toDouble() })
        val handle = tracker(pool, label = "first")
        ready(handle)
        cycle(handle).catch { }
        waitFor { proverPoolState(pool).notaryBackoffUntilMs != null }
        assertTrue(backend.requested.none { it.endsWith("/trade-events") }, "the first cycle waits for the proof")

        host.advance(2.minutes)
        cycle(handle).await()

        assertEquals(1, backend.requested.count { it.endsWith("/trade-events") }, "an attempt failed: the report goes out unproven")
        val state = requestsOf(pool).single().state as String
        assertTrue(state == "queued" || state == "proving", "and the proof is still retried, long before its deadline: $state")
    }

    @Test
    fun a_failure_retrying_cannot_mend_after_the_deadline_ends_the_request_and_the_next_cycle_asks_again() = runTest {
        dealWithDeadline("2026-06-16T12:05:00Z")
        val pool = pool(fakeProverPackage("fail-other-late"), "size" to 1, "nowMs" to { host.now.toEpochMilliseconds().toDouble() })
        val handle = tracker(pool, label = "first")
        ready(handle)
        cycle(handle).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        host.advance(10.minutes)
        waitFor { outcomes().isNotEmpty() }

        host.advance(2.minutes)
        cycle(handle).await()

        waitFor { events("ProofQueued").size == 2 }
        assertEquals(listOf("deal-1", "deal-1"), events("ProofQueued").map { it.dealId as String })
        assertTrue(events("ProofFailing").isEmpty(), "a failure that cannot be mended is not held as failing")
    }

    /** Every file under [dir], by its path relative to it, with its content. */
    private fun filesUnder(dir: String, prefix: String = ""): Map<String, String> {
        val found = mutableMapOf<String, String>()
        val entries = nodeFs.readdirSync(join(dir, prefix), js("({withFileTypes: true})")).unsafeCast<Array<dynamic>>()
        for (entry in entries) {
            val name = join(prefix, entry.name as String)
            if (entry.isDirectory() as Boolean) {
                found += filesUnder(dir, name)
            } else {
                found[name] = nodeFs.readFileSync(join(dir, name), "utf8") as String
            }
        }
        return found
    }

    @Test
    fun two_trackers_on_a_pool_of_one_never_run_two_proofs_at_once() = runTest {
        dealToProve()
        val pool = pool(fakeProverPackage("prove"), "size" to 1)
        val a = tracker(pool, label = "a")
        val b = tracker(pool, label = "b")
        ready(a)
        ready(b)
        val runs = listOf(cycle(a), cycle(b))
        var peakProcesses = 0
        var peakRunning = 0
        waitFor {
            val state = proverPoolState(pool)
            peakProcesses = maxOf(peakProcesses, state.processes as Int)
            peakRunning = maxOf(peakRunning, state.running as Int)
            outcomes().size == 2
        }
        runs.forEach { it.await() }
        assertTrue(peakProcesses <= 1 && peakRunning <= 1, "processes $peakProcesses, running $peakRunning")
        assertTrue(outcomes().all { it.failure == null }, "$seen")
    }

    @Test
    fun the_first_cycle_after_start_waits_for_the_start_delay() = runTest {
        val handle = tracker(null, startDelayMs = 600)
        ready(handle)
        val before = backend.requested.count { it.endsWith("/p2p/ext/heartbeat") }
        start(handle)
        val clock = TimeSource.Monotonic.markNow()
        cycle(handle).await()
        assertTrue(clock.elapsedNow() >= 550.milliseconds, "the cycle ran after ${clock.elapsedNow()}")
        assertTrue(backend.requested.count { it.endsWith("/p2p/ext/heartbeat") } > before, "and then it heartbeated")
    }

    @Test
    fun switching_steam_writes_on_a_running_tracker_takes_effect_at_the_next_directive_without_a_restart() = runTest {
        val createLease = """
            {"activeTracking":[{"dealId":"deal-1","watch":["GetTradeOffer"],"role":"seller"}],
             "directives":[{"directiveId":"dir-1","action":"create_offer","dealId":"deal-1","partnerSteamId":"$OTHER_STEAM_ID",
               "assetIds":["asset-7"],"tradeToken":"tok","contextId":2}],
             "ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}
        """.trimIndent()
        val handle = tracker(null)
        ready(handle)
        cycle(handle).await()

        setSteamWrites(handle, false)
        backend.heartbeatBody = createLease
        host.advance(2.minutes)
        cycle(handle).await()
        assertEquals(emptyList(), backend.steamRequests(), "refused while off")
        assertEquals(reasons().offerWritesDisabled, events("DirectiveDropped").single().reason)
        assertTrue(backend.requested.count { it.endsWith("/p2p/ext/heartbeat") } >= 2, "the heartbeat went on")

        setSteamWrites(handle, true)
        host.advance(2.minutes)
        cycle(handle).await()
        assertEquals(listOf("POST /tradeoffer/new/send"), backend.steamRequests(), "allowed again, no restart")
    }

    @Test
    fun a_rate_guard_is_a_frozen_handle_with_a_plain_state_and_a_tracker_takes_it() = runTest {
        val guard = createRateGuard()
        assertTrue(js("Object.isFrozen")(guard) as Boolean)
        assertEquals(
            mapOf("answers" to "number", "inFlight" to "number", "holdUntilMs" to "null"),
            shapeOf(rateGuardState(guard)),
        )
        val options = host.options(tempDir())
        options.rateGuard = guard
        val handle = createHeadlessTrackerForTest(options, backend.engine, idleScope()).also { handles += it }
        ready(handle)
        cycle(handle).await()
        assertTrue(backend.requested.any { it.endsWith("/p2p/ext/heartbeat") })
        assertEquals(0, rateGuardState(guard).inFlight)
        val foreign = host.options(tempDir())
        foreign.rateGuard = js("({})")
        assertTrue("rateGuard" in runCatching { createHeadlessTracker(foreign) }.exceptionOrNull()?.message.orEmpty())
    }

    private suspend fun refusal(block: suspend () -> Any): String = runCatching { block() }.exceptionOrNull()?.message.orEmpty()

    @Test
    fun a_second_open_tracker_with_the_label_of_one_on_the_same_pool_is_refused_naming_accountLabel() = runTest {
        val pool = pool(fakeProverPackage("prove"))
        tracker(pool, label = "acct-1")

        val refused = refusal { tracker(pool, label = "acct-1") }

        assertTrue("accountLabel" in refused, "refused as `$refused`")
    }

    @Test
    fun two_trackers_that_leave_the_label_unset_on_one_pool_refuse_the_second() = runTest {
        val pool = pool(fakeProverPackage("prove"))
        tracker(pool)

        assertTrue("accountLabel" in refusal { tracker(pool) })
    }

    @Test
    fun a_label_is_free_again_after_stop_of_the_tracker_that_held_it() = runTest {
        val pool = pool(fakeProverPackage("prove"))
        val first = tracker(pool, label = "acct-1")
        stop(first).await()

        tracker(pool, label = "acct-1")
    }

    @Test
    fun the_same_label_on_two_different_pools_is_allowed() = runTest {
        tracker(pool(fakeProverPackage("prove")), label = "acct-1")
        tracker(pool(fakeProverPackage("prove")), label = "acct-1")
    }

    @Test
    fun trackers_without_a_pool_may_share_a_label() = runTest {
        tracker(null, label = "acct-1")
        tracker(null, label = "acct-1")
    }

    @Test
    fun a_tracker_whose_notaryUrl_differs_from_the_pools_is_refused_naming_notaryUrl() = runTest {
        val pool = pool(fakeProverPackage("prove"))
        val options = host.options(tempDir())
        options.proverPool = pool
        options.notaryUrl = "ws://other-notary.test/v1/notarize"

        val refused = refusal { createHeadlessTrackerForTest(options, backend.engine, idleScope()).also { handles += it } }

        assertTrue("notaryUrl" in refused, "refused as `$refused`")
    }

    @Test
    fun a_tracker_without_a_pool_keeps_any_notaryUrl() = runTest {
        val options = host.options(tempDir())
        options.notaryUrl = "ws://other-notary.test/v1/notarize"

        createHeadlessTrackerForTest(options, backend.engine, idleScope()).also { handles += it }
    }
}
