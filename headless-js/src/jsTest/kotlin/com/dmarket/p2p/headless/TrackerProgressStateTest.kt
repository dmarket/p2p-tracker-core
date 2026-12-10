package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.tempDir
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * `trackerState` publishes the cycle's progress and this tracker's proof requests (AC-21): what the SDK's stall watchdog
 * reads to tell a stalled cycle from a proof wait. Cycle timestamps run on the tracker's clock (`nowMs`).
 */
class TrackerProgressStateTest {
    private val host = TestHost()
    private val handles = mutableListOf<Any>()
    private val pools = mutableListOf<Any>()
    private val gate = CompletableDeferred<Unit>()
    private val drivers = mutableListOf<CoroutineScope>()

    @AfterTest
    fun stopAll() {
        gate.complete(Unit)
        // A driver's wake timer keeps the test process alive: `stop` cancels the tracker's own scope, not the one a test lent it.
        drivers.forEach { it.cancel() }
        handles.forEach { runCatching { stop(it) } }
        pools.forEach { runCatching { closeProverPool(it) } }
    }

    private val dealHeartbeat = """
        {"activeTracking":[{"dealId":"deal-1","steamOfferId":"555","watch":["GetTradeOffer"],"proofRequired":true,"role":"seller"}],
         "directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}
    """.trimIndent()
    private val offer = """{"response":{"offer":{"tradeofferid":"555","accountid_other":1,"trade_offer_state":3,
        "time_created":1,"time_updated":2}}}"""

