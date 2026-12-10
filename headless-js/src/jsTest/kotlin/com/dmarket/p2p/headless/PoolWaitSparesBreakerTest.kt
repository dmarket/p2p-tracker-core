package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.stat
import com.dmarket.p2p.headless.node.tempDir
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A proof that waited in a real pool and never started (refused when its slot came, or dropped when the pool closed)
 * is not a prover failure: the tracker's notary breaker stays as it was. Real pool, real child process, production
 * proof adapter; the breaker's persisted row (`tracker_notary_proof_throttle`) is what is read.
 */
class PoolWaitSparesBreakerTest {
    private val host = TestHost()
    private val handles = mutableListOf<Any>()
    private val pools = mutableListOf<Any>()
    private val events = mutableListOf<dynamic>()

    @AfterTest
    fun stopAll() {
        handles.forEach { runCatching { stop(it) } }
        pools.forEach { runCatching { closeProverPool(it) } }
    }

    private fun heartbeat(dealId: String) =
        """{"activeTracking":[{"dealId":"$dealId","steamOfferId":"555","watch":["GetTradeOffer"],"proofRequired":true,"role":"seller"}],
            "directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}"""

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

    private suspend fun tracker(dealId: String, label: String, dataDir: String, pool: Any): Any {
        val options = host.options(dataDir)
        options.accountLabel = label
        options.proverPool = pool
        val onEvent = options.onEvent
        options.onEvent = { json: String ->
            onEvent(json)
            events.add(js("JSON.parse")(json))
        }
        val handle = createHeadlessTrackerForTest(options, engine(heartbeat(dealId)), idleScope()).also { handles += it }
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken()).await()
        return handle
    }

    private suspend fun waitFor(what: String, timeout: Duration = 10.seconds, check: () -> Boolean) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        while (!check()) {
            check(started.elapsedNow() < timeout) { "timed out: $what; events ${events.map { it.event }}" }
            delay(20.milliseconds)
        }
    }

    /** A size-1 pool whose one slot a hanging proof of another tracker holds. */
    private suspend fun busyPool(): Any {
        val o: dynamic = js("({})")
        o.size = 1
        o.sessionDeadlineMs = 60_000
        o.nowMs = { host.now.toEpochMilliseconds().toDouble() }
        val pool = createProverPoolForTest(o, fakeProverPackage("hang-after-connect")).also { pools += it }
        val blocker = tracker("blocker", "blocker", tempDir(), pool)
        cycle(blocker).catch { }
        waitFor("the blocker's proof running") { proverPoolState(pool).running == 1 }
        return pool
    }

    private suspend fun throttleRowExists(dataDir: String): Boolean =
        runCatching { stat(join(join(dataDir, STEAM_ID), "tracker_notary_proof_throttle")).await() }.isSuccess

    private suspend fun waitingTracker(pool: Any, dataDir: String): Any {
        val waiting = tracker("deal-waiting", "waiting", dataDir, pool)
        cycle(waiting).catch { }
        waitFor("the request queued behind the blocker") { proverPoolState(pool).queued == 1 }
        return waiting
    }

    private fun proofFailed(dealId: String) = events.any { it.event == "ProofFailed" && it.dealId == dealId }

    @Test
    fun a_request_refused_when_its_slot_comes_after_a_long_wait_leaves_the_breaker_unchanged() = runTest {
        val pool = busyPool()
        val dataDir = tempDir()
        waitingTracker(pool, dataDir)

        // The wait outlasts the token's life, so the grant's check refuses; the blocker leaving frees the slot.
        host.advance(25.hours)
        stop(handles.first()).await()
        waitFor("the refused request to fail in the tracker") { proofFailed("deal-waiting") }

        assertFalse(throttleRowExists(dataDir), "waiting for a slot is not a prover failure: the breaker has no row")
        assertEquals(0, proverPoolState(pool).queued)
    }

    @Test
    fun a_request_dropped_when_the_pool_closes_after_a_long_wait_leaves_the_breaker_unchanged() = runTest {
        val pool = busyPool()
        val dataDir = tempDir()
        waitingTracker(pool, dataDir)

        host.advance(2.hours)
        closeProverPool(pool).await()
        waitFor("the dropped request to fail in the tracker") { proofFailed("deal-waiting") }

        assertFalse(throttleRowExists(dataDir), "being dropped while waiting is not a prover failure: the breaker has no row")
    }
}
