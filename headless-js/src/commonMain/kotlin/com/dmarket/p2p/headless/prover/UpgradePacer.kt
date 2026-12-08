package com.dmarket.p2p.headless.prover

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How an account's notary upgrades are spaced. Kong lets each DMarket account open 3 notary sessions a second and 30 a
 * minute, in fixed windows that count its 429s too.
 *
 * @property spacing the least time between two upgrades one account signs: 2.1 s keeps it under 30 in any minute and
 *   far under 3 in any second, whichever windows Kong counts in.
 * @property refusedWait how long an account waits after an upgrade refused 429 before it signs another.
 * @property repeatedRefusedWait the wait instead, for a 429 within [repeatWindow] of the account's last: Kong's minute
 *   window is the one full.
 */
class UpgradePacing(
    val spacing: Duration = 2_100.milliseconds,
    val refusedWait: Duration = 1.seconds,
    val repeatedRefusedWait: Duration = 60.seconds,
    val repeatWindow: Duration = 60.seconds,
) {
    companion object {
        /** No pacing: for tests whose subject is not it. */
        val NONE = UpgradePacing(Duration.ZERO, Duration.ZERO, Duration.ZERO, Duration.ZERO)
    }
}

/**
 * Per account, when its next notary upgrade may be signed: [spacing][UpgradePacing.spacing] after its last, and not
 * while a 429 is being waited out. [now] is a monotonic clock: Kong's windows are real time, not the host's clock.
 * Every account is apart: one account's pacing or 429 never holds another back.
 */
class UpgradePacer(private val pacing: UpgradePacing, private val now: () -> Duration) {
    private class Account {
        var nextSignAt: Duration? = null
        var refusedUntil: Duration? = null
        var lastRefusedAt: Duration? = null
    }

    private val accounts = mutableMapOf<String, Account>()

    /**
     * Takes [account]'s turn to sign now and returns `null`, booking the next turn [spacing][UpgradePacing.spacing]
     * on; or, when the turn is not yet, how long to wait before asking again (another may take it meanwhile).
     */
    fun take(account: String): Duration? {
        val t = now()
        val a = accounts.getOrPut(account) { Account() }
        val ready = maxOf(a.nextSignAt ?: t, a.refusedUntil ?: t)
        if (ready > t) return ready - t
        a.nextSignAt = t + pacing.spacing
        return null
    }

    /** [account]'s upgrade was refused 429: it waits, longer when the last 429 was within the repeat window. */
    fun refused(account: String) {
        val t = now()
        val a = accounts.getOrPut(account) { Account() }
        val repeated = a.lastRefusedAt?.let { t - it < pacing.repeatWindow } == true
        a.refusedUntil = t + if (repeated) pacing.repeatedRefusedWait else pacing.refusedWait
        a.lastRefusedAt = t
    }

    /** How much longer [account] waits out a 429; `null` when it does not. A slot is not granted to it meanwhile. */
    fun refusedFor(account: String): Duration? {
        val until = accounts[account]?.refusedUntil ?: return null
        val t = now()
        return if (until > t) until - t else null
    }

    /** [account] is gone from the pool: its state goes too. */
    fun forget(account: String) {
        accounts.remove(account)
    }
}