    /** A DMarket and Steam mock whose every request waits on [gate] once [hang] is set, or throws once [fail] is set. */
    private class Controlled(val heartbeat: String, val offer: String, val gate: CompletableDeferred<Unit>) {
        var hang = false
        var fail = false
        val engine = MockEngine { request ->
            if (fail) throw IllegalStateException("simulated unexpected error")
            if (hang) gate.await()
            val path = request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                path.endsWith("/p2p/ext/heartbeat") -> respond(heartbeat, headers = json)
                path.endsWith("/p2p/ext/notary") -> respond("""{"dealId":"deal-1","verified":true}""", headers = json)
                path.endsWith("/IEconService/GetTradeOffer/v1/") -> respond(offer, headers = json)
                else -> respond("""{"response":{}}""", headers = json)
            }
        }
    }

    private suspend fun pool(mode: String, vararg fields: Pair<String, Any>): Any {
        val o: dynamic = js("({})")
        fields.forEach { (key, value) -> o[key] = value }
        return createProverPoolForTest(o, fakeProverPackage(mode)).also { pools += it }
    }

    private suspend fun tracker(
        backend: Controlled,
        label: String = "acct-1",
        pool: Any? = null,
        scope: CoroutineScope = idleScope(),
    ): Any {
        val options = host.options(tempDir())
        options.accountLabel = label
        if (pool != null) options.proverPool = pool
        val handle = createHeadlessTrackerForTest(options, backend.engine, scope).also { handles += it }
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken()).await()
        return handle
    }

    private fun running(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { drivers += it }

    private fun controlled(heartbeat: String = """{"activeTracking":[],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}""") =
        Controlled(heartbeat, offer, gate)

    private fun nowMs(): Double = host.now.toEpochMilliseconds().toDouble()

    private suspend fun waitFor(timeout: Duration = 10.seconds, what: () -> Boolean) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        while (!what()) {
            check(started.elapsedNow() < timeout) { "timed out" }
            delay(20.milliseconds)
        }
    }

    @Test
    fun a_tracker_before_start_shows_its_label_and_no_cycle_progress() = runTest {
        val state = trackerState(tracker(controlled(), label = "acct-7.eu_1"))

        assertEquals("acct-7.eu_1", state.accountLabel)
        assertNull(state.cycleStartedAtMs)
        assertNull(state.lastCycleEndedAtMs)
        assertNull(state.nextCycleDueAtMs, "no driver yet")
        assertEquals(0, (state.proofs as Array<dynamic>).size)
        assertEquals("array", kindOf(state.proofs))
    }

    @Test
    fun a_finished_cycle_clears_the_start_and_stamps_the_end() = runTest {
        val handle = tracker(controlled())

        cycle(handle).await()

        val first = trackerState(handle)
        assertNull(first.cycleStartedAtMs, "between cycles")
        assertEquals(nowMs(), first.lastCycleEndedAtMs)

        host.advance(30.seconds)
        cycle(handle).await()
        assertEquals(nowMs(), trackerState(handle).lastCycleEndedAtMs, "the end moves with every cycle")
    }

    @Test
    fun a_cycle_that_throws_still_clears_the_start_and_stamps_the_end() = runTest {
        val backend = controlled()
        val handle = tracker(backend)
        backend.fail = true

        cycle(handle).catch { }.await()

        val state = trackerState(handle)
        assertNull(state.cycleStartedAtMs)
        assertEquals(nowMs(), state.lastCycleEndedAtMs, "ended by the throw")
    }

    @Test
    fun a_cycle_that_never_returns_keeps_its_start_set_and_a_queued_proof_stays_queued() = runTest {
        val pool = pool("hang-after-connect", "size" to 1, "sessionDeadlineMs" to 60_000)
        val first = tracker(Controlled(dealHeartbeat, offer, gate), label = "first", pool = pool)
        val backend = Controlled(dealHeartbeat, offer, gate)
        val second = tracker(backend, label = "second", pool = pool)
        cycle(first).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        cycle(second).await()
        waitFor { proverPoolState(pool).queued == 1 }

        host.advance(10.seconds)
        val startedAt = nowMs()
        backend.hang = true
        cycle(second).catch { }
        waitFor { trackerState(second).cycleStartedAtMs != null }
        host.advance(6.minutes)
        delay(100)

        val state = trackerState(second)
        assertEquals(startedAt, state.cycleStartedAtMs, "the watchdog's signal: set and not moving")
        val proofs = state.proofs as Array<dynamic>
        assertEquals(listOf("second"), proofs.map { it.accountLabel as String }, "this tracker's request only")
        assertEquals(listOf("queued", "deal-1"), listOf(proofs.single().state, proofs.single().dealId))
        assertEquals(1, proverPoolState(pool).queued, "the hung cycle did not touch the request")
    }

    @Test
    fun proofs_show_this_trackers_requests_as_the_pool_shows_them() = runTest {
        val pool = pool("hang-after-connect", "size" to 1, "sessionDeadlineMs" to 60_000)
        val first = tracker(Controlled(dealHeartbeat, offer, gate), label = "first", pool = pool)
        val second = tracker(Controlled(dealHeartbeat, offer, gate), label = "second", pool = pool)
        cycle(first).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        cycle(second).await()
        waitFor { proverPoolState(pool).queued == 1 }

        val mine = trackerState(first).proofs as Array<dynamic>
        val theirs = trackerState(second).proofs as Array<dynamic>

        assertEquals(listOf("proving"), mine.map { it.state as String })
        assertEquals(listOf("first"), mine.map { it.accountLabel as String })
        assertEquals(listOf("queued"), theirs.map { it.state as String })
        assertEquals(listOf("second"), theirs.map { it.accountLabel as String })
        assertEquals(
            shapeOf((proverPoolState(pool).requests as Array<dynamic>).first()),
            shapeOf(mine.single()),
            "the same ProofRequestState the pool shows",
        )
    }

    @Test
    fun a_started_tracker_publishes_when_its_next_cycle_is_due() = runTest {
        val handle = tracker(controlled(), scope = running())

        start(handle)
        waitFor { trackerState(handle).nextCycleDueAtMs != null }

        val due = trackerState(handle).nextCycleDueAtMs as Double
        assertTrue(due >= nowMs(), "due $due is not in the past of ${nowMs()}")
        assertTrue(due <= nowMs() + 15.minutes.inWholeMilliseconds, "within the longest wake: $due")
    }

    @Test
    fun the_tracker_state_has_the_cycle_progress_fields_in_its_shape() = runTest {
        val shape = shapeOf(trackerState(tracker(controlled())))

        assertEquals(
            mapOf(
                "accountLabel" to "string",
                "cycleStartedAtMs" to "null",
                "lastCycleEndedAtMs" to "null",
                "nextCycleDueAtMs" to "null",
                "proofs" to "array",
            ),
            shape.filterKeys { it in setOf("accountLabel", "cycleStartedAtMs", "lastCycleEndedAtMs", "nextCycleDueAtMs", "proofs") },
        )
    }

    @Test
    fun the_package_types_declare_the_cycle_progress_fields() = runTest {
        val types = distributed("index.d.ts")
        val body = types.substringAfter("export interface TrackerState {").substringBefore("\n}")
        for (declaration in listOf(
            "readonly accountLabel: string;",
            "readonly cycleStartedAtMs: number | null;",
            "readonly lastCycleEndedAtMs: number | null;",
            "readonly nextCycleDueAtMs: number | null;",
            "readonly proofs: readonly ProofRequestState[];",
        )) {
            assertTrue(declaration in body, "TrackerState in index.d.ts lacks `$declaration`")
        }
    }

    @Test
    fun right_after_start_the_next_cycle_is_due_at_start_plus_the_start_delay() = runTest {
        val options = host.options(tempDir())
        options.startDelayMs = 60_000
        val handle = createHeadlessTrackerForTest(options, controlled().engine, running()).also { handles += it }
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken()).await()
        val startedAt = nowMs()

        start(handle)

        assertEquals(startedAt + 60_000, trackerState(handle).nextCycleDueAtMs, "the stagger is visible to the watchdog")
    }

    @Test
    fun the_start_option_replaces_the_create_delay_and_is_counted_from_the_call() = runTest {
        val options = host.options(tempDir())
        options.startDelayMs = 60_000
        val handle = createHeadlessTrackerForTest(options, controlled().engine, running()).also { handles += it }
        val startedAt = nowMs()

        start(handle, js("({startDelayMs: 5000})"))

        assertEquals(startedAt + 5_000, trackerState(handle).nextCycleDueAtMs)
    }

    @Test
    fun with_no_start_delay_the_next_cycle_is_due_at_the_start_time() = runTest {
        val handle = tracker(controlled(), scope = running())
        val startedAt = nowMs()

        start(handle)

        assertEquals(startedAt, trackerState(handle).nextCycleDueAtMs)
    }
}
