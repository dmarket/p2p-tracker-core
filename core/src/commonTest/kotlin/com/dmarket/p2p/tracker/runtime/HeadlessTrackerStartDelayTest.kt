package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.credential.marketplace.KeyChange
import com.dmarket.p2p.tracker.credential.marketplace.TradingKeyPushResult
import com.dmarket.p2p.tracker.model.marketplace.TradingApiKey
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import com.dmarket.p2p.tracker.port.host.EventObserver
import com.dmarket.p2p.tracker.port.marketplace.Ed25519Signer
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.steamAccessToken
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The staggered start through the real tracker and a DMarket stub, with the tracker's own scope running: no heartbeat
 * goes out before `start`, and the first one waits for the delay counted from `start`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeadlessTrackerStartDelayTest {
    private val clock = FakeClock()
    private val token = steamAccessToken(STEAM_ID, clock.now() + 24.hours)
    private val requests = mutableListOf<HttpRequestData>()

    private class MemoryStore : DeviceKeyValueStore {
        private val entries = mutableMapOf<String, String>()

        override suspend fun get(key: String): String? = entries[key]

        override suspend fun set(key: String, value: String) {
            entries[key] = value
        }

        override suspend fun remove(key: String) {
            entries.remove(key)
        }
    }

    private val engine = MockEngine { request ->
        requests += request
        respond(
            """{"activeTracking":[],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}""",
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
    }

    // The tracker's scope runs on a scheduler of its own that only this test advances. runTest's scheduler would race
    // ahead whenever the body waits in real time for the stub, and the delays under test would pass unseen.
    private val scheduler = TestCoroutineScheduler()
    private val trackerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))

    @AfterTest
    fun stopTracker() = trackerScope.cancel()

    private fun tracker(startDelay: Duration) = HeadlessTracker(
        platform = HeadlessPlatform({ MemoryStore() }, clock, EventObserver { }, engine, { _: TradingApiKey -> Ed25519Signer { it } }),
        scope = trackerScope,
        baseUrl = "https://gateway.test",
        random = Random(7),
        startDelay = startDelay,
    )

    private fun heartbeats() = requests.count { it.url.encodedPath.endsWith("/p2p/ext/heartbeat") }

    /**
     * Runs what is due in the tracker's virtual time, then lets the engine's own coroutines finish in real time: the
     * stub answers on the engine's dispatcher, so a request launched is counted a moment later. Returns once no new
     * request has come for a few real milliseconds.
     */
    private suspend fun settle() {
        scheduler.runCurrent()
        var stable = 0
        var seen = -1
        while (stable < SETTLED_CHECKS) {
            withContext(Dispatchers.Default) { delay(SETTLE_STEP_MS) }
            scheduler.runCurrent()
            if (requests.size == seen) stable++ else stable = 0
            seen = requests.size
        }
    }

    private suspend fun pass(by: Duration) {
        clock.advance(by)
        scheduler.advanceTimeBy(by)
        settle()
    }

    @Test
    fun a_push_before_start_sends_no_heartbeat_until_start_plus_the_delay() = runTest {
        val tracker = tracker(startDelay = 60.seconds)
        assertIs<TradingKeyPushResult.Held>(tracker.pushTradingApiKey(PUBLIC_KEY, SECRET_SEED))
        tracker.pushSteamToken(token)
        settle()
        assertEquals(0, heartbeats(), "a push before start must not run a cycle")

        pass(30.seconds)
        assertEquals(0, heartbeats(), "the delay is counted from start, not from the push")

        tracker.start()
        settle()
        assertEquals(0, heartbeats(), "start itself waits for its slot")
        pass(59.seconds)
        assertEquals(0, heartbeats(), "one second short of start + delay")
        pass(1.seconds)
        assertEquals(1, heartbeats(), "the first heartbeat at start + delay")
    }

    @Test
    fun a_replaced_key_before_start_runs_no_cycle() = runTest {
        val tracker = tracker(startDelay = 60.seconds)
        tracker.pushTradingApiKey(PUBLIC_KEY, SECRET_SEED)
        tracker.pushSteamToken(token)
        val replaced = tracker.pushTradingApiKey(OTHER_PUBLIC_KEY, SECRET_SEED, checked = true)
        assertEquals(KeyChange.REPLACED, assertIs<TradingKeyPushResult.Held>(replaced).change)
        settle()
        assertEquals(0, heartbeats())
    }

    @Test
    fun a_push_after_start_inside_the_delay_does_not_jump_the_slot() = runTest {
        val tracker = tracker(startDelay = 60.seconds)
        tracker.start()
        settle()
        pass(10.seconds)
        tracker.pushTradingApiKey(PUBLIC_KEY, SECRET_SEED)
        tracker.pushSteamToken(token)
        settle()
        assertEquals(0, heartbeats(), "a push inside the delay waits for the first-cycle slot")
        pass(49.seconds)
        assertEquals(0, heartbeats())
        pass(1.seconds)
        assertEquals(1, heartbeats())
    }

    @Test
    fun start_with_a_zero_delay_overrides_the_create_delay_and_heartbeats_at_once() = runTest {
        val tracker = tracker(startDelay = 60.seconds)
        tracker.pushTradingApiKey(PUBLIC_KEY, SECRET_SEED)
        tracker.pushSteamToken(token)
        tracker.start(startDelay = Duration.ZERO)
        settle()
        assertEquals(1, heartbeats(), "the start option replaces the create option")
    }

    @Test
    fun start_counts_its_own_delay_from_the_call() = runTest {
        val tracker = tracker(startDelay = Duration.ZERO)
        tracker.pushTradingApiKey(PUBLIC_KEY, SECRET_SEED)
        tracker.pushSteamToken(token)
        tracker.start(startDelay = 20.seconds)
        settle()
        assertEquals(0, heartbeats())
        pass(19.seconds)
        assertEquals(0, heartbeats())
        pass(1.seconds)
        assertEquals(1, heartbeats())
    }

    private companion object {
        const val SETTLE_STEP_MS = 20L
        const val SETTLED_CHECKS = 4
        const val STEAM_ID = "76561198000000001"
        const val PUBLIC_KEY = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        const val OTHER_PUBLIC_KEY = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        const val SECRET_SEED = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    }
}
