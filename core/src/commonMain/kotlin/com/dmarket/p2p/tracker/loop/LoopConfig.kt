package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TrackerMode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Static configuration for a [TradeTrackerLoop] instance.
 *
 * @param clientVersion The semver string reported by the client (e.g. `"1.4.2"`).
 * @param surface The runtime surface (browser, iOS, Android) — drives cadence floors.
 * @param mode Foreground vs background — affects cadence floors. The loop starts in it; `TradeTrackerLoop.mode` switches it at runtime.
 * @param tunables The host-suppliable [TrackerConfig] (cadence, backoff, endpoints, …). Defaults to
 *   [TrackerConfig.defaults]; the loop builds its [com.dmarket.p2p.tracker.policy.CadencePolicy] from
 *   `tunables.cadence` and reads `tunables.steamEndpoints` for the history poll size.
 * @param requireLinkedSteamId When `true`, the loop takes no Steam action — no directive, no deal-watch read —
 *   on a heartbeat that names no linked Steam id, and emits `LinkedSteamIdUnknown` instead; the heartbeat
 *   itself keeps running. For a host that cannot check the account any other way (a headless client acting
 *   on a token someone else pushed). `false` keeps the browser behaviour: an absent id is "unknown", never a
 *   block.
 * @param minWriteTokenLifetime When set, a leased `create_offer` is not attempted while the Steam credential has
 *   less than this left: it is deferred unreported, so its lease lapses and the backend re-leases it. For a
 *   host whose token is pushed from outside and cannot be refreshed here. `null` (the default) never defers.
 * @param foregroundMinTokenLifetime When set, the heartbeat's `foreground` follows the Steam session instead of
 *   [mode]: `true` only while the credential has at least this long left and no heartbeat has named another account
 *   as linked (a binding not known yet, as on the first heartbeat, does not count against it), so the backend counts
 *   the device present only while it can deliver. `null` (the default) reports [mode].
 * @param heartbeatWithoutCredential When `true`, a due heartbeat still goes out while no Steam credential is held —
 *   for the Steam account the last heartbeat named as linked, with `foreground: false` — and the cycle takes no
 *   Steam action. With no linked account known there is nothing to heartbeat for, and it does not. With
 *   [steamSessionInVault] (mobile) it goes only while the session reads other than `ALIVE`, for the linked account or
 *   else [hostLinkedSteamId], and carries that state. `false` (the default) keeps the browser behaviour: no Steam
 *   session, no heartbeat.
 * @param steamWrites When `false`, the loop writes no Steam offer, whatever is leased or asked: a `create_offer` or
 *   `cancel_offer` is dropped unreported (its lease lapses to a device that writes), and
 *   [TradeTrackerLoop.awaitDirectiveOutcome] answers with that refusal. For a client whose account only buys. `true`
 *   by default.
 * @param steamWritesSwitch When set, read at every directive instead of [steamWrites]: a host that switches Steam writes on
 *   a running loop. `null` (the default) keeps [steamWrites] for the loop's life.
 * @param reportUnsentCreates When `false`, a `create_offer` that never reached Steam is not reported `FAILED`: one
 *   refused by the account or the buyer-role guard, or deferred (the token, a cooldown, a stopped chain — even with
 *   `SteamWriteConfig.reportThrottledWrites` on). The backend reads `FAILED` as the seller failing to deliver, and
 *   nothing was tried; unanswered, the lease lapses to a device that can. On a loop with a lease clock (mobile) it
 *   also covers a create Steam did not answer and whose offer the [unansweredCreateGrace] read does not find: the
 *   claim is released and the create dropped unreported instead of reported `FAILED`. `true` (the default) keeps
 *   the browser's reporting.
 * @param unansweredCreateGrace When set, a `create_offer` that got no answer from Steam (a timeout, a refused
 *   connection — `SteamCreateFailureCause.TRANSPORT`) is not reported `FAILED`: whether Steam made the offer is unknown,
 *   and `FAILED` would leave an offer it did make with nobody to cancel it. The deal's claim is held instead, so no
 *   second create starts, and later cycles read the account's sent offers: the offer found is reported
 *   `needs_confirmation`/`success` with its id; one not found once this long has passed since the attempt is
 *   reported `failed`; a failed read says nothing and is tried again. The check ends with the claim's TTL or the
 *   create's deadline, whichever comes first, reporting nothing. `null` (the default) reports such a create `FAILED`
 *   at once, as the browser does.
 * @param checkFailedCancels When `true`, a `cancel_offer` Steam refuses is followed by one read of its offer, and the
 *   offer's state decides the report ([com.dmarket.p2p.tracker.engine.FailedCancelCheck]): an offer no longer active
 *   reports [com.dmarket.p2p.tracker.engine.FailedCancelCheck.ALREADY_INACTIVE_STATUS] with the state as its error, and
 *   the cancel is marked handled, since another attempt could only fail the same way; an accepted or escrowed offer
 *   reports `FAILED` with that state; an open or unread one reports `FAILED` with Steam's error, as before. `false` (the
 *   default) reports Steam's error without the read, as the browser does.
 *   Whichever way, a cancel Steam did not answer (no response, or EResult `16`) whose offer could not be read reports
 *   nothing: whether it landed is unknown, and `failed` would have it written again.
 * @param reportNotActionable When `true`, a cancel whose offer is no longer live reports `not_actionable`
 *   ([com.dmarket.p2p.tracker.engine.FailedCancelCheck.decide]): an EResult `11`, or a read of the offer in a terminal
 *   state (`3`–`8`, `10`, `11`), is the command spent without a confirmed cancellation; the cancel is marked handled. A
 *   cancel Steam did not answer whose offer reads `6` reports `success`. Each read that settles a cancel also reports the
 *   offer's own code on `/trade-events`, for a deal this heartbeat does not track. `false` (the default, everywhere)
 *   until DMarket accepts the status: the reports are as before.
 * @param createDirectiveRetryDelays The waits before repeating `POST /p2p/deals/{id}/create-trade` when
 *   [TradeTrackerLoop.awaitDirectiveOutcome]'s call answers with no `create_offer`, no refusal and no claim for the deal.
 *   One retry per entry, in order, whatever is left of the caller's timeout. Empty answers after the first call.
 *   Defaults to one retry after 2 s.
 * @param steamSessionInVault The Steam session lives in the core's own cookie vault (mobile), so its cookie is the whole
 *   truth about whose session it is. Two effects. The wrong-account guard runs before the credential is acquired: when
 *   the session belongs to another account than the last heartbeat's `linkedSteamId` (before one, [hostLinkedSteamId];
 *   without either, the account a previous verdict named), the cycle sends no Steam request at all (no scrape, refresh, mint, re-check, read, write
 *   or proof) and only heartbeats with the session's steamid. And the heartbeat carries the session's state
 *   (`trackerState.steamSession`). `false` (web, headless): neither.
 * @param reportEachWrite Each `create_offer` / `cancel_offer` is reported on `/trade-actions` in a call of its own right
 *   after Steam answers, before the next write and before any proof (mobile: a wake can end at any moment, and a write
 *   the backend has not heard of keeps its lease held). An accepted report is pruned at once and left out of the
 *   cycle's batch; a rejected one is left out too, and one absent from its answer or lost to the network goes in that
 *   batch again. After that its stored outcome waits for the re-lease, as before. `false` (web, headless): one batch
 *   per cycle.
 * @param hostLinkedSteamId The Steam account the host says its user links (mobile: the app's `linkedAccount()`, the
 *   account this loop serves). Only with [steamSessionInVault]: until a heartbeat names `linkedSteamId`, the
 *   wrong-account guard and the session's state judge the vault's session against this account, so a session imported
 *   for another account before the start sends nothing to Steam on the first cycle either. The heartbeat's value
 *   replaces it once one comes back. `null` (web, headless): the first cycle waits for the heartbeat, as before.
 * @param leaseTtl How long this device's lease on a directive lasts when the backend does not say
 *   (`leaseDuration`): the backend's `DefaultLeaseTTL`, 2 min. The lease fence reads it only on a loop given a lease
 *   clock (mobile). Every loop, headless included, reads it in two more places: the sent-offer read before every
 *   create (`time_historical_cutoff`) reaches back one lease TTL from the lease's start (from now on a loop without a
 *   lease clock), this one when the directive carries none; and the window that settles handled-directive ids left
 *   from before a restart is counted in it (three of the longest lease served, never shorter than this).
 * @param leaseRenewBefore With less than this left of a directive's lease, the loop heartbeats before the Steam write,
 *   and writes only if that heartbeat leaves at least this much. 30 s by default.
 * @param persistRefusedProofs The refused-proof latch is kept in the progress store, so a process started after the
 *   refusal does not prove that transition again for `NotaryConfig.acceptedProofTtlMs` (mobile: a wake or a cold start
 *   is often a new process, and the buyer's return from Steam proves outside the permit). `false` (web, headless): the
 *   latch is per process, and a respawned worker tries once more.
 */
data class LoopConfig(
    val clientVersion: String,
    val surface: RuntimeSurface,
    val mode: TrackerMode,
    val tunables: TrackerConfig = TrackerConfig.defaults(),
    val requireLinkedSteamId: Boolean = false,
    val minWriteTokenLifetime: Duration? = null,
    val foregroundMinTokenLifetime: Duration? = null,
    val heartbeatWithoutCredential: Boolean = false,
    val steamWrites: Boolean = true,
    val reportUnsentCreates: Boolean = true,
    val unansweredCreateGrace: Duration? = null,
    val checkFailedCancels: Boolean = false,
    val reportNotActionable: Boolean = false,
    val createDirectiveRetryDelays: List<Duration> = listOf(2.seconds),
    val steamSessionInVault: Boolean = false,
    val reportEachWrite: Boolean = false,
    val hostLinkedSteamId: SteamId? = null,
    val leaseTtl: Duration = 2.minutes,
    val leaseRenewBefore: Duration = 30.seconds,
    val steamWritesSwitch: (() -> Boolean)? = null,
    val persistRefusedProofs: Boolean = false,
) {
    /** Whether Steam writes are on right now: [steamWritesSwitch] when the host can flip it on a running loop, else [steamWrites]. */
    val writesSteam: Boolean get() = steamWritesSwitch?.invoke() ?: steamWrites
}
