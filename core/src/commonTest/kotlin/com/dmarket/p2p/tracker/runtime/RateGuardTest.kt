package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.port.host.Clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class RateGuardTest {
    @Test
    fun four_hundred_trackers_against_a_gateway_that_answers_429_see_at_most_forty_answers_in_any_ten_seconds() = runTest {
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val guard = RateGuard(clock)
        val quietFrom = 120_000L
        val starts = mutableListOf<Long>()
        val answers = mutableListOf<Long>()
        val resumed = mutableListOf<Long>()

        val trackers = (1..400).map {
            async {
                while (true) {
                    try {
                        guard.guarded {
                            starts += testScheduler.currentTime
                            delay(50.milliseconds)
                            if (testScheduler.currentTime < quietFrom) {
                                answers += testScheduler.currentTime
                                throw RateLimitedException(retryAfterSeconds = 30)
                            }
                        }
                        resumed += testScheduler.currentTime
                        break
                    } catch (_: RateLimitedException) {
                        // The tracker's own backoff is not under test: it asks again at once, the worst case for the guard.
                    }
                }
            }
        }
        trackers.awaitAll()

        assertTrue(answers.isNotEmpty())
        // Requests already out before the first 429 was heard are not capped (review 2026-12-05 R36): the cap holds
        // for what starts after it, so windows are counted from the first answer's successors.
        val firstAnswer = answers.min()
        for (at in answers.filter { it > firstAnswer }) {
            val inWindow = answers.count { it >= at && it < at + 10_000 }
            assertTrue(inWindow <= RateGuard.MAX_IN_WINDOW, "$inWindow answers with status 429 within 10 s of $at")
        }
        // The 21st answer holds every tracker's requests until the longest Retry-After: none starts in between.
        val held = answers.sorted()[RateGuard.HOLD_ABOVE]
        assertEquals(emptyList(), starts.filter { it > held && it < held + 30_000 }, "a request went out during the hold")
        assertEquals(400, resumed.size, "every tracker got through once the gateway stopped answering 429")
        assertTrue(resumed.all { it >= quietFrom }, "requests resume only after the gateway is quiet")
        assertEquals(0, guard.state().inFlight)
    }

    @Test
    fun below_the_threshold_nothing_is_held() = runTest {
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val guard = RateGuard(clock)
        repeat(RateGuard.HOLD_ABOVE) {
            runCatching { guard.guarded<Unit> { throw RateLimitedException(retryAfterSeconds = 60) } }
        }
        assertEquals(RateGuard.HOLD_ABOVE, guard.state().answers)
        assertNull(guard.state().holdUntil)
        val started = testScheduler.currentTime
        guard.guarded { }
        assertEquals(started, testScheduler.currentTime, "the request went out at once")
        // The 21st holds, until the longest Retry-After in the window; the window itself forgets the answers after ten seconds.
        runCatching { guard.guarded<Unit> { throw RateLimitedException(retryAfterSeconds = 15) } }
        assertEquals(Instant.fromEpochMilliseconds(started + 60_000), guard.state().holdUntil)
        delay(16.seconds)
        assertEquals(0, guard.state().answers)
        assertEquals(Instant.fromEpochMilliseconds(started + 60_000), guard.state().holdUntil, "the hold outlasts the window")
        delay(45.seconds)
        assertNull(guard.state().holdUntil)
    }

    @Test
    fun with_no_429_in_the_window_sixty_slow_requests_all_go_out_at_once() = runTest {
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val guard = RateGuard(clock)
        val starts = mutableListOf<Long>()

        (1..60).map {
            async {
                guard.guarded {
                    starts += testScheduler.currentTime
                    delay(30.seconds)
                }
            }
        }.awaitAll()

        assertEquals(60, starts.size)
        assertEquals(setOf(0L), starts.toSet(), "no request was held behind a cap while no 429 was seen")
    }
}
