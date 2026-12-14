package com.dmarket.p2p.tracker.model.marketplace

import com.dmarket.p2p.tracker.model.AssetId
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DeviceId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TradeId
import com.dmarket.p2p.tracker.model.TransactionId
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import kotlin.time.Instant

/**
 * The `POST /heartbeat` body (golden `HeartbeatRequest`). Presence +
 * directive transport only — it carries **no** inventory data and **no** account id (the backend reads
 * the account from the Bearer token). [steamId] must equal the account's Steam id (wrong-account
 * guard); [deviceId] is install-scoped and persistent (the directive-lease key). [steamSession] is the state of the
 * Steam session in the core's vault, sent by mobile only as `trackerState.steamSession`; `null` is left out.
 * [network] and [backgroundProveAllowed] ride in the same `trackerState`, so only beside [steamSession]; [wakeId] names
 * the wake this heartbeat answers (contract d455888 §5.1).
 */
data class HeartbeatRequest(
    val clientVersion: String,
    val platform: String,
    val foreground: Boolean,
    val steamId: SteamId,
    val deviceId: DeviceId,
    val steamSession: SteamWebSessionState? = null,
    val network: NetworkType? = null,
    val backgroundProveAllowed: Boolean? = null,
    val wakeId: String? = null,
)

/** `TrackerState.network` (§5.1): a metered network reads as [CELLULAR], whatever carries it. */
enum class NetworkType { WIFI, CELLULAR }

