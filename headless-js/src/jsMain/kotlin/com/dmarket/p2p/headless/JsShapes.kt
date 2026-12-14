package com.dmarket.p2p.headless

import com.dmarket.p2p.tracker.credential.marketplace.TradingKeyPushResult
import com.dmarket.p2p.tracker.credential.steam.SteamPushResult
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.runtime.HeadlessTrackerState
import com.dmarket.p2p.tracker.runtime.TradingApiKeyCheck
import kotlin.time.Instant

// What the host gets back: fresh plain objects of strings, numbers, booleans, string arrays and null, built field
// by field. None of them holds a reference to a Kotlin object, so nothing the library keeps is reachable from one.
// Times are epoch milliseconds, durations milliseconds, ids strings; a value Kotlin has as `null` is `null`.

/** A fresh, empty plain object. */
internal fun plainObject(): dynamic = js("({})")

private fun Instant?.epochMs(): Double? = this?.toEpochMilliseconds()?.toDouble()

/** A key push's result, keyed by `type`. No case carries the secret key: the core's results never hold it. */
internal fun TradingKeyPushResult.toJs(): dynamic {
    val o = plainObject()
    when (this) {
        is TradingKeyPushResult.Held -> {
            o.type = "held"
            o.publicKey = publicKey
            o.change = change.name
        }
        is TradingKeyPushResult.Invalid -> {
            o.type = "invalid"
            o.reason = reason
        }
        is TradingKeyPushResult.AccountChanged -> {
            o.type = "accountChanged"
            o.publicKey = publicKey
            o.heldPublicKey = heldPublicKey
            o.linkedSteamId = linkedSteamId.value
            o.keyLinkedSteamId = keyLinkedSteamId?.value
        }
        is TradingKeyPushResult.Unverified -> {
            o.type = "unverified"
            o.publicKey = publicKey
            o.reason = reason
        }
    }
    return o
}

/** A key check's result, keyed by `type`. No case carries the secret key. */
internal fun TradingApiKeyCheck.toJs(): dynamic {
    val o = plainObject()
    when (this) {
        is TradingApiKeyCheck.Ok -> {
            o.type = "ok"
            o.dmarketAccountId = dmarketAccountId
            o.linkedSteamId = linkedSteamId
        }
        is TradingApiKeyCheck.Refused -> {
            o.type = "refused"
            o.reason = reason
        }
        TradingApiKeyCheck.Unreachable -> o.type = "unreachable"
        TradingApiKeyCheck.ClockSkew -> o.type = "clockSkew"
    }
    return o
}

/** A token push's result, keyed by `type`. No case carries the token. */
internal fun SteamPushResult.toJs(): dynamic {
    val o = plainObject()
    when (this) {
        is SteamPushResult.Held -> {
            o.type = "held"
            o.steamId = steamId.value
            o.expiresAtMs = expiresAt.epochMs()
        }
        is SteamPushResult.WrongAccount -> {
            o.type = "wrongAccount"
            o.tokenSteamId = tokenSteamId.value
            o.linkedSteamId = linkedSteamId?.value
        }
        is SteamPushResult.Invalid -> {
            o.type = "invalid"
            o.reason = reason
        }
        // The facade rejects these with a coded error before they get here.
        is SteamPushResult.ProxyRefused -> error("a refused proxy is a rejection, not a result")
    }
    return o
}

/**
 * The tracker's state without any secret. `dealDeadlines` maps each deal id to its deadline; `trackedDeals` names each
 * tracked deal with its offer and deal record, `null` when unset, from [tracked].
 */
internal fun HeadlessTrackerState.toJs(tracked: List<TrackedDeal>): dynamic {
    val o = plainObject()
    o.hasTradingApiKey = hasTradingApiKey
    o.steamTokenSteamId = steamTokenSteamId?.value
    o.steamTokenExpiresAtMs = steamTokenExpiresAt.epochMs()
    o.linkedSteamId = linkedSteamId?.value
    o.readySinceMs = readySince.epochMs()
    o.trackedDealIds = trackedDealIds.map { it.value }.toTypedArray()
    o.trackedDeals = tracked.map { deal ->
        val d = plainObject()
        d.dealId = deal.dealId.value
        d.steamOfferId = deal.steamOfferId?.value
        d.transactionId = deal.transactionId
        d
    }.toTypedArray()
    o.clockOffsetMs = clockOffset?.inWholeMilliseconds?.toDouble()
    o.clockSkewed = clockSkewed
    o.steamNotLinked = steamNotLinked
    o.updateRequired = updateRequired
    o.updateDueTimeMs = updateDueTime.epochMs()
    val deadlines = plainObject()
    dealDeadlines.forEach { (deal, deadline) -> deadlines[deal.value] = deadline.toEpochMilliseconds().toDouble() }
    o.dealDeadlines = deadlines
    // Whether the proxy pushed with the token is unreachable, never the proxy itself.
    o.steamProxyUnreachable = steamProxyUnreachable
    o.steamProxyUnreachableSinceMs = steamProxyUnreachableSince.epochMs()
    // Whether a proxy is held (`set`/`none`) and whether one must be: never which one.
    o.steamProxy = if (steamProxyHeld) "set" else "none"
    o.steamProxyRequired = steamProxyRequired
    o.cycleStartedAtMs = cycleStartedAt.epochMs()
    o.lastCycleEndedAtMs = lastCycleEndedAt.epochMs()
    o.nextCycleDueAtMs = nextCycleDueAt.epochMs()
    return o
}
