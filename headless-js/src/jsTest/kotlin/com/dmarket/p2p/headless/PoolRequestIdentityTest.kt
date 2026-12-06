package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.tempDir
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * T33 (review 2026-12-05 R07, R08): every proof request a real tracker makes enters the pool's queue at once, with its
 * deal's deadline, so the earliest deadline is served first (P2, P11) and `stop` cancels every queued request.
 */
class PoolRequestIdentityTest {
    private val host = TestHost()
    private val handles = mutableListOf<Any>()
    private val pools = mutableListOf<Any>()
    private val events = mutableListOf<dynamic>()
    private val gate = CompletableDeferred<Unit>()

    @AfterTest
    fun stopAll() {
        gate.complete(Unit)
        handles.forEach { runCatching { stop(it) } }
        pools.forEach { runCatching { closeProverPool(it) } }
    }

    private fun heartbeat(vararg deals: Triple<String, String, String>): String {
        val tracking = deals.joinToString(",") { (id, offerId, deadline) ->
            """{"dealId":"$id","steamOfferId":"$offerId","watch":["GetTradeOffer"],"proofRequired":true,"role":"seller","deadlineTime":"$deadline"}"""
        }
        return """{"activeTracking":[$tracking],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}"""
    }

    private val offer = """{"response":{"offer":{"tradeofferid":"555","accountid_other":1,"trade_offer_state":3,
        "time_created":1,"time_updated":2}}}"""

    private fun engine(heartbeat: String) = MockEngine { request ->
        val path = request.url.encodedPath
        val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        when {
            path.endsWith("/p2p/ext/heartbeat") -> respond(heartbeat, headers = json)
            path.endsWith("/p2p/ext/notary") -> respond("""{"dealId":"deal-1","verified":true}""", headers = json)
            path.endsWith("/IEconService/GetTradeOffer/v1/") -> respond(offer, headers = json)
            else -> respond("""{"response":{}}""", headers = json)
        }
    }

    private suspend fun tracker(heartbeat: String, label: String, pool: Any): Any {
        val options = host.options(tempDir())
        options.accountLabel = label
        options.proverPool = pool
        val onEvent = options.onEvent
        options.onEvent = { json: String ->
            onEvent(json)
            events.add(js("JSON.parse")(json))
        }
        val handle = createHeadlessTrackerForTest(options, engine(heartbeat), idleScope()).also { handles += it }
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken()).await()
        return handle
    }

    private suspend fun waitFor(timeout: Duration = 10.seconds, what: () -> Boolean) = waitFor("condition", timeout, what)

    private suspend fun waitFor(name: String, timeout: Duration, what: () -> Boolean) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        while (!what()) {
            check(started.elapsedNow() < timeout) {
                "timed out: $name; pool ${js("JSON.stringify")(
                    pools.firstOrNull()?.let {
                        proverPoolState(it)
                    },
                )} events ${events.map { it.event }}"
            }
            delay(20.milliseconds)
        }
    }

    private fun queuedOf(pool: Any, label: String): List<dynamic> =
        (proverPoolState(pool).requests as Array<dynamic>).filter { it.accountLabel == label && it.state == "queued" }

    private suspend fun busyPool(): Any {
        val o: dynamic = js("({})")
        o.size = 1
        o.sessionDeadlineMs = 60_000
        val pool = createProverPoolForTest(o, fakeProverPackage("hang-after-connect")).also { pools += it }
        val blocker = tracker(heartbeat(Triple("blocker", "555", "2026-06-17T00:00:00Z")), "blocker", pool)
        cycle(blocker).catch { }
        waitFor { proverPoolState(pool).running == 1 }
        return pool
    }

    private val late = Triple("deal-late", "555", "2026-06-16T18:00:00Z")
    private val early = Triple("deal-early", "556", "2026-06-16T13:00:00Z")

    @Test
    fun a_trackers_two_requests_both_wait_in_the_pool_and_the_earlier_deadline_is_first() = runTest {
        val pool = busyPool()
        val second = tracker(heartbeat(late, early), "second", pool)

        cycle(second).catch { }
        waitFor { queuedOf(pool, "second").size == 2 }

        val queued = queuedOf(pool, "second").sortedBy { it.position as Int }
        assertEquals(listOf("deal-early", "deal-late"), queued.map { it.dealId as String }, "earliest deadline first")
        assertEquals(listOf(1, 2), queued.map { it.position as Int })
        assertEquals(
            listOf("2026-06-16T13:00:00Z", "2026-06-16T18:00:00Z"),
            queued.map { kotlin.time.Instant.fromEpochMilliseconds((it.deadlineMs as Double).toLong()).toString() },
            "the deal's own deadline",
        )
        assertEquals(2, (trackerState(second).proofs as Array<dynamic>).size, "both show in the tracker's state")
    }

    @Test
    fun a_stop_cancels_every_request_of_the_tracker_queued_in_the_pool() = runTest {
        val pool = busyPool()
        val second = tracker(heartbeat(late, early), "second", pool)
        cycle(second).catch { }
        waitFor { queuedOf(pool, "second").size == 2 }

        stop(second).await()

        val cancelled = events.filter { it.event == "ProofCancelled" && it.accountLabel == "second" }
        assertEquals(setOf("deal-early", "deal-late"), cancelled.map { it.dealId as String }.toSet())
    }

    @Test
    fun a_backend_mark_waits_in_the_pool_as_a_hold_expiry_request_with_the_deals_deadline() = runTest {
        val pool = busyPool()
        val marked = """{"activeTracking":[{"dealId":"deal-hold","steamOfferId":"555","watch":["GetTradeStatus"],
            "proofRequired":true,"role":"seller","deadlineTime":"2026-06-16T13:00:00Z","steamTradeId":"744935517744884653",
            "proveAfter":"2020-01-01T00:00:00Z"}],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}"""
        val second = tracker(marked, "second", pool)

        cycle(second).catch { }
        waitFor { queuedOf(pool, "second").any { it.kind == "hold_expiry" } }

        val request = queuedOf(pool, "second").single { it.kind == "hold_expiry" }
        assertEquals("deal-hold", request.dealId as String)
        assertEquals(
            "2026-06-16T13:00:00Z",
            kotlin.time.Instant.fromEpochMilliseconds((request.deadlineMs as Double).toLong()).toString(),
            "the deal's own deadline",
        )
    }
}
