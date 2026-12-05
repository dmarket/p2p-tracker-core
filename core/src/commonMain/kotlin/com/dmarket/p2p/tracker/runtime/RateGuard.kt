package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.port.host.Clock
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What a [RateGuard] holds right now. */
data class RateGuardState(
    /** 429 answers seen in the sliding window. */
    val answers: Int,
    /** DMarket requests of every tracker under the guard in flight now. */
    val inFlight: Int,
    /** While requests are held: when they resume; `null` otherwise. */
    val holdUntil: Instant?,
)

/**
 * One edge rate guard for every tracker of a process, so that many accounts' DMarket requests do not meet the gateway's
 * limits as a crowd.
 *
 * It counts the 429 answers of every tracker's DMarket client in a sliding [WINDOW]. Above [HOLD_ABOVE] answers in it,
 * every tracker's requests are held until the longest `Retry-After` seen in the window ([DEFAULT_RETRY_AFTER] for an
 * answer that named none). While the window holds any answer it never lets it exceed [MAX_IN_WINDOW]: a request starts only while the answers
 * in the window plus the requests in flight stay below it, so not even a crowd that all gets 429 can pass it. With no 429 heard, or since one request succeeded, in-flight requests are not capped.
 *
 * Single-threaded like the rest of the headless runtime; the tracker's calls are suspended, not parallel.
 */
class RateGuard(private val clock: Clock) {
    private class Answer(val at: Instant, val retryAfter: Duration)

    private val answers = ArrayDeque<Answer>()
    private var inFlight = 0
    private var holdUntil: Instant? = null

    /** A 429 was heard and no request has succeeded since the window emptied: the cap still stands after a hold ends. */
    private var throttled = false

    /** What the guard holds right now; for the host's health. */
    fun state(): RateGuardState {
        prune(clock.now())
        return RateGuardState(answers.size, inFlight, holdUntil?.takeIf { it > clock.now() })
    }

    /** Runs [call] once the guard lets it go out, and counts a 429 it ends with. */
    suspend fun <T> guarded(call: suspend () -> T): T {
        enter()
        try {
            return call().also {
                prune(clock.now())
                if (answers.isEmpty()) throttled = false
            }
        } catch (e: RateLimitedException) {
            heard(e.retryAfterSeconds)
            throw e
        } finally {
            inFlight--
        }
    }

    private suspend fun enter() {
        while (true) {
            val now = clock.now()
            prune(now)
            val wait = holdUntil?.let { it - now }?.takeIf { it > Duration.ZERO }
                ?: if ((answers.isNotEmpty() || throttled) && answers.size + inFlight >= MAX_IN_WINDOW) untilWindowOpens(now) else null
            if (wait == null) break
            delay(wait)
        }
        inFlight++
    }

    /** Until the oldest answer leaves the window; a poll while the window is full of requests still in flight. */
    private fun untilWindowOpens(now: Instant): Duration =
        answers.firstOrNull()?.let { WINDOW - (now - it.at) }?.coerceAtLeast(POLL) ?: POLL

    private fun heard(retryAfterSeconds: Long?) {
        val now = clock.now()
        throttled = true
        answers += Answer(now, retryAfterSeconds?.seconds ?: DEFAULT_RETRY_AFTER)
        prune(now)
        if (answers.size > HOLD_ABOVE) {
            val until = now + answers.maxOf { it.retryAfter }
            if (holdUntil.let { it == null || it < until }) holdUntil = until
        }
    }

    private fun prune(now: Instant) {
        while (answers.isNotEmpty() && now - answers.first().at >= WINDOW) answers.removeFirst()
        if (holdUntil.let { it != null && it <= now }) holdUntil = null
    }

    companion object {
        /** The window the answers are counted in. */
        val WINDOW: Duration = 10.seconds

        /** More answers than this in the window hold every tracker's requests. */
        const val HOLD_ABOVE: Int = 20

        /** Answers in the window, in flight included, never exceed this. */
        const val MAX_IN_WINDOW: Int = 40

        /** The hold for an answer with no `Retry-After`. */
        val DEFAULT_RETRY_AFTER: Duration = 10.seconds

        private val POLL = 50.milliseconds
    }
}