/** Which Steam read the backend asks the tracker to perform for a watched deal (`TrackedDeal.watch`). */
enum class WatchTarget(val wireName: String) {
    GET_TRADE_OFFER("GetTradeOffer"),
    GET_TRADE_STATUS("GetTradeStatus"),
    GET_TRADE_HISTORY("GetTradeHistory"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromWire(name: String?): WatchTarget = entries.firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

/**
 * Which side of a watched deal this device's account is on (`TrackedDeal.role`).
 *
 * The backend indexes the watch instruction under **both** participants' Steam ids — both sides observe
 * the same Steam trade, so either can report it — which means one heartbeat's `active_tracking[]`
 * legitimately mixes deals this account is selling with deals it is buying. The side is therefore a
 * property of the *entry*, never of the session.
 *
 * Only the **watch** is two-sided. `create_offer` / `cancel_offer` are leased to the seller alone,
 * because the buyer must never be instructed to write to Steam on the deal — that is what [BUYER] is
 * load-bearing for ([com.dmarket.p2p.tracker.engine.DealRoleBinding]).
 *
 * [UNKNOWN] means "no opinion", never "buyer": an entry that omits the field (or a backend that does not
 * send it yet) must not have its writes refused. Same fail-open rule as
 * [com.dmarket.p2p.tracker.engine.AccountBinding].
 */
enum class DealRole(val wireName: String) {
    SELLER("seller"),
    BUYER("buyer"),
    UNKNOWN("unknown"),
    ;

    companion object {
        /**
         * Tolerant by design: this field is **not in the frozen contract yet** (the live backend serves it
         * ahead of the golden `TrackedDeal`), so its final spelling is not settled. Matching
         * case-insensitively on the last `_`-separated segment reads `buyer`, `BUYER` and a proto-style
         * `ROLE_BUYER` alike — and mis-reading a `buyer` as [UNKNOWN] is the one direction that fails
         * *open* on a Steam write, so this is the cheap half of that guard.
         */
        fun fromWire(name: String?): DealRole {
            val token = name?.lowercase()?.substringAfterLast('_') ?: return UNKNOWN
            return entries.firstOrNull { it.wireName == token } ?: UNKNOWN
        }
    }
}

/**
 * A deal the backend wants the tracker to watch (golden `TrackedDeal`).
 * [proofRequired] flips this deal from client-reported (raw codes only) to proof-enforced (decisive
 * transitions must carry a TLSN `SubmitProof`). [role] is which side of this deal we are on.
 */
data class TrackedDeal(
    val dealId: DealId,
    val steamOfferId: OfferId? = null,
    val watch: Set<WatchTarget> = emptySet(),
    val proofRequired: Boolean = false,
    val role: DealRole = DealRole.UNKNOWN,
    /**
     * The last **offer-axis** Steam code the backend has recorded and considers **settled** for this deal, or
     * `null` when it has none — which is also every backend that does not send the field.
     *
     * The two halves of that wording are the contract, and only one of them is safe to get wrong: a value
     * *behind* reality costs a report the backend discards, while a value *ahead* of it — sent while a proof
     * is still outstanding, say — silently suppresses a report the backend needs and stalls the deal. Nothing
     * downstream can catch the second case, which is why the field is nullable rather than defaulted to a code.
     *
     * What the client does with it, and why there is no history-axis counterpart, is
     * [com.dmarket.p2p.tracker.engine.BaselineSeed]'s to explain.
     */
    val lastOfferCode: Int? = null,
    /**
     * Steam's own `tradeid` for the trade this deal settled into, or `null` when the backend has none —
     * which is also every deal that has not been accepted yet, and every backend that does not send the
     * field.
     *
     * **Load-bearing rather than convenient, and this is the reason it is on the wire at all.** The history
     * axis's proven read addresses one trade by this id (`GetTradeStatus?tradeid=…`), and by the time a
     * protection hold expires the client has no local source left for it: the trade is days old, the
     * account-wide history read is bounded to `historyMaxTrades`, and Steam may no longer list the offer.
     * A [proveAfter] mark therefore has to name the trade it wants proven, because the client cannot
     * re-derive it.
     *
     * Preferred over a locally observed id for a demanded proof: it is the backend's own statement of which
     * trade it stamped the mark for, whereas the local join can match a *different* trade of the same asset
     * after a rollback (see `TradeTrackerLoop.correlateTransfer`) — which is exactly the scenario the mark
     * exists for.
     */
    val steamTradeId: TradeId? = null,
    /**
     * The instant a proof of this deal's watch axis must be attested at or **after** — the backend's
     * *freshness mark*, stamped when a protection hold expires so the payout is released against a
     * confirmation that is current rather than one recorded days earlier. `null` means no demand, and that
     * is also what every absent, blank, unparseable or epoch value degrades to (see the mapper), so the
     * pre-mark behaviour is the default in every direction.
     *
     * **The unsafe direction is the reverse of [lastOfferCode]'s, which is why this field is honoured
     * whenever it is present and greater than the mark this device has already satisfied.** A mark the
     * client ignores strands a settlement the backend will not release, with the seller's funds locked and
     * nothing downstream able to notice; a mark it answers needlessly costs one MPC session. So there is no
     * `proofRequired` conjunct and no `watch` conjunct on acting: the mark *is* the request, and a flag or a
     * `watch` spelling lagging behind it would park a payout indefinitely.
     *
     * Truncated to whole milliseconds by the mapper. Everything this client persists round-trips through
     * epoch millis, so a mark stored at nanosecond precision would read back strictly *less* than the same
     * mark re-parsed from the next heartbeat, and the monotone latch that stops it being re-proven would
     * never hold. What the client does with it is `ProofFreshness`'s to explain.
     */
    val proveAfter: Instant? = null,
    /**
     * The sites whose codes the backend refuses unproven on this deal: the deal's enforced sites, plus
     * [ProofSite.TRADE_REVERSED] whenever any is enforced, because a refund is never moved on an unproven
     * report. Empty from a backend that does not send the field. [provesTransition] reads it.
     */
    val proofSites: Set<ProofSite> = emptySet(),
    /**
     * When the phase this watch serves times out on the backend, or `null` when it has none to give — a
     * frozen or terminal deal, or a backend that does not send the field — which is also what a malformed or
     * zero value degrades to. Informational: nothing in the loop acts on it; [dealDeadlines] reads it.
     */
    val deadline: Instant? = null,
    /**
     * The deal's asset, as the deal snapshot (`GET /p2p/deals/{id}`) names it, or `null` from a backend that
     * does not send it. The history axis's join key for a deal with no trade id; with it, that join costs no
     * deal read (see `TradeTrackerLoop.correlateTransfer`).
     */
    val assetId: AssetId? = null,
    /**
     * The deal record's id (`transaction_id`), the handle a mobile wake names its deal by, or `null` from a backend
     * that does not send it. `P2pTracker` matches a proof wake to its deal by it.
     */
    val transactionId: TransactionId? = null,
)

/**
 * Whether a raw Steam [code] on [source] needs a proof on this deal: [TrackedDeal.proofSites] enforces the site
 * the code reaches. Says nothing about [TrackedDeal.proofRequired] or the axis gate ([mayProveOn]); the
 * caller adds both.
 *
 * **Falls back to the full decisive set** — every code any site proves — in two cases, both the safe
 * direction, because a code proven needlessly costs one MPC session while a code reported unproven on an
 * enforced site is refused and the deal stalls:
 *  - [TrackedDeal.proofSites] is empty: a backend that predates the field, or a publisher that missed it.
 *    Proto3 has no presence, so empty is the test, not absent.
 *  - it names a site this build does not know ([ProofSite.UNKNOWN]).
 */
fun TrackedDeal.provesTransition(source: TradeStatusSource, code: Int): Boolean {
    val site = ProofSite.forTransition(source, code) ?: return false
    if (proofSites.isEmpty() || ProofSite.UNKNOWN in proofSites) return true
    return site in proofSites
}

/**
 * Whether the backend named [source]'s axis in this deal's [TrackedDeal.watch] list.
 *
 * Strict, and the polling path wants it that way: a deal the backend did not ask to be watched on an axis
 * must not cost a Steam read on it. [mayProveOn] is the fail-open sibling for the proof gate — read its
 * note before reusing this one there.
 */
fun TrackedDeal.watches(source: TradeStatusSource): Boolean = when (source) {
    TradeStatusSource.OFFER -> WatchTarget.GET_TRADE_OFFER in watch
    // Both spellings mean the transfer axis. The backend sends `GetTradeHistory`; `GetTradeStatus` is the
    // endpoint the *proven* read uses for it, and either naming has been observed on the wire.
    TradeStatusSource.HISTORY ->
        WatchTarget.GET_TRADE_HISTORY in watch || WatchTarget.GET_TRADE_STATUS in watch
}

/**
 * Whether a decisive transition observed on [source] should be witnessed by a proof for this deal.
 *
 * **Why this gate exists.** The offer axis is polled for every tracked deal — the account-wide list read
 * answers for all of them at once, so an offer code is observed whether or not the backend asked for that
 * axis. Nothing used to stop that observation from raising a proof intent, so a deal the backend was
 * watching on the transfer axis had an *offer* proof produced and submitted for it, which the backend
 * rejects as the wrong read ("the proof covers the sent-offers list, not the trade history" — observed live
 * on 2026-09-03 for a `watch=[GetTradeHistory]` deal sitting at offer code 3). Proof-before-report then
 * withholds that transition's report behind the rejected proof, so the deal stalls on an axis it was never
 * meant to be proven on. The report itself stays unconditional — see [TrackedDeal.lastOfferCode], which is
 * the backend's own offer-axis baseline and therefore evidence that it consumes offer reports for deals it
 * watches elsewhere.
 *
 * **Fail-open when the deal names no axis this build recognises**, i.e. an empty list or nothing but
 * [WatchTarget.UNKNOWN]. A strict gate would let a backend that stops sending `watch`, or renames a target,
 * silently stop producing every proof — and a proof that is never produced is a deal that never settles,
 * with nothing on either side saying why. Losing one wrong-axis proof is cheap; losing all of them is not.
 *
 * **A deal watched on both axes proves on the transfer axis only.** The backend names both for exactly one kind of
 * phase: an escrowed trade (`AWAITING_TRADE` with Steam's hold, and the freeze that comes out of it), which waits for
 * the hold to clear on the offer axis or the trade to be rolled back on the transfer axis. It watches the offer there
 * only to see the hold clear; the one axis it verifies a proof against is the transfer axis, so an offer proof of the
 * clearing (`11 → 3`) is refused as the wrong read every time. Every phase that verifies offer proofs names the offer
 * axis alone.
 *
 * Deliberately NOT applied to a **demanded** proof ([TrackedDeal.proveAfter]): that mark is honoured with no
 * `watch` conjunct at all, on purpose — see its own KDoc.
 */
fun TrackedDeal.mayProveOn(source: TradeStatusSource): Boolean {
    if (watch.none { it != WatchTarget.UNKNOWN }) return true
    if (source == TradeStatusSource.OFFER && watches(TradeStatusSource.HISTORY)) return false
    return watches(source)
}

/**
 * The `POST /heartbeat` response (golden `HeartbeatResponse`):
 * [activeTracking] (deals to watch), [directives] (one-shot leased commands), and [ttlSeconds] (the
 * presence TTL the client schedules its next heartbeat from). [directives] is empty until the backend
 * `device_id` lease is live (the launch gate).
 *
 * [linkedSteamId] is the Steam id the backend has bound to this DMarket account. The client compares it
 * against the Steam id of the token it holds (`SteamCredential.subjectSteamId`) to detect a wrong-account
 * session — the browser logged into a *different* Steam account than the DMarket profile is linked to —
 * and blocks all Steam activity until they agree. `null` when the backend hasn't supplied it (older
 * backend), which is treated as "unknown", never a mismatch.
 *
 * [updateRequired] says this client's version is below DMarket's minimum for its platform, in force now;
 * [updateDueTime] when a minimum it is below comes into force (`null`: none scheduled). Both are absent from a
 * heartbeat the gateway answers without forwarding it (one for another account's Steam id).
 */
data class HeartbeatResponse(
    val activeTracking: List<TrackedDeal> = emptyList(),
    val directives: List<Directive> = emptyList(),
    val serverTime: Instant? = null,
    val ttlSeconds: Int = 0,
    val linkedSteamId: SteamId? = null,
    val updateRequired: Boolean = false,
    val updateDueTime: Instant? = null,
)

/**
 * The time each deal this heartbeat names lapses: the earlier of its watch's phase deadline
 * ([TrackedDeal.deadline]) and its `create_offer`'s create deadline ([Directive.deadline]). A deal with
 * neither is absent.
 */
fun HeartbeatResponse.dealDeadlines(): Map<DealId, Instant> {
    val creates = directives.filter { it.action == DirectiveAction.CREATE_OFFER }
        .mapNotNull { d -> d.dealId?.let { id -> d.deadline?.let { id to it } } }
    val phases = activeTracking.mapNotNull { t -> t.deadline?.let { t.dealId to it } }
    return (phases + creates).groupBy({ it.first }, { it.second }).mapValues { (_, times) -> times.min() }
}
