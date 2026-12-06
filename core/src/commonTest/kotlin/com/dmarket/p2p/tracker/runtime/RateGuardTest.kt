package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.port.host.Clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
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
    fun with_no_429_in_the_window_sixty_slow_requests_put_forty_in_flight_and_the_rest_wait() = runTest {
        val guard = RateGuard(virtualClock())
        val starts = mutableListOf<Long>()

        val jobs = (1..60).map {
            async {
                guard.guarded {
                    starts += testScheduler.currentTime
                    delay(30.seconds)
                }
            }
        }
        runCurrent()

        assertEquals(RateGuard.MAX_IN_WINDOW, starts.size, "forty requests are in flight, the other twenty wait")
        assertEquals(RateGuard.MAX_IN_WINDOW, guard.state().inFlight)
        jobs.awaitAll()
        assertEquals(60, starts.size)
        assertEquals(0, guard.state().inFlight)
    }

    @Test
    fun a_hundred_requests_that_all_answer_429_never_put_more_than_forty_answers_in_any_ten_seconds() = runTest {
        val guard = RateGuard(virtualClock())
        val answers = mutableListOf<Long>()

        (1..100).map {
            async {
                runCatching {
                    guard.guarded<Unit> {
                        delay(50.milliseconds)
                        answers += testScheduler.currentTime
                        throw RateLimitedException(retryAfterSeconds = 2)
                    }
                }
            }
        }.awaitAll()

        assertEquals(100, answers.size)
        for (at in answers) {
            val inWindow = answers.count { it >= at && it < at + 10_000 }
            assertTrue(inWindow <= RateGuard.MAX_IN_WINDOW, "$inWindow answers with status 429 within 10 s of $at")
        }
    }

    @Test
    fun after_the_hold_only_as_many_requests_go_out_as_the_window_leaves_room_for() = runTest {
        val guard = RateGuard(virtualClock())
        repeat(35) { runCatching { guard.guarded<Unit> { throw RateLimitedException(retryAfterSeconds = 0) } } }
        assertEquals(35, guard.state().answers)
        assertNull(guard.state().holdUntil)

        val starts = mutableListOf<Long>()
        val jobs = (1..10).map {
            async {
                guard.guarded {
                    starts += testScheduler.currentTime
                    delay(60.seconds)
                }
            }
        }
        runCurrent()

        assertEquals(5, starts.size, "35 answers in the window leave room for five")
        jobs.awaitAll()
    }

    @Test
    fun the_cap_returns_to_forty_once_the_window_empties_with_no_success_needed() = runTest {
        val guard = RateGuard(virtualClock())
        repeat(30) { runCatching { guard.guarded<Unit> { throw RateLimitedException(retryAfterSeconds = 0) } } }
        delay(RateGuard.WINDOW + 1.seconds)
        assertEquals(0, guard.state().answers)

        val starts = mutableListOf<Long>()
        val jobs = (1..60).map {
            async {
                guard.guarded {
                    starts += testScheduler.currentTime
                    delay(30.seconds)
                }
            }
        }
        runCurrent()

        assertEquals(RateGuard.MAX_IN_WINDOW, starts.size, "no latch: forty go out although no request succeeded since the 429s")
        jobs.awaitAll()
    }

    // Twenty seeds, split in four so that each test fits the JS runner's per-test time limit.
    @Test
    fun over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_1_to_5() =
        runTest { randomSequencesStayWithinForty(1..5) }

    @Test
    fun over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_6_to_10() =
        runTest { randomSequencesStayWithinForty(6..10) }

    @Test
    fun over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_11_to_15() =
        runTest { randomSequencesStayWithinForty(11..15) }

    @Test
    fun over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_16_to_20() =
        runTest { randomSequencesStayWithinForty(16..20) }

    private suspend fun TestScope.randomSequencesStayWithinForty(seeds: IntRange) {
        for (seed in seeds) {
            val random = Random(seed)
            val guard = RateGuard(virtualClock())
            val answers = mutableListOf<Long>()
            var inFlight = 0
            var maxInFlight = 0

            (1..150).map {
                async {
                    delay(random.nextLong(0, 20_000))
                    runCatching {
                        guard.guarded {
                            inFlight++
                            maxInFlight = maxOf(maxInFlight, inFlight)
                            try {
                                delay(random.nextLong(1, 3_000))
                                if (random.nextInt(100) < 70) {
                                    answers += testScheduler.currentTime
                                    throw RateLimitedException(retryAfterSeconds = random.nextLong(0, 5))
                                }
                            } finally {
                                inFlight--
                            }
                        }
                    }
                }
            }.awaitAll()

            assertTrue(maxInFlight <= RateGuard.MAX_IN_WINDOW, "seed $seed: $maxInFlight in flight")
            for (at in answers) {
                val inWindow = answers.count { it >= at && it < at + 10_000 }
                assertTrue(inWindow <= RateGuard.MAX_IN_WINDOW, "seed $seed: $inWindow answers with status 429 within 10 s of $at")
            }
        }
    }

    private fun TestScope.virtualClock() = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
    }
}
