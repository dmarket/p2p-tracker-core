package com.dmarket.p2p.tracker.runtime

// Seven RateGuardTest cases drive hundreds of coroutines through the guard's window in virtual time: well under a second
// on a fast machine, up to 6 s at a quarter CPU, past mocha's 2 s default. kotlin.test has no per-test timeout and its
// test functions cannot see the mocha context, so this root hook gives exactly these cases, matched by full title, their
// own timeout (as EgressSessionTestTimeouts does). Every other test keeps the default.
@OptIn(ExperimentalStdlibApi::class)
@Suppress("DEPRECATION", "unused")
@EagerInitialization
private val rateGuardTestTimeouts: Unit = js(
    """
    beforeEach(function () {
        var prefix = 'com.dmarket.p2p.tracker.runtime RateGuardTest ';
        var slow = [
            'four_hundred_trackers_against_a_gateway_that_answers_429_see_at_most_forty_answers_in_any_ten_seconds',
            'with_no_429_in_the_window_sixty_slow_requests_put_forty_in_flight_and_the_rest_wait',
            'the_cap_returns_to_forty_once_the_window_empties_with_no_success_needed',
            'over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_1_to_5',
            'over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_6_to_10',
            'over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_11_to_15',
            'over_random_429_ok_and_latency_sequences_answers_plus_in_flight_never_exceed_forty_seeds_16_to_20'
        ];
        var title = this.currentTest.fullTitle();
        if (title.indexOf(prefix) === 0 && slow.indexOf(title.slice(prefix.length)) >= 0) this.currentTest.timeout(60000);
    })
    """,
)
