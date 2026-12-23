package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.adapter.host.NoOpEventObserver
import com.dmarket.p2p.tracker.adapter.host.NoOpPushChannel
import com.dmarket.p2p.tracker.adapter.notary.NoOpNotaryProver
import com.dmarket.p2p.tracker.adapter.steam.NoOpSteamInventoryReader
import com.dmarket.p2p.tracker.adapter.steam.NoOpSteamNotificationReader
import com.dmarket.p2p.tracker.adapter.steam.NoOpSteamOfferCanceller
import com.dmarket.p2p.tracker.adapter.steam.NoOpSteamOfferCreator
import com.dmarket.p2p.tracker.client.HttpStatusException
import com.dmarket.p2p.tracker.client.HttpTransportException
import com.dmarket.p2p.tracker.client.SteamProxyUnreachableException
import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.client.steam.SteamRateLimitedException
import com.dmarket.p2p.tracker.credential.steam.SteamCredentialProvider
import com.dmarket.p2p.tracker.engine.AccountBinding
import com.dmarket.p2p.tracker.engine.AccountBindingStatus
import com.dmarket.p2p.tracker.engine.BaselineSeed
import com.dmarket.p2p.tracker.engine.BlockingState
import com.dmarket.p2p.tracker.engine.CancelDecision
import com.dmarket.p2p.tracker.engine.CancelWrite
import com.dmarket.p2p.tracker.engine.ClaimVerdict
import com.dmarket.p2p.tracker.engine.CreateOfferMatch
import com.dmarket.p2p.tracker.engine.DealRoleBinding
import com.dmarket.p2p.tracker.engine.DealWriteGuard
import com.dmarket.p2p.tracker.engine.DirectiveAcknowledgement
import com.dmarket.p2p.tracker.engine.DirectiveOutcomeAck
import com.dmarket.p2p.tracker.engine.DirectivePlanner
import com.dmarket.p2p.tracker.engine.DirectiveRefusal
import com.dmarket.p2p.tracker.engine.ExpeditedTransitions
import com.dmarket.p2p.tracker.engine.FailedCancelCheck
import com.dmarket.p2p.tracker.engine.FailedCancelVerdict
import com.dmarket.p2p.tracker.engine.FreshProofDemand
import com.dmarket.p2p.tracker.engine.FreshProofProgress
import com.dmarket.p2p.tracker.engine.ObservedTrade
import com.dmarket.p2p.tracker.engine.ProofFreshness
import com.dmarket.p2p.tracker.engine.ProofIntent
import com.dmarket.p2p.tracker.engine.ProofMintPolicy
import com.dmarket.p2p.tracker.engine.ProofMintVerdict
import com.dmarket.p2p.tracker.engine.ProofSkipReason
import com.dmarket.p2p.tracker.engine.ReportAck
import com.dmarket.p2p.tracker.engine.ReportAcknowledgement
import com.dmarket.p2p.tracker.engine.ReportPlan
import com.dmarket.p2p.tracker.engine.ReportedStatus
import com.dmarket.p2p.tracker.engine.ResentProof
import com.dmarket.p2p.tracker.engine.SuspiciousOfferCheck
import com.dmarket.p2p.tracker.engine.TrackerBlock
import com.dmarket.p2p.tracker.engine.TrackerTick
import com.dmarket.p2p.tracker.engine.TransferCorrelation
import com.dmarket.p2p.tracker.engine.UnansweredCreateCheck
import com.dmarket.p2p.tracker.engine.UnansweredCreateVerdict
import com.dmarket.p2p.tracker.model.AssetId
import com.dmarket.p2p.tracker.model.ClaimPhase
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DealWriteClaim
import com.dmarket.p2p.tracker.model.DealWriteKey
import com.dmarket.p2p.tracker.model.DirectiveId
import com.dmarket.p2p.tracker.model.LifecycleEvent
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.PushSignal
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.UnansweredCreate
import com.dmarket.p2p.tracker.model.marketplace.DealActionResult
import com.dmarket.p2p.tracker.model.marketplace.DealRole
import com.dmarket.p2p.tracker.model.marketplace.Directive
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAction
import com.dmarket.p2p.tracker.model.marketplace.DirectiveOutcome
import com.dmarket.p2p.tracker.model.marketplace.DirectiveStatus
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatRequest
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.InventoryReport
import com.dmarket.p2p.tracker.model.marketplace.NetworkType
import com.dmarket.p2p.tracker.model.marketplace.P2PDealState
import com.dmarket.p2p.tracker.model.marketplace.ProofResult
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusReport
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusSource
import com.dmarket.p2p.tracker.model.marketplace.mayProveOn
import com.dmarket.p2p.tracker.model.marketplace.watches
import com.dmarket.p2p.tracker.model.steam.CreateLease
import com.dmarket.p2p.tracker.model.steam.InventoryScan
import com.dmarket.p2p.tracker.model.steam.OfferDirection
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.model.steam.SteamOfferSnapshot
import com.dmarket.p2p.tracker.model.steam.SteamSentOffer
import com.dmarket.p2p.tracker.model.steam.SteamTransfer
import com.dmarket.p2p.tracker.model.steam.TradeDraft
import com.dmarket.p2p.tracker.model.steam.isIndividualSteamId64
import com.dmarket.p2p.tracker.net.STEAM_PROXY_UNREACHABLE_REASON
import com.dmarket.p2p.tracker.net.redactedRemoteText
import com.dmarket.p2p.tracker.net.redactedSummary
import com.dmarket.p2p.tracker.notary.HostedProofException
import com.dmarket.p2p.tracker.notary.KillCause
import com.dmarket.p2p.tracker.notary.NotarySessionCutException
import com.dmarket.p2p.tracker.notary.OnlineBudgetLesson
import com.dmarket.p2p.tracker.notary.ProofFailure
import com.dmarket.p2p.tracker.notary.ProvenReadBinding
import com.dmarket.p2p.tracker.notary.isWithdrawal
import com.dmarket.p2p.tracker.notary.proofWithdrawn
import com.dmarket.p2p.tracker.policy.CadencePolicy
import com.dmarket.p2p.tracker.policy.CreateChain
import com.dmarket.p2p.tracker.policy.CreateChainPlanner
import com.dmarket.p2p.tracker.policy.PollClass
import com.dmarket.p2p.tracker.policy.SteamCreateFailureCause
import com.dmarket.p2p.tracker.policy.SteamWriteFailureKind
import com.dmarket.p2p.tracker.policy.SteamWriteThrottle
import com.dmarket.p2p.tracker.policy.WriteGate
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.DeviceIdStore
import com.dmarket.p2p.tracker.port.host.ElapsedClock
import com.dmarket.p2p.tracker.port.host.EventObserver
import com.dmarket.p2p.tracker.port.host.PushChannel
import com.dmarket.p2p.tracker.port.host.Scheduler
import com.dmarket.p2p.tracker.port.marketplace.DmarketOfferVerifier
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceClient
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceCredentialProvider
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceServerErrorException
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceUnauthorizedException
import com.dmarket.p2p.tracker.port.marketplace.TradeStatusBatchInterruptedException
import com.dmarket.p2p.tracker.port.notary.NotaryProver
import com.dmarket.p2p.tracker.port.steam.CancelOfferResult
import com.dmarket.p2p.tracker.port.steam.CreateOfferResult
import com.dmarket.p2p.tracker.port.steam.SteamInventoryReader
import com.dmarket.p2p.tracker.port.steam.SteamNotificationReader
import com.dmarket.p2p.tracker.port.steam.SteamOfferCanceller
import com.dmarket.p2p.tracker.port.steam.SteamOfferCreator
import com.dmarket.p2p.tracker.port.steam.SteamReadClient
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A compact, JS-friendly summary of one cycle (the loop decides nothing about settlement). */
data class TickOutcome(val directivesExecuted: Int = 0, val reportsSent: Int = 0, val proofsSubmitted: Int = 0, val watching: Int = 0) {
    companion object {
        val EMPTY: TickOutcome = TickOutcome()
    }
}

/**
 * How many directive lease TTLs a handled directive id stored before a restart may stay unserved before it is dropped:
 * an unanswered directive is leased again within one TTL, so three leave room for a late or skipped heartbeat.
 */
private const val RESTART_SETTLE_LEASE_TTLS = 3

/** The notary upgrade's status when Kong refuses it for the account's rate: not counted by the notary breaker. */
private const val UPGRADE_RATE_LIMITED = 429

/** Reported outcome error for a create blocked by the wrong-account guard (releases the backend lease). */
private const val ACCOUNT_MISMATCH_ERROR =
    "steam account mismatch: the DMarket-linked Steam account differs from the authenticated Steam session"

/**
 * Why [TradeTrackerLoop.awaitDirectiveOutcome] has no create to answer with: the deal is not COMMITTED, or neither
 * `POST /create-trade` nor its retry ([LoopConfig.createDirectiveRetryDelays]) carried a `create_offer`, and this
 * device holds no claim for one. The text is unchanged since the forced-heartbeat version because the frontend
 * matches on it.
 */
private const val NO_CREATE_DIRECTIVE_ERROR = "no create_offer directive for this deal in the forced heartbeat"

/** Why [TradeTrackerLoop.awaitDirectiveOutcome] could not run a deal's `create_offer`: no Steam session to send it with. */
private const val NO_STEAM_SESSION_CREATE_ERROR = "no Steam session to create the offer with"

/** Why [TradeTrackerLoop.awaitDirectiveOutcome] made no offer: `POST /create-trade` refused, the reason code follows. */
private const val DELIVERY_REFUSED_ERROR = "the backend refused the delivery"

/** Reported outcome error for a write the deal-keyed claim guard suppressed (defensive; see [DealWriteGuard]). */
private const val DUPLICATE_WRITE_ERROR = "duplicate write suppressed: this device already performed this write for the deal"

/**
 * Reported outcome error for a write refused because this account is the **buyer** on the deal (see
 * [DealRoleBinding]). Reported rather than dropped so the backend's directive lease is released — and so a
 * lease it should never have handed out is visible on its side, not only in our session log.
 */
private const val BUYER_ROLE_WRITE_ERROR =
    "refused: active_tracking reports this account as the buyer on this deal, and only the seller writes to Steam"

/**
 * Reported outcome error for a create the throttle deferred — only ever sent when a host opts in via
 * [SteamWriteConfig.reportThrottledWrites]; by default a deferred create is not reported at all.
 */
private const val THROTTLED_WRITE_ERROR = "deferred: this device is backing off steam's create surface"

/**
 * Why a leased write was not run on a client built with `LoopConfig.steamWrites` off. Unreported, like a deferred
 * create: nothing reached Steam, so its lease lapses to a device that writes.
 */
const val OFFER_WRITES_DISABLED = "refused: offer writes are disabled on this client"

/**
 * Why a leased write was not run by a heartbeat sent with no usable Steam session (`LoopConfig.heartbeatWithoutCredential`).
 * Unreported: nothing reached Steam, so its lease lapses and the backend re-leases it.
 */
const val STEAM_SESSION_MISSING_DROP_REASON = "not run: no usable Steam session on this client"

/**
 * Why a leased `create_offer` was not run while the host keeps offer creation paused ([TradeTrackerLoop.setCreatesPaused]).
 * Unreported: nothing reached Steam, so its lease lapses and the backend re-leases it after the pause.
 */
const val CREATES_PAUSED_DROP_REASON = "not run: offer creation is paused on this client"

/** `ETradeOfferState` 9, `CreatedNeedsConfirmation`: the state a create leaves its offer in until the seller confirms. */
private const val STEAM_OFFER_NEEDS_CONFIRMATION = 9

/** The `failed` outcome of an unanswered create once a read of the account's sent offers shows Steam made none. */
private const val UNANSWERED_CREATE_ABSENT = "no answer from steam, and no such offer among the account's sent offers"

/**
 * Why an unanswered create is dropped unreported: its check ended (the claim's TTL or the create's deadline) before a
 * read could settle it. Nothing is known against the seller, so nothing is reported; the claim keeps guarding the deal
 * until its TTL.
 */
internal const val UNANSWERED_CREATE_UNSETTLED = "unanswered: steam could not be read before the create's window closed"

/** A cancel Steam answered EResult `11` (InvalidState): the offer was no longer outstanding. */
internal const val CANCEL_NOT_LIVE_ERROR = "Steam cancel refused with EResult 11 (offer not active)"

/**
 * Why a cancel is answered with nothing: Steam did not answer it (no response, or EResult `16`) and its offer could not
 * be read, so whether it landed is unknown. The lease lapses and the backend issues the cancel again.
 */
internal const val CANCEL_UNANSWERED_UNREAD = "unanswered: steam did not answer the cancel and its offer could not be read"

/** Defer reason for the creates left in a chain that stopped part-way through. */
private const val PARTNER_PARKED_MID_CHAIN = "counterparty's create chain stopped earlier this cycle"

/**
 * Why a leased write was not run: the lease fence (`TradeTrackerLoop`'s `leaseClock`) found less than
 * [LoopConfig.leaseRenewBefore] of the directive's lease left, and the heartbeat sent to renew it did not leave more.
 * Unreported: the lease is not this device's to answer for any more.
 */
internal const val LEASE_LAPSED_DROP_REASON = "lease lapsed before the Steam write"

/**
 * Why a create was not run: the account's sent offers, which may hold the offer an earlier lease made, could not
 * be read. Unreported; the read runs again when the backend serves the directive again.
 */
internal const val BIND_READ_FAILED_DROP_REASON = "sent offers unread before a create"

/**
 * The `SteamWriteDeferred` reason of a create held back by `LoopConfig.minWriteTokenLifetime`: the token, not
 * Steam, is the cause, so a host can tell it from back-pressure.
 */
const val TOKEN_EXPIRING_DEFER_REASON = "the Steam token expires before a create could be confirmed"

/**
 * Lifecycle reason for a directive whose action this build does not know. Deliberately says nothing
 * about *what* was asked — [LifecycleEvent.DirectiveDropped.kind] already carries the backend's own
 * token, and this build has no name of its own for the command.
 */
private const val UNSUPPORTED_ACTION_REASON = "refused: this client version does not know this action"

/**
 * Why a report was not sent. Names the *dependency*, not the mechanism: the backend will refuse this exact
 * code with `P2P_PROOF_REQUIRED` until its proof verifies, so sending it is a guaranteed round trip to a
 * rejection. Withheld, not dropped — the dedup baseline is untouched, so the code is re-detected next cycle.
 */
private const val REPORT_AWAITS_PROOF = "withheld until this transition's proof verifies"

/**
 * `TradeStatusReportDeferred.reason` for a decisive report already claimed unproven once. Separate from
 * [REPORT_AWAITS_PROOF] because the two are opposite situations that would otherwise read alike: that one
 * is waiting for a verdict, this one has given up on getting any and has already said so.
 */
private const val REPORT_CLAIM_SPENT = "already reported unproven; awaiting a prover for its proof"

/**
 * `ProofSuppressed.reason` for a transition whose proof this cycle skips because a freshness demand on the
 * same axis is already proving the identical read. Not a failure and not dedup — the report it corroborates
 * waits one cycle rather than buying a second MPC session for the same fact.
 */
private const val SUPERSEDED_BY_DEMAND = "a freshness demand on this axis is proving the same read this cycle"

/**
 * `ProofSuppressed.reason` for a proof withdrawn because the deal's latest heartbeat no longer admits its axis
 * ([com.dmarket.p2p.tracker.model.marketplace.mayProveOn]): the backend has moved the deal to a phase that verifies the
 * other axis, and would refuse this proof as the wrong read. Its transition is asked anew on the axis that counts.
 */
private const val AXIS_NO_LONGER_WATCHED = "the deal's latest watch no longer admits a proof on this axis"

/** `DeadOfferClaimReleased.trigger`: the deal-watch read of a tracked offer saw it closed. */
private const val DEAD_OFFER_TRIGGER_WATCH = "watch"

/** `DeadOfferClaimReleased.trigger`: a suppressed create checked its claimed offer before replaying it. */
private const val DEAD_OFFER_TRIGGER_DUPLICATE = "duplicate"

/** The defer reason a standing cooldown produces, named by the scope it covers. */
private fun CreateOfferResult.Throttled.deferReason(): String = "${scope.name.lowercase()} cooldown standing after a steam refusal"

/**
 * One cycle's allowance of targeted single-trade history reads, shared by every deal in the pass.
 *
 * A bound rather than a rate, and it is per CYCLE rather than per deal on purpose: a deal that stays
 * uncorrelated must be allowed to try again on a later cycle (a history `12` is deliberately withheld until
 * its actor resolves, and it can only resolve on a read), while one wake must not turn into a burst against
 * Steam because a client came back from a long sleep with several deals outside the window at once.
 */
private class TargetedReadBudget(private var remaining: Int) {
    /** Claims one read, or returns `false` when this cycle has spent its allowance. */
    fun take(): Boolean {
        if (remaining <= 0) return false
        remaining--
        return true
    }
}

/** How a write behind a deal claim ([TradeTrackerLoop.withDealClaim]) leaves the claim. */
private sealed interface ClaimEnd {
    /** The write landed: the claim completes with [outcome], replayed to duplicates. */
    data class Completed(val outcome: DirectiveOutcome) : ClaimEnd

    /** Nothing was written: the claim goes, so a genuine retry is free to proceed. */
    data object Released : ClaimEnd

    /** Steam did not answer: the claim stays in flight with [unanswered] until a read settles it. */
    data class Held(val unanswered: UnansweredCreate) : ClaimEnd
}

/**
 * What one cycle's [creates] bind against: [cancelling] are the offers that cycle's `cancel_offer`s target, and
 * [sentOffers] is the account's sent offers, read once for every chain of the cycle. An offer a create of the same cycle
 * makes is not in it, and needs not be: that deal's claim already stops a second create for it.
 */
private class CreateBindScope(val creates: List<Directive>, val cancelling: Set<OfferId>) {
    private val mutex = Mutex()
    private var read: Result<List<SteamSentOffer>>? = null

    /** The cycle's one read: [load] runs for the first caller, every later one gets its result, failure included. */
    suspend fun sentOffers(load: suspend () -> Result<List<SteamSentOffer>>): Result<List<SteamSentOffer>> =
        mutex.withLock { read ?: load().also { read = it } }
}

/** [ClaimEnd.Completed] for a real write's outcome, [ClaimEnd.Released] when there is none. */
private fun DirectiveOutcome?.claimEnd(): ClaimEnd = this?.let(ClaimEnd::Completed) ?: ClaimEnd.Released

/**
 * What one attempt at a Steam **write** directive (`create_offer` / `cancel_offer`) left behind: the [outcome]
 * to report in this cycle's single batched `/trade-actions` call (`null` when there is nothing left to report),
 * whether it reached Steam ([wroteToSteam] — which is what makes its stored outcome prunable once acked), and,
 * for a create, whether the rest of that counterparty's chain should be abandoned ([stopChain], with [reason]
 * for the event that says so).
 *
 * The stop/report split matters because "this directive is done with" and "this counterparty is done for now"
 * are different facts: a buyer-role refusal is the first without the second, a Steam quota refusal is both.
 */
private data class WriteAttempt(
    val outcome: DirectiveOutcome? = null,
    val wroteToSteam: Boolean = false,
    val stopChain: Boolean = false,
    val reason: String? = null,
    /**
     * Set when the attempt was already reported and tallied on its own, outside the batch: a replayed duplicate, or a
     * write whose own report the backend accepted ([LoopConfig.reportEachWrite]).
     */
    val countedOutOfBand: Boolean = false,
    /** A settled cancel's offer code, read off Steam, for `/trade-events` — see [LoopConfig.reportNotActionable]. */
    val offerReport: TradeStatusReport? = null,
    /** Set when the transport could not send this create: the rest of its chain is held back for the same reason. */
    val notSent: CreateOfferResult.NotSent? = null,
) {
    /**
     * Whether this attempt counts towards the cycle's executed-directive tally: a real Steam write always does,
     * and so does anything the backend acknowledged — the same "it wrote, or the backend took our word for it"
     * rule the per-outcome reporting used, now evaluated after the batch's acks are known.
     */
    fun counted(accepted: Map<DirectiveId, Boolean>): Boolean =
        countedOutOfBand || wroteToSteam || (outcome != null && accepted[outcome.directiveId] == true)

    /** The stored outcome this attempt may prune once the backend acks it — only a real write has one. */
    fun prunableId(accepted: Map<DirectiveId, Boolean>): DirectiveId? =
        outcome?.directiveId?.takeIf { wroteToSteam && accepted[it] == true }

    companion object {
        /** Nothing was written and nothing is wrong with the chain — a per-deal guard declined this one. */
        val SKIPPED: WriteAttempt = WriteAttempt()
    }
}

/**
 * The shortest gap between two sent-offers checks the host asked for ([PushSignal.CheckSentOffers], sent when the
 * user opens Steam's trade-offers page). Short so the page shows a fresh verdict; not zero so reloading the page
 * in a loop cannot turn into a stream of Steam reads. Measured against the same persisted stamp as the interval.
 */
internal val HOST_REQUESTED_SENT_OFFERS_FLOOR = 30.seconds

/**
 * How long bytes made but not delivered are sent again rather than proved anew: p2p refuses a proof attested more than
 * an hour before it verifies it (`provenance.max_attestation_age`, §6.2). Counted from before the prove started, so
 * it never outlasts the attestation.
 */
internal val PROOF_RESEND_WINDOW = 1.hours

/** A proof that did not reach DMarket: its bytes, and when the prove that made them started. */
private class UndeliveredProof(val proof: ProofSubmission, val provedFrom: Instant)

/**
 * How many received offers one guard scan asks DMarket about ([DmarketOfferVerifier]); the rest wait for the next
 * scan. One request each, so a page of lookalike offers cannot turn into a burst against DMarket's public limit.
 */
internal const val MAX_DMARKET_VERIFICATIONS_PER_SCAN = 5

private const val HTTP_TOO_MANY_REQUESTS = 429

/** The [LifecycleEvent.SteamReadFailed] axis of a missing DMarket answer. */
private const val IS_TRADE_OUR_AXIS = "is_trade_our"

/**
 * How many heartbeats in a row must fail with a **transient** DMarket server error (5xx) before it is
 * surfaced as [TrackerBlock.DM_CONNECTION_ERROR], so a single server blip doesn't flash the error prompt.
 * A **deterministic** client error (a non-401 4xx such as 404) surfaces on the first failure — retrying
 * it won't help.
 */
private const val SERVER_ERROR_THRESHOLD = 2

/**
 * Steam `ETradeStatus` for a trade-protection rollback — the only history code that carries reversal
 * attribution, and the only one that triggers the notification read.
 */
private const val ROLLBACK_STATUS = 12

/**
 * The IO loop driver for the **C1 trade-tracker** (base `/exchange/v1/p2p/ext/`): the single point
 * that coordinates every port into one cycle.
 *
 * **The cycle:**
 * 1. **heartbeat** — `POST /heartbeat` with `device_id` + `foreground` + `steam_id`; receive
 *    `active_tracking[]` (deals to watch) + `directives[]` (leased commands) + `ttl_seconds`.
 * 2. **execute directives** ([DirectivePlanner]) — `create_offer` / `cancel_offer` (the only Steam
 *    writes; stop at `CreatedNeedsConfirmation`) / `report_inventory`; report each outcome
 *    (`/trade-actions`, `/inventory`). Single-flight by `directive_id`; gated behind [directivesEnabled].
 * 3. **watch + report** ([TrackerTick]) — read both Steam axes for the tracked deals, report **raw**
 *    codes on `/trade-events` (no verdict), and when a deal is `proof_required` submit the decisive
 *    proof on `/notary`.
 *
 * The client decides nothing about settlement or the account — the backend maps the raw codes and reads
 * identity from the Bearer token. There is no `account_id` anywhere in a request.
 *
 * @param deviceId supplies the install-scoped persistent `device_id` (the directive-lease key).
 * @param directivesEnabled whether the loop executes the directives the backend leases to this device.
 *   Defaults to `false`, so a host opts in deliberately; the web facade (`Tracker.start`) enables it.
 * @param notary TLSN proof generator. Defaults to [NoOpNotaryProver] (stub — client-reported) for a host
 *   that supplies no proving context.
 * @param progress per-deal reported-code dedup + handled-directive single-flight; defaults to in-memory.
 * @param claims the deal-keyed guard in front of both non-idempotent Steam writes ([DealWriteGuard]), so
 *   one deal can never get two live offers however many times a caller asks. Must be a **single instance
 *   per process** — its lock is what makes concurrent claims safe.
 */
class TradeTrackerLoop(
    val config: LoopConfig,
    /** Internal for the mobile facade's deal calls (`acceptDeal`, `getDeal`), which go through the loop's own client. */
    internal val marketplace: MarketplaceClient,
    private val steamReader: SteamReadClient,
    private val credentials: SteamCredentialProvider,
    private val scheduler: Scheduler,
    private val clock: Clock,
    private val deviceId: DeviceIdStore,
    private val inventoryReader: SteamInventoryReader = NoOpSteamInventoryReader,
    private val cadence: CadencePolicy = CadencePolicy(config.tunables.cadence),
    private val notary: NotaryProver = NoOpNotaryProver,
    private val offerCreator: SteamOfferCreator = NoOpSteamOfferCreator,
    private val offerCanceller: SteamOfferCanceller = NoOpSteamOfferCanceller,
    private val marketplaceCredentials: MarketplaceCredentialProvider? = null,
    private val progress: TrackerProgressStore = InMemoryTrackerProgressStore(),
    private val claims: DealWriteClaimStore = PersistedDealWriteClaimStore(),
    /**
     * Which decisive transitions were already reported unproven. Persisted for the same reason as the write
     * claims: the backend refuses such a report (the place is enforced), so the transition is re-detected on
     * every cycle, and an in-memory marker would be forgotten on nearly every MV3 respawn — turning "claim
     * this closure once" into "re-POST it forever".
     */
    private val unprovenClaims: UnprovenClaimStore = PersistedUnprovenClaimStore(),
    /**
     * The `create_offer` back-pressure ledger. Persisted by default for the same reason the claim store is:
     * the heartbeat TTL is shorter than the MV3 idle timeout, so an in-memory cooldown would be forgotten on
     * nearly every wake and the client would re-hit a partner Steam is still refusing.
     */
    private val throttle: SteamWriteThrottleStore = PersistedSteamWriteThrottleStore(config.tunables.steamWrites),
    private val loopState: LoopStateStore = InMemoryLoopStateStore(),
    private val pushChannel: PushChannel = NoOpPushChannel,
    private val directivesEnabled: Boolean = false,
    private val eventObserver: EventObserver = NoOpEventObserver,
    /**
     * Resolves who reversed a trade, for history rollback reports only. Defaults to the no-op, so
     * attribution is opt-in and an unwired host simply reports rollbacks without an initiator.
     */
    private val notifications: SteamNotificationReader = NoOpSteamNotificationReader,
    /**
     * The proof-generation back-pressure ledger. Persisted by default for the same reason [throttle] is, and
     * the cost it bounds is larger: every attempt is a full MPC session (~30 MB measured), so a cooldown
     * forgotten on each MV3 respawn would be re-spent on every wake.
     */
    private val notaryThrottle: NotaryProofThrottleStore =
        PersistedNotaryProofThrottleStore(config.tunables.notary.breaker),
    /**
     * Jitter for the freshness axis's retry ladder ([ProofFreshness.refused]). Injectable for the same reason
     * the throttle stores take one — the draw is the thing under test — and defaulted so no host changes.
     */
    private val random: Random = Random.Default,
    /**
     * The suspicious-offer check's leases, trusted partners, reported offers and scan time ([checkSentOffers]).
     * `null` turns the check off, leases included; [com.dmarket.p2p.tracker.runtime.TradeTrackerCore.createLoop]
     * passes a persisted store, so every host built through it has the check on.
     */
    private val offerGuard: OfferGuardStore? = null,
    /**
     * Whether [checkSentOffers] also reads and checks the offers sent TO this account ([SteamReadClient.offers]).
     * Off by default so a host that wires its own ports keeps today's sent-only read; the web facade turns it on.
     */
    private val scanReceivedOffers: Boolean = false,
    /**
     * DMarket's answer to "is this offer yours?", for received offers named like DMarket when
     * `TrackerConfig.receivedOfferNameCheck` is on. `null` means no answer for any offer, so no name-based warning.
     */
    private val offerVerifier: DmarketOfferVerifier? = null,
    /**
     * The lease fence's clock (mobile: `elapsedRealtime` / `mach_continuous_time`, which run through sleep). With it, a
     * Steam write starts only inside its directive's lease, counted from when the request that served the directive
     * was sent. `null` (web, headless) turns the fence off.
     */
    private val leaseClock: ElapsedClock? = null,
    /**
     * Where an end-of-deal proof goes after it was sent ([ProofArchiveStore.endsDeal]), pruned by expiry before each
     * transition proof pass. Every host (mobile, web, headless) passes [NoProofArchive]: the device keeps no sent
     * proof.
     */
    private val proofArchive: ProofArchiveStore = NoProofArchive,
    /**
     * Where proofs are made (ADR-0004): the cycle hands each needed proof to it and returns, and the finished proof is
     * delivered by a coroutine in [reportScope]. `null` (web, mobile: no pool) makes the proof inline in the cycle, as
     * before.
     */
    private val proofScheduler: ProofScheduler? = null,
    /** The tracker's supervised scope, which runs the delivery of a finished proof; required with [proofScheduler]. */
    private val reportScope: CoroutineScope? = null,
) {
    init {
        require(proofScheduler == null || reportScope != null) { "a proofScheduler needs the reportScope that delivers its proofs" }
        // A proven write is a write the PROVER performs — TLSN requires the prover to be the TLS client, so
        // there is no way to witness the POST `SteamOfferCreator` already made. Enabling one therefore has to
        // *replace* this loop's own write, and that routing is not built: leaving it unguarded would mean two
        // creates for one directive, i.e. two live Steam offers against a partner quota of five.
        //
        // So the definitions, the specs and the IO edge all exist and are exercisable through the debug
        // harness, and the one thing that cannot happen quietly is a double write.
        // Read off the resolved `ProvenRead`, never off the kind: `method != "GET"` is the single fact that
        // makes something a write, and a second copy of it on the enum is the one that would drift — leaving
        // this guard, which exists precisely to catch a write, reading the stale answer.
        val notary = config.tunables.notary
        val writes = notary.enabledReads.filter { notary.provenRead(it).isWrite }
        require(writes.isEmpty()) {
            "NotaryConfig.enabledReads names $writes, and a proven write is performed BY the prover — the " +
                "directive loop has no routing to hand its write over, so enabling one here would create " +
                "twice. Inspect write specs with the debug harness's provenReadSpec probe until that " +
                "routing exists."
        }
    }

    /**
     * The page's "create trade" trigger, answered from the backend's own `create_offer` directive for [dealId].
     *
     * The directive comes from this device's own `POST /p2p/deals/{id}/create-trade`, the call the page has already
     * made: it answers with the deal's `createOffer` at once, and repeating it is safe while the deal is COMMITTED.
     * A heartbeat cannot serve it here, because `StartDelivery` parks the directive's lease under the caller for two
     * minutes (DMA-610). The directive runs through the heartbeat's own directive path ([executeDirectives]): the
     * `directive_id` single-flight, the deal claim, the account and role guards, the throttle, and the `/trade-actions`
     * report. One heartbeat follows a create, so the tracking list picks up the new offer; an instance with no heartbeat
     * yet also sends one first, because the account guard needs the linked Steam id it carries.
     *
     * Nothing the caller could supply reaches Steam, because nothing is taken from the caller but the deal id: the
     * counterparty, the items and the trade token come from the backend's directive and the account binding from
     * the last heartbeat's `linkedSteamId`. It replaced a host entry that built the offer from the page's own fields,
     * which let a script on the page pick the counterparty.
     *
     * First match wins:
     * - the deal's create ran while this call waited (from the call, or from a heartbeat that leased it), or was
     *   refused, deferred, or suppressed as a duplicate → that result;
     * - the session is on the wrong Steam account → [CreateOfferResult.AccountMismatch], without calling the backend;
     * - the call is refused (a `reasonCode`) → [CreateOfferResult.Failed] with [DELIVERY_REFUSED_ERROR];
     * - the call carries no `createOffer` and the deal's claim answers → [settleWithoutDirective] (already created,
     *   still in flight);
     * - the deal is not COMMITTED, or no call carried `createOffer` once [LoopConfig.createDirectiveRetryDelays] ran
     *   out → [CreateOfferResult.Failed] with [NO_CREATE_DIRECTIVE_ERROR];
     * - [timeout] elapsed first → [CreateOfferResult.CreateInFlight]. The work goes on regardless, so the create can
     *   still run, and a later call answers with it from the deal's claim.
     *
     * Concurrent calls for one deal share one wait and one series of calls.
     *
     * Each call is the seller's consent for the deal's current attempt. When an earlier offer failed in Steam and the
     * backend has prepared a replacement, the call consents to the replacement and a new offer follows, so a host calls
     * this only on the seller's own request, never as an automatic retry after a failure. An answer with neither
     * `createOffer` nor a reason code means the offer is already bound to the deal, or another of the seller's installs
     * holds the directive: the retry does not change that, and only this device's claim turns it into an answer other
     * than [CreateOfferResult.Failed].
     *
     * [exclusive] runs the work (the calls, the create, the heartbeats around it) for a host that serialises its own
     * cycles: the mobile facade runs it under its cycle lock, with its proof gate set. The wait counts from the call.
     */
    suspend fun awaitDirectiveOutcome(
        dealId: DealId,
        timeout: Duration,
        cycleScope: CoroutineScope,
        exclusive: suspend (work: suspend () -> Unit) -> Unit = { it() },
    ): CreateOfferResult {
        val (waiter, owner) = createWaitersLock.withLock {
            // A completed waiter belongs to a run that is still finishing; a new call asks again rather than
            // being handed that run's answer.
            val existing = createWaiters[dealId]?.takeUnless { it.isCompleted }
            if (existing != null) {
                existing to false
            } else {
                CompletableDeferred<CreateOfferResult>().also { createWaiters[dealId] = it } to true
            }
        }
        if (owner) {
            cycleScope.launch {
                try {
                    exclusive { createFromDelivery(dealId, waiter) }
                } finally {
                    withContext(NonCancellable) {
                        createWaitersLock.withLock { if (createWaiters[dealId] === waiter) createWaiters.remove(dealId) }
                    }
                    // A run torn down mid-way (stopTracker) said nothing about the create either way.
                    waiter.complete(CreateOfferResult.CreateInFlight(dealId))
                }
            }
        }
        return withTimeoutOrNull(timeout) { waiter.await() } ?: CreateOfferResult.CreateInFlight(dealId)
    }

    /** The last `create-trade` call of each deal's latest [awaitDirectiveOutcome] run; guarded by [createWaitersLock]. */
    private val deliveryCalls = mutableMapOf<DealId, Result<DealActionResult>>()

    /**
     * The last `POST /create-trade` call [awaitDirectiveOutcome] made for [dealId] in its latest run, answered or failed;
     * `null` when that run made none (a wrong-account session, or a claim that answered first). Read by the mobile
     * facade to say why a run ended without a directive.
     */
    internal suspend fun lastDeliveryCall(dealId: DealId): Result<DealActionResult>? = createWaitersLock.withLock { deliveryCalls[dealId] }

    /** [awaitDirectiveOutcome]'s work: asks the backend for [dealId]'s `create_offer`, then runs it. */
    private suspend fun createFromDelivery(dealId: DealId, waiter: CompletableDeferred<CreateOfferResult>) {
        createWaitersLock.withLock { deliveryCalls.remove(dealId) }
        // An instance with no heartbeat yet sends one first: the linked Steam id the account guard compares with is
        // held in memory only, so on a respawned worker that guard would otherwise have nothing to compare.
        if (lastActiveTracking == null) heartbeatNow()
        if (waiter.isCompleted) return
        accountMismatch()?.let {
            waiter.complete(it)
            return
        }
        val retryDelays = config.createDirectiveRetryDelays.iterator()
        while (!waiter.isCompleted) {
            // A failed call is repeated like an empty answer: it says nothing about the deal. A 401 has already been
            // refreshed and retried inside the client. The last call is kept for the mobile facade, which tells the
            // user why the run ended without a directive.
            val sentAt = leaseClock?.elapsed()
            val call = runCatching { marketplace.startDelivery(dealId) }.onFailure { if (it is CancellationException) throw it }
            createWaitersLock.withLock { deliveryCalls[dealId] = call }
            val delivery = call.getOrNull()
            // `create-trade` leases the create to this device, as a heartbeat does (DMA-610).
            if (sentAt != null) recordLeases(listOfNotNull(delivery?.createOffer), sentAt)
            delivery?.reasonCode?.takeIf { it.isNotBlank() }?.let { code ->
                waiter.complete(CreateOfferResult.Failed("$DELIVERY_REFUSED_ERROR: $code"))
                return
            }
            val directive = delivery?.createOffer
            if (directive != null) {
                // The directive path answers the waiter, except for a directive already handled here: the claim does.
                runRelayedDirective(directive)?.let { waiter.complete(it) }
                if (!waiter.isCompleted) settleWithoutDirective(dealId)?.let { waiter.complete(it) }
                val result = if (waiter.isCompleted) waiter.await() else null
                if (result is CreateOfferResult.NeedsConfirmation || result is CreateOfferResult.Created) heartbeatNow()
                break
            }
            settleWithoutDirective(dealId)?.let { waiter.complete(it) }
            // UNKNOWN is a state this build cannot name (a frozen rescue among them), so it is asked again, not refused.
            val closed = delivery != null && delivery.state != P2PDealState.COMMITTED && delivery.state != P2PDealState.UNKNOWN
            if (waiter.isCompleted || closed || !retryDelays.hasNext()) break
            delay(retryDelays.next())
        }
        waiter.complete(CreateOfferResult.Failed(NO_CREATE_DIRECTIVE_ERROR))
    }

    /** One forced heartbeat cycle, rescheduled like any other. */
    private suspend fun heartbeatNow() {
        forceHeartbeatNow()
        runOnceReporting()
        runCatching { scheduler.schedule(nextWakeDelay()) }
    }

    /**
     * Runs a `create_offer` served by `POST /create-trade` through [executeDirectives], as if the last heartbeat had
     * leased it: that heartbeat's `linkedSteamId` backs the account guard and its tracking list, when there is one,
     * the role guard. When that heartbeat could not be sent the list is empty: the backend serves a deal's `createOffer` to its seller
     * only (anyone else gets `403 P2P_NOT_A_PARTICIPANT`), so the call itself is the role check. `null` when the
     * directive path ran (it answers the waiter itself); otherwise why it could not.
     */
    private suspend fun runRelayedDirective(directive: Directive): CreateOfferResult? = cycleMutex.withLock {
        val tracking = lastActiveTracking.orEmpty()
        if (!directivesEnabled || (config.requireLinkedSteamId && lastLinkedSteamId == null)) {
            return@withLock CreateOfferResult.Failed(NO_CREATE_DIRECTIVE_ERROR)
        }
        otherAccountSession()?.let { other ->
            setMismatchTokenSteamId(other)
            return@withLock accountMismatch()
        }
        val credential = credentials.current() ?: return@withLock CreateOfferResult.Failed(NO_STEAM_SESSION_CREATE_ERROR)
        val leased = HeartbeatResponse(activeTracking = tracking, directives = listOf(directive), linkedSteamId = lastLinkedSteamId)
        executeDirectives(leased, credential)
        null
    }

    /** Final, and decided without the backend: no call can change which Steam account is signed in. */
    private fun accountMismatch(): CreateOfferResult.AccountMismatch? =
        mismatchTokenSteamId?.let { token -> CreateOfferResult.AccountMismatch(lastLinkedSteamId ?: token, token) }

    /**
     * The answer for a deal whose `create_offer` this device cannot or need not run. A wrong-account verdict blocks
     * every Steam write before directives run, so it is the answer when set. Otherwise the deal's claim says whether this
     * device already created the offer (the backend no longer leases a create for it, so the page's retry gets that
     * offer back as a duplicate) or is still creating it. With neither, `null`, and [awaitDirectiveOutcome] asks the
     * backend again.
     */
    private suspend fun settleWithoutDirective(dealId: DealId): CreateOfferResult? {
        accountMismatch()?.let { return it }
        val claim = claims.all().firstOrNull { it.dealId == dealId && it.action == DirectiveAction.CREATE_OFFER }
        claim?.outcome?.steamOfferId?.let { return CreateOfferResult.AlreadyCreated(it) }
        if (claim?.phase == ClaimPhase.IN_FLIGHT) return CreateOfferResult.CreateInFlight(dealId)
        return null
    }

    /** Hands [result] to an [awaitDirectiveOutcome] call waiting on [directive]'s deal, if there is one. */
    private suspend fun resolveCreateWaiter(directive: Directive, result: CreateOfferResult) {
        val dealId = directive.dealId ?: return
        createWaitersLock.withLock { createWaiters[dealId] }?.complete(result)
    }

    /**
     * Re-reports a completed claim's stored outcome under the **requesting** [directiveId] and returns it.
     * The duplicate caller is holding a different, still-unreported lease — the backend keeps it (and the
     * deal) parked until its TTL expires unless we answer it, and the honest answer is the offer the first
     * write already produced. Same `steam_offer_id`, so the backend sees a restatement, never a second offer.
     */
    private suspend fun resendClaimedOutcome(claim: DealWriteClaim, directiveId: DirectiveId): DirectiveOutcome? {
        val stored = claim.outcome ?: return null
        val restated = stored.copy(directiveId = directiveId, dealId = claim.dealId)
        val accepted = reportOutcome(restated)
        // Record it as handled either way: the directive_id must never reach the Steam write again. An
        // unaccepted report keeps the stored outcome so the heartbeat's resend path retries it.
        markHandled(restated)
        if (accepted) pruneOutcome(directiveId)
        return restated
    }

    /**
     * Reports a directive outcome on `/trade-actions`, surfacing a rejected or failed report as a
     * [LifecycleEvent.DirectiveReportFailed] (an unaccepted report leaves the backend's device lease
     * held until its TTL expires — invisible in the session log without this). Returns the ack's
     * `accepted`, `false` when the call threw.
     */
    private suspend fun reportOutcome(outcome: DirectiveOutcome): Boolean = reportOutcomes(listOf(outcome))[outcome.directiveId] == true

    /**
     * Reports [outcomes] on `/trade-actions` in **one** call and returns which of them the backend accepted,
     * keyed by `directive_id`. Every unaccepted outcome — rejected, absent from the response, or lost to a
     * throw that failed the whole batch — gets its own [LifecycleEvent.DirectiveReportFailed], because an
     * unaccepted report leaves that directive's lease held until its TTL expires and is invisible in the
     * session log otherwise.
     *
     * Absent is deliberately read as **not** accepted: the caller keeps the stored outcome and resends it when
     * the backend re-leases, which is strictly safer than assuming silence meant success and pruning it.
     */
    private suspend fun reportOutcomes(outcomes: List<DirectiveOutcome>): Map<DirectiveId, Boolean> =
        reportOutcomeAcks(outcomes).associate { it.outcome.directiveId to it.accepted }

    /**
     * [reportOutcomes] with each outcome's ack. An outcome absent from the response, or in a call that threw, has
     * [DirectiveAcknowledgement.NO_RESULT] for its reason; any other unaccepted one the backend rejected.
     */
    private suspend fun reportOutcomeAcks(outcomes: List<DirectiveOutcome>): List<DirectiveOutcomeAck> {
        if (outcomes.isEmpty()) return emptyList()
        val result = runCatchingUnlessCancelled { marketplace.reportDirectives(outcomes) }
        // Non-null only when the call itself failed, in which case it is the reason for every action in the
        // batch — more informative than the matcher's "no result", which is about a response that did arrive.
        val transportFailure = result.exceptionOrNull()?.redactedSummary()
        val paired = DirectiveAcknowledgement.match(outcomes, result.getOrNull().orEmpty())
        paired.forEach { ack ->
            if (ack.accepted) return@forEach
            emit(
                LifecycleEvent.DirectiveReportFailed(
                    kind = ack.outcome.action.wireName,
                    directiveId = ack.outcome.directiveId.value,
                    // The backend's own string is scrubbed + capped like a failure summary: it is unbounded
                    // and can echo the request it rejected, and this event may be forwarded by the host.
                    reason = transportFailure ?: ack.reason.redactedRemoteText(),
                ),
            )
        }
        return paired
    }

    /**
     * Answers the planner's [refusals] on `/trade-actions` — the directives this client will not run.
     *
     * **In a call of its own, and that isolation is the point rather than a structuring preference.**
     * These two statuses are minted client-side (the wire field is a plain string, so they can be), and
     * [reportOutcomes] treats any non-2xx as a failure of the *whole* batch. Sharing the write batch
     * would mean a gateway that rejects a token it does not recognise also voids the acknowledgements of
     * every real create and cancel in the same call — leaving their stored outcomes unpruned and their
     * leases held for a reason that has nothing to do with them.
     *
     * Nothing is stored and nothing is marked handled: a refusal report is a pure function of the
     * heartbeat, so an unaccepted one is simply re-derived when the backend re-leases the directive.
     * Storing it could not work anyway — an unknown action does not parse back out of the outcome store —
     * and marking it handled would route the re-lease into [resendHandledOutcomes], which has no row to
     * resend and would report a skip on every beat instead.
     */
    private suspend fun reportRefusals(refusals: List<DirectiveRefusal>) {
        if (refusals.isEmpty()) return
        reportOutcomes(
            refusals.map { (directive, status, reason) ->
                DirectiveOutcome(
                    directiveId = directive.directiveId,
                    action = directive.action,
                    status = status,
                    dealId = directive.dealId,
                    error = reason,
                    rawAction = directive.rawAction,
                )
            },
        )
    }

    /**
     * Runs a non-idempotent Steam write for [dealId] behind the deal-keyed claim guard — the single choke
     * point in front of both write surfaces of the directive path ([runCreate] / [runCancel]).
     *
     * The claim take is atomic in the store, so this is also what serialises **concurrent** callers:
     * concurrent create chains in one cycle, and genuinely parallel threads on mobile.
     *
     * [write] returns its own result plus how the claim ends ([ClaimEnd]): completed with the outcome of a **real
     * Steam write**, released when nothing was written (a rejected create) so a genuine retry is free to proceed, or
     * held in flight for a create Steam did not answer ([reconcileUnansweredCreates] settles it). A throw releases
     * it too: a leaked in-flight claim would block the deal until the TTL backstop. A cancellation once
     * [heldIfCancelled] names an unanswered create (its POST started) holds the claim as that create instead, so a
     * later cycle, in this process or the next, settles it from the account's sent offers. Both are written under
     * [NonCancellable]: in a cancelled coroutine the store would skip its lock and write, leaving a bare in-flight
     * claim on disk that nothing settles.
     *
     * [credential] is passed by the two create sites only. With it, a completed claim is not replayed until
     * its offer has been checked on Steam ([releaseIfOfferDead]): a dead offer releases the claim and the
     * write proceeds as a replacement.
     */
    private suspend fun <T> withDealClaim(
        dealId: DealId?,
        action: DirectiveAction,
        directiveId: DirectiveId,
        onDuplicate: suspend (ClaimVerdict.Duplicate) -> T,
        credential: SteamCredential? = null,
        heldIfCancelled: () -> UnansweredCreate? = { null },
        write: suspend () -> Pair<T, ClaimEnd>,
    ): T {
        // A deal-less write cannot be claim-guarded. Only report_inventory is deal-less and it never routes
        // here (a re-scan is idempotent), so this is the malformed-directive case: proceed rather than
        // strand it — the planner's own validation is what rejects those.
        if (dealId == null) return write().first
        val key = DealWriteKey(dealId, action)
        val ttl = config.tunables.writeClaims.claimTtl
        val now = clock.now()
        val pending = DealWriteClaim(dealId, action, ClaimPhase.IN_FLIGHT, now, directiveId)
        var verdict = claims.claim(pending, now, ttl)
        if (verdict is ClaimVerdict.AlreadyCompleted && credential != null && releaseIfOfferDead(verdict.claim, credential)) {
            // Re-taken rather than assumed: a concurrent caller may have claimed the deal in between, and then
            // this one is its duplicate like any other.
            verdict = claims.claim(pending, now, ttl)
        }
        if (verdict is ClaimVerdict.Duplicate) {
            emit(
                LifecycleEvent.DuplicateWriteSuppressed(
                    kind = action.wireName,
                    dealId = dealId.value,
                    directiveId = directiveId.value,
                    phase = verdict.claim.phase.name,
                    steamOfferId = verdict.claim.outcome?.steamOfferId?.value,
                ),
            )
            return onDuplicate(verdict)
        }
        val (result, end) = try {
            write()
        } catch (t: Throwable) {
            val held = (t as? CancellationException)?.let { heldIfCancelled() }
            withContext(NonCancellable) {
                if (held != null) {
                    emit(LifecycleEvent.CreateUnanswered(dealId.value, directiveId.value, t.redactedSummary()))
                    claims.replace(pending, pending.copy(unanswered = held))
                } else {
                    claims.release(setOf(key))
                }
            }
            throw t
        }
        when (end) {
            is ClaimEnd.Completed -> claims.complete(key, end.outcome)
            ClaimEnd.Released -> claims.release(setOf(key))
            is ClaimEnd.Held -> claims.replace(pending, pending.copy(unanswered = end.unanswered))
        }
        return result
    }

    /**
     * Checks a completed create [claim]'s offer on Steam before it is replayed, and releases the claim when
     * the offer is dead. Returns whether it was released.
     *
     * The watch path releases such claims as soon as it reads the offer, but it only reads offers the backend
     * still tracks, and a replacement can be leased in the same heartbeat that stops tracking the dead one
     * (or while this device was not running). A duplicate create is rare, so the one targeted read it costs
     * is cheap insurance. An unreadable or unknown offer counts as alive: replaying it is today's behaviour,
     * and a second live offer is the worse failure.
     */
    private suspend fun releaseIfOfferDead(claim: DealWriteClaim, credential: SteamCredential): Boolean {
        if (claim.action != DirectiveAction.CREATE_OFFER) return false
        val offerId = claim.outcome?.steamOfferId ?: return false
        val snapshots = runCatching { steamReader.offerSnapshots(credential, setOf(offerId)) }.getOrElse {
            emit(LifecycleEvent.SteamReadFailed("offer", it.redactedSummary()))
            return false
        }
        return releaseDeadOfferClaims(snapshots.filterKeys { it == offerId }, DEAD_OFFER_TRIGGER_DUPLICATE)
    }

    /**
     * Releases every completed create claim whose offer [snapshots] show closed without a trade
     * ([DealWriteGuard.isDeadOffer]), so the deal's next create makes a new offer. Returns whether any was.
     */
    private suspend fun releaseDeadOfferClaims(snapshots: Map<OfferId, SteamOfferSnapshot>, trigger: String): Boolean {
        val dead = snapshots.filterValues { DealWriteGuard.isDeadOffer(it.state) }
        if (dead.isEmpty()) return false
        val released = claims.releaseDeadOffers(dead.keys)
        released.forEach { claim ->
            val offerId = claim.outcome?.steamOfferId ?: return@forEach
            val state = dead[offerId]?.state ?: return@forEach
            emit(LifecycleEvent.DeadOfferClaimReleased(claim.dealId.value, offerId.value, state, trigger))
        }
        return released.isNotEmpty()
    }

    /**
     * Emit a lifecycle event to the (optional) observer; never lets a sink failure break the cycle.
     *
     * Mobile: every failed Steam read passes here, and its 401/403 may have ended the session. That is recorded first, so
     * [blockingState] says it in this very cycle.
     */
    private suspend fun emit(event: LifecycleEvent) {
        if (event is LifecycleEvent.SteamReadFailed && config.steamSessionInVault && credentials.sessionMissing) {
            setSteamSessionMissing(true)
        }
        if (eventObserver !== NoOpEventObserver) runCatching { eventObserver.onEvent(event) }
    }

    /**
     * Pre-write wrong-account guard in front of **both** Steam write surfaces ([runCreate] and [runCancel]). Returns
     * `true` when the write may proceed; otherwise it emits the matching event and returns `false` so the
     * caller aborts before any Steam request. [kind] names the write for that event.
     *
     * It checks **both** Steam identity axes, because they authenticate differently and either one being
     * the wrong account is enough to make the write land on the wrong account:
     *
     * 1. **The read/DMarket axis** — [expected] (the DMarket-linked Steam id, from the heartbeat; never from a
     *    host or a page) against [token], the held credential's `subjectSteamId`. Steam *reads* pass that
     *    credential as an `access_token`, so this is what binds the account we report on.
     * 2. **The write axis** — the browser's `steamLoginSecure` cookie session against [token]. The two
     *    writes POST with the ambient cookie session and never use the credential they are handed, so axis
     *    1 can read MATCH — both of its ids being the *token's* account — while the cookie belongs to
     *    somebody else and the create or cancel goes out from that account. Nothing else covers this
     *    (see [SteamCredentialProvider.sessionBelongsTo]).
     *
     * Axis 2 is checked here, immediately before the write, rather than only where the credential is
     * acquired: [SteamCredentialProvider] already refuses to hand out a credential whose account the
     * cookie has moved away from, which is what converges the whole client (and the host's
     * [TrackerBlock.STEAM_ACCOUNT_MISMATCH] prompt) onto the truth — but a directive-path write happens
     * later in the same cycle than that acquisition, and an account switch inside that window would
     * otherwise be written before the next cycle noticed. One cookie read, no network.
     *
     * Both axes fail **open** on an unknown answer (an absent [expected], an unreadable cookie), so a
     * missing backend field or a cookie-store hiccup never blocks a legitimate write.
     */
    private suspend fun accountAllowsWrite(expected: SteamId?, token: SteamId, kind: String): Boolean {
        if (AccountBinding.evaluate(expected, token) == AccountBindingStatus.MISMATCH) {
            expected?.let { emit(LifecycleEvent.LinkedSteamIdMismatch(it.value, token.value)) }
            return false
        }
        if (!credentials.sessionBelongsTo(token)) {
            emit(LifecycleEvent.SteamSessionAccountMismatch(kind, token.value))
            return false
        }
        return true
    }

    /**
     * The buyer-role write guard shared by both write entry points ([runCreate], [runCancel]): `true` when
     * [DealRoleBinding] allows the write, otherwise it reports the refusal and returns `false`. [activeTracking]
     * is the tracking list of the heartbeat that leased the directive, so there is no "no heartbeat yet" case.
     *
     * The refusal is **reported** (FAILED) rather than silently dropped, on the wrong-account guard's
     * reasoning: an unanswered directive keeps the backend's lease until its TTL and is then re-leased
     * forever, so the deal stalls invisibly on both sides. It is **not** marked handled — nothing reached
     * Steam, so a re-lease is simply re-refused, and a corrected `role` on a later heartbeat lets the same
     * write proceed. [LifecycleEvent.DirectiveDropped] carries the why (the counterpart of
     * [LifecycleEvent.LinkedSteamIdMismatch] on the account axis).
     */
    private suspend fun roleAllowsWrite(activeTracking: List<TrackedDeal>, directive: Directive): Boolean {
        if (DealRoleBinding.allowsWrite(activeTracking, directive.dealId)) return true
        // A create that never reached Steam is not answered FAILED where that would fault the seller.
        val report = directive.action != DirectiveAction.CREATE_OFFER || config.reportUnsentCreates
        if (report) reportOutcome(directive.outcome(DirectiveStatus.FAILED, error = BUYER_ROLE_WRITE_ERROR))
        emit(directive.dropped(BUYER_ROLE_WRITE_ERROR))
        if (!report) return false
        emit(directive.executedFailed(BUYER_ROLE_WRITE_ERROR))
        return false
    }

    /**
     * The create-surface back-pressure gate, in front of every create ([runCreate], through its chain). Returns `null` when the write may proceed, or the [CreateOfferResult.Throttled] to
     * answer with — Steam already refused a create for this partner (or the whole surface) recently, and
     * pushing again before the cooldown elapses is what turns a per-partner quota refusal into Steam
     * refusing the surface outright. Nothing is reported — no write was attempted, so there is no outcome (see
     * [emitDeferredCreate]).
     */
    private suspend fun throttledCreate(partner: SteamId): CreateOfferResult.Throttled? {
        val now = clock.now()
        val gate = throttle.gate(partner, now)
        if (gate !is WriteGate.Blocked) return null
        return CreateOfferResult.Throttled(gate.scope, SteamWriteThrottle.retryAfterSeconds(gate.until, now))
    }

    /**
     * Folds one finished create for [partner] into the throttle: a real write clears their cooldown, a
     * [CreateOfferResult.Failed] is classified from Steam's own error text and may open one.
     *
     * The results that never reached Steam ([CreateOfferResult.AccountMismatch] and the two duplicate
     * verdicts) are ignored on purpose: they say nothing about Steam's willingness to accept a create, and
     * treating them as failures would park a partner over a client-side guard.
     */
    private suspend fun recordCreateResult(partner: SteamId, result: CreateOfferResult) {
        val kind = when (result) {
            is CreateOfferResult.NeedsConfirmation, is CreateOfferResult.Created -> null
            // Re-derived from the text rather than read off `result.cause`, deliberately. The two agree by
            // construction ([SteamCreateFailureCause.kind]), and the cost is one substring scan on a failure
            // path — but a future write site that forgot [diagnosed] would otherwise hand the throttle a
            // default OTHER and silently stop parking anything, which is how an account earns a trade block.
            // Reading it here instead means such a slip costs the host a cause code, not the back-pressure.
            is CreateOfferResult.Failed -> SteamWriteThrottle.classify(result.error, config.tunables.steamWrites)
            else -> return
        }
        throttle.onResult(partner, kind, clock.now())
    }

    /**
     * Folds a failed bind read ahead of [partner]'s create into the throttle, as [recordCreateResult] folds a refused
     * POST: a 429 parks the whole create surface (Steam throttles the account's requests, not one partner), a read
     * that never got an answer counts towards the global breaker. Any other failure parks nothing.
     */
    private suspend fun recordBindReadFailure(partner: SteamId, failure: Throwable) {
        val kind = when {
            failure is SteamRateLimitedException -> SteamWriteFailureKind.RATE_LIMITED_SURFACE
            failure is HttpStatusException && failure.statusCode == HTTP_TOO_MANY_REQUESTS -> SteamWriteFailureKind.RATE_LIMITED_SURFACE
            failure is HttpTransportException -> SteamWriteFailureKind.TRANSPORT
            else -> return
        }
        throttle.onResult(partner, kind, clock.now())
    }

    /**
     * Attaches the [SteamCreateFailureCause] to a finished create, so Steam's free-form refusal text is read
     * **once** — here, against the host-suppliable markers this loop holds — and travels onwards as an enum.
     *
     * Without it every consumer re-parses that string: the JS facade's outcome JSON, the extension's page
     * bridge, a mobile UI. Each would drift from the others and from the throttle, and each would have to
     * inspect text that may carry urls, ids or the counterparty's persona. Non-failures pass through.
     */
    private fun CreateOfferResult.diagnosed(): CreateOfferResult = when (this) {
        is CreateOfferResult.Failed -> copy(cause = SteamWriteThrottle.classifyCause(error, config.tunables.steamWrites))
        else -> this
    }

    /**
     * What to hold this create's deal claim with, when [result] got no answer from Steam
     * ([SteamCreateFailureCause.TRANSPORT]) and [LoopConfig.unansweredCreateGrace] is set — said with a
     * [LifecycleEvent.CreateUnanswered]; `null` otherwise, and for a deal-less create, which has no claim to hold.
     */
    private suspend fun holdIfUnanswered(result: CreateOfferResult, directive: Directive): UnansweredCreate? {
        if (config.unansweredCreateGrace == null) return null
        val failed = result as? CreateOfferResult.Failed ?: return null
        if (failed.cause != SteamCreateFailureCause.TRANSPORT) return null
        val dealId = directive.dealId ?: return null
        val partner = directive.partnerSteamId ?: return null
        emit(LifecycleEvent.CreateUnanswered(dealId.value, directive.directiveId.value, failed.error))
        return UnansweredCreate(partner, directive.assetIds.toSet(), directive.deadline)
    }

    /** Whether a create Steam did not answer is held for [reconcileUnansweredCreates] to settle. */
    private suspend fun holdsUnansweredCreate(): Boolean = config.unansweredCreateGrace != null &&
        directivesEnabled &&
        claims.all().any { it.phase == ClaimPhase.IN_FLIGHT && it.unanswered != null }

    /** What a create whose answer is this offer, found among the account's sent offers, produced. */
    private fun SteamSentOffer.createResult(): CreateOfferResult =
        if (state == STEAM_OFFER_NEEDS_CONFIRMATION) CreateOfferResult.NeedsConfirmation(offerId) else CreateOfferResult.Created(offerId)

    /** This create's outcome, from the [CreateOfferResult] its Steam write produced. */
    private fun Directive.createOutcome(result: CreateOfferResult): DirectiveOutcome = when (result) {
        is CreateOfferResult.NeedsConfirmation -> outcome(DirectiveStatus.NEEDS_CONFIRMATION, steamOfferId = result.offerId.value)
        is CreateOfferResult.Created -> outcome(DirectiveStatus.SUCCESS, steamOfferId = result.offerId.value)
        is CreateOfferResult.Failed -> outcome(DirectiveStatus.FAILED, error = result.error)
        // A SteamOfferCreator never returns AccountMismatch or either duplicate verdict (the guards in front of every
        // write short-circuit first); handled defensively as a FAILED outcome to keep the write path exhaustive and safe.
        is CreateOfferResult.AccountMismatch -> outcome(DirectiveStatus.FAILED, error = ACCOUNT_MISMATCH_ERROR)
        is CreateOfferResult.AlreadyCreated, is CreateOfferResult.CreateInFlight ->
            outcome(DirectiveStatus.FAILED, error = DUPLICATE_WRITE_ERROR)
        // Unreachable: a throttled create is answered before any write, and a creator never throttles itself.
        is CreateOfferResult.Throttled -> outcome(DirectiveStatus.FAILED, error = THROTTLED_WRITE_ERROR)
        // Unreachable: a paused create is dropped before any write.
        CreateOfferResult.CreatesPaused -> outcome(DirectiveStatus.FAILED, error = CREATES_PAUSED_DROP_REASON)
        // Unreachable: a create that was not sent is deferred in runCreate, before an outcome is made.
        is CreateOfferResult.NotSent -> outcome(DirectiveStatus.FAILED, error = result.reason)
    }

    /**
     * The [LifecycleEvent.DirectiveExecuted] of [outcome], naming [offerId]: the offer a create made (the outcome's), or
     * the offer a `cancel_offer` cancelled, which the event carries although the cancel's report to DMarket does not.
     */
    private suspend fun emitExecuted(outcome: DirectiveOutcome, offerId: OfferId? = outcome.steamOfferId) = emit(
        LifecycleEvent.DirectiveExecuted(
            outcome.action.wireName,
            outcome.status.name,
            offerId?.value,
            outcome.dealId?.value,
            outcome.error,
        ),
    )

    /**
     * The [LifecycleEvent.DirectiveDropped] of this directive, with its offer and without its deal, as the paths that
     * predate the deal field build it; [kind] for a directive whose action this build does not know.
     */
    private fun Directive.dropped(reason: String, kind: String = action.wireName) =
        LifecycleEvent.DirectiveDropped(kind, directiveId.value, reason, steamOfferId = steamOfferId?.value)

    /** A leased offer write this client does not run, as [dropped] with its deal. */
    private fun Directive.droppedForDeal(reason: String) =
        LifecycleEvent.DirectiveDropped(action.wireName, directiveId.value, reason, dealId?.value, steamOfferId?.value)

    /** The FAILED [LifecycleEvent.DirectiveExecuted] of a write this directive never sent, with its deal and offer. */
    private fun Directive.executedFailed(error: String) = LifecycleEvent.DirectiveExecuted(
        action.wireName,
        DirectiveStatus.FAILED.name,
        steamOfferId = steamOfferId?.value,
        dealId = dealId?.value,
        error = error,
    )

    /**
     * Says out loud that a leased `create_offer` was not attempted, and why.
     *
     * TODO(backend): agree the reporting semantics for a deferred / chain-skipped create. Nothing was written
     *  to Steam, so there is no outcome to report and the directive lease is left to expire and be re-leased.
     *  Reporting `failed` on every heartbeat instead would mean one `/trade-actions` POST per deferred
     *  directive per heartbeat — dozens, for exactly the workload that makes deferring necessary. Flip
     *  [SteamWriteConfig.reportThrottledWrites] once agreed.
     */
    private suspend fun emitDeferredCreate(directive: Directive, reason: String, retryAfterSeconds: Int?) {
        emitDeferred(directive, reason, retryAfterSeconds)
        resolveCreateWaiter(directive, directive.partnerSteamId?.let { throttledCreate(it) } ?: CreateOfferResult.Failed(reason))
        if (!config.tunables.steamWrites.reportThrottledWrites || !config.reportUnsentCreates) return
        reportOutcome(directive.outcome(DirectiveStatus.FAILED, error = "$THROTTLED_WRITE_ERROR: $reason"))
    }

    /**
     * The bare "this write was not attempted" event, of [Directive.action]'s kind: [emitDeferredCreate] without its
     * waiter and its optional report, for a write (a create or a cancel the proxy kept from going out) that has neither.
     */
    private suspend fun emitDeferred(directive: Directive, reason: String, retryAfterSeconds: Int?) {
        emit(
            LifecycleEvent.SteamWriteDeferred(
                kind = directive.action.wireName,
                directiveId = directive.directiveId.value,
                reason = reason,
                dealId = directive.dealId?.value,
                retryAfterSeconds = retryAfterSeconds,
                steamOfferId = directive.steamOfferId?.value,
            ),
        )
    }

    // Scheduling state below (lastRunAt / nextHeartbeatAt / lastActiveTracking / expeditedUntil) is
    // mutated inside cycleMutex by runOnce, but also touched by the loop's own entry points
    // (forceHeartbeatNow, awaitDirectiveOutcome, deliverPush → nextWakeDelay). This is safe under
    // the library's contract that a single driver advances the loop: the JS worker is single-threaded,
    // and the mobile facade ([com.dmarket.p2p.tracker.runtime.P2pTracker]) makes every call it makes into
    // the loop (forceHeartbeatNow, wakeFromPush, runOnceReporting, nextWakeDelay, mode) under its own
    // lock. A new multithreaded driver must do the same.

    /**
     * Foreground or background, read wherever the cadence and the heartbeat's `foreground` look at the mode. Starts
     * at [LoopConfig.mode]; the mobile facade switches it when the app goes to or leaves the screen.
     */
    var mode: TrackerMode = config.mode

    /** When [start]'s loop last completed a cycle — the reference point for push floor-honouring. */
    private var lastRunAt: Instant? = null

    /** In-memory cache of when the next heartbeat is due, mirrored to [loopState] for respawn survival. */
    private var nextHeartbeatAt: Instant? = null

    /**
     * After a heartbeat that failed (a 429, a 5xx, the network), a changed Steam session state makes no heartbeat due
     * before this: one heartbeat floor, or the 429's `Retry-After` when longer. In memory; a heartbeat that gets
     * through clears it.
     */
    private var steamSessionResendAt: Instant? = null

    /** When the last cycle started: a heartbeat that came due after it has not been tried yet. */
    private var cycleStartedAt: Instant? = null

    /** When the cycle running now started; `null` between cycles. A cycle that never returns keeps it set. */
    var cycleInFlightSince: Instant? = null
        private set

    /** When the last cycle ended, finished or threw; `null` before the first. */
    var lastCycleEndedAt: Instant? = null
        private set

    /**
     * Whether a create Steam did not answer was held when the last cycle ended ([holdsUnansweredCreate], which suspends):
     * what the non-suspending [nextWakeDelay] reads, so a cache-less worker comes back for it on the poll cadence.
     */
    private var heldCreatePending = false

    /**
     * Consecutive heartbeats DMarket refused with a `401`, for [CadencePolicy.authFailureBackoff]. In memory on
     * purpose, like the due-time it pushes out: a respawned worker starts at 0 and heartbeats at once, so a blocked
     * state is re-derived by the first cycle instead of an idle one publishing a stale `NONE` over it. Cleared by a
     * heartbeat that round-trips and by [forceHeartbeatNow].
     */
    private var consecutiveAuthFailures = 0

    /**
     * The last heartbeat's `active_tracking[]`, so between-heartbeat wakes (the heartbeat runs on its
     * own `ttl_seconds` cadence) can still watch Steam. In-memory only, deliberately not persisted:
     * the backend orchestrates what to monitor, so a fresh instance never watches from stale local
     * state — it idles until the due tick re-fetches the list (see [CyclePolicy]).
     */
    private var lastActiveTracking: List<TrackedDeal>? = null

    /** The host asked for a sent-offers check ([PushSignal.CheckSentOffers]); cleared once one runs. */
    private var sentOffersCheckRequested = false

    /** The known-scam list [checkSentOffers] applies: the config's until the host replaces it ([setKnownScamPartners]). */
    internal var knownScamPartners: Set<SteamId> = scamPartnersOf(config.tunables.knownScamPartners)
        private set

    /**
     * Replaces the known-scam list with [ids], for a host that receives it from its own remote config. Entries that are
     * not a steamid64 are dropped; an empty [ids] leaves no list at all. Applies from the next check. Returns `false`
     * and keeps the current list when [ids] is not empty but holds no steamid64, so a malformed publish cannot drop
     * the list and, through `cleared`, take down a live warning.
     */
    fun setKnownScamPartners(ids: Collection<String>): Boolean {
        val parsed = scamPartnersOf(ids)
        if (parsed.isEmpty() && ids.isNotEmpty()) return false
        knownScamPartners = parsed
        return true
    }

    /** Whether the host paused offer creation ([setCreatesPaused]). */
    private var createsPaused: Boolean = false

    /**
     * Pauses or resumes offer creation. While paused, a `create_offer` that would POST to Steam is not run and not
     * reported (a [LifecycleEvent.DirectiveDropped] with [CREATES_PAUSED_DROP_REASON] says so), and an
     * [awaitDirectiveOutcome] waiting on it gets [CreateOfferResult.CreatesPaused]. A create for a deal whose offer this
     * device already made is still restated, and cancels, tracking reports and proofs run as before.
     * Held in memory only, like [setKnownScamPartners].
     */
    fun setCreatesPaused(paused: Boolean) {
        createsPaused = paused
    }

    private fun scamPartnersOf(ids: Collection<String>): Set<SteamId> = ids.filter(::isIndividualSteamId64).mapTo(mutableSetOf(), ::SteamId)

    /**
     * Received offers DMarket said are its own. Only `true` is kept, and only for offers the latest read still lists:
     * a "not ours" may turn into "ours" once DMarket records its bot's offer, so it is asked again every scan.
     */
    private val dmarketOwnedOffers = mutableSetOf<OfferId>()

    /** Calls to [awaitDirectiveOutcome] waiting on a deal's `create_offer`, keyed by deal. Guarded by [createWaitersLock]. */
    private val createWaiters = mutableMapOf<DealId, CompletableDeferred<CreateOfferResult>>()
    private val createWaitersLock = Mutex()

    /**
     * While set to a future instant, the deal-watch runs at the [PollClass.ExpeditedOffer] cadence. Armed
     * the moment an offer is created (`CreatedNeedsConfirmation`) and re-armed on every tick a watched
     * deal is still in a transient (state-9) offer state; it lapses once no such deal is seen for
     * [CadencePolicy.expeditedWindow], returning the loop to the baseline cadence.
     */
    private var expeditedUntil: Instant? = null

    /** True while the expedited-poll window is open. */
    private fun isExpedited(): Boolean = expeditedUntil?.let { clock.now() < it } ?: false

    /**
     * Open (or extend) the expedited-poll window so upcoming wakes fast-poll the transient deal.
     * Written through to [loopState] (best-effort) so the window survives an MV3 worker respawn.
     */
    private suspend fun armExpedited() {
        val until = clock.now() + cadence.expeditedWindow
        expeditedUntil = until
        runCatching { loopState.setExpeditedUntil(until) }
    }

    /** One-shot restore of the respawn-surviving schedule state on a fresh loop instance. */
    private var loopStateRestored = false

    /**
     * Restores [expeditedUntil], [nextHeartbeatAt], [consecutiveServerErrors],
     * [steamSessionMissingSticky], [steamMintAttemptedSticky], [mismatchTokenSteamId] and
     * [steamMismatchRecheckedSticky] from [loopState] after an MV3 worker
     * respawn (all of them are in-memory and die with the worker). Expired persisted values are ignored; the restored
     * heartbeat-due time keeps the backend `ttl_seconds` cadence (already platform-clamped when it was
     * written) instead of resetting it on every respawn — deliberately also while the Steam-session
     * block is set, so a logged-out user is not polled every wake for the whole outage; the host's
     * session-cookie watch (and, at the latest, the next due tick) is what re-checks it.
     *
     * The restored error streak deliberately does NOT re-derive [marketplaceServerErrorSticky]: the
     * next failing heartbeat re-crosses the threshold and re-emits the entry event (which a respawned
     * event-mirroring host needs anyway — its mirrored state died with the worker too), while a
     * successful one clears everything.
     */
    private suspend fun restoreLoopStateOnce() {
        if (loopStateRestored) return
        loopStateRestored = true
        val now = clock.now()
        runCatching { loopState.expeditedUntil() }.getOrNull()?.let { persisted ->
            if (persisted > now && (expeditedUntil == null || persisted > expeditedUntil!!)) expeditedUntil = persisted
        }
        runCatching { loopState.nextHeartbeatAt() }.getOrNull()?.let { persisted ->
            if (nextHeartbeatAt == null && persisted > now) nextHeartbeatAt = persisted
        }
        runCatching { loopState.serverErrorCount() }.getOrNull()?.let { persisted ->
            if (persisted > consecutiveServerErrors) consecutiveServerErrors = persisted
        }
        // The Steam-session block, unlike the streak above, is the state a host renders — restore it so a
        // respawn (incl. one that goes on to idle without re-checking the session) reports the truth. Only
        // a `true` is adopted: a fresh instance starts unblocked, and the first cycle that acquires a
        // credential clears both memory and store.
        if (runCatching { loopState.steamSessionMissing() }.getOrDefault(false)) steamSessionMissingSticky = true
        if (runCatching { loopState.steamMintAttempted() }.getOrDefault(false)) steamMintAttemptedSticky = true
        // The wrong-account block, for the same reason and with the same "only adopt a set value" rule: it
        // is a state the host renders, and this restore runs BEFORE the first emit precisely so a mirroring
        // host is never handed the fresh instance's all-clear over a correct persisted prompt.
        if (mismatchTokenSteamId == null) {
            runCatching { loopState.steamMismatchTokenId() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { mismatchTokenSteamId = SteamId(it) }
        }
        if (runCatching { loopState.steamMismatchRechecked() }.getOrDefault(false)) steamMismatchRecheckedSticky = true
    }

    /** Serializes cycles so a scheduled wake and a delivered push never run [runOnce] concurrently. */
    private val cycleMutex = Mutex()

    /**
     * The mobile proof gate, closed: no proof is minted and a decisive report that needs one waits unsent
     * ([ProofSkipReason.NETWORK_DEFERRED]). Set by `P2pTracker` before each cycle; the web never sets it.
     */
    var proofsDeferred: Boolean = false

    /**
     * The wake gave no time for a proof: none is minted and a decisive report that needs one waits unsent
     * ([ProofSkipReason.WAKE_BUDGET]). Set by `P2pTracker` before each cycle.
     */
    var proofsOutOfBudget: Boolean = false

    /**
     * Hears each notary session a proof attempt ran for a deal, once it ends: a proof, a failure after the notary's
     * `101`, a cut after it (the user's Cancel on T-14 or the cycle's deadline, said by the prover as a
     * [NotarySessionCutException]), or the prover's own cancel. Not an attempt the notary never took
     * ([ProofFailure.NotStarted], [ProofFailure.UpgradeRefused], [ProofFailure.NotaryUnreachable], no connect by the
     * deadline, DMarket's 429 on the notary token) nor any other cancellation. Set by `P2pTracker`, which counts
     * them against the manual update's permit (DMA-1016).
     */
    var onNotarySession: ((DealId) -> Unit)? = null

    /**
     * What the mobile heartbeat says beside the Steam session (contract d455888 §5.1): the wake it answers, the
     * network and the user's cellular option. Set by `P2pTracker` before each cycle; the network and the option go only
     * inside `trackerState`, which rides with the Steam session ([LoopConfig.steamSessionInVault]).
     */
    var heartbeatContext: HeartbeatContext = HeartbeatContext()

    /** See [heartbeatContext]. */
    data class HeartbeatContext(val wakeId: String? = null, val network: NetworkType? = null, val backgroundProveAllowed: Boolean? = null)

    /**
     * Whether the last cycle that needed Steam found no Steam credential: the session is gone, or its refresh failed.
     * [blockingState] and [needsReLogin] say which; this flag also covers a refresh that failed for another reason.
     */
    var steamCredentialUnavailable: Boolean = false
        private set

    /** The raw code the last watch pass read per deal, the history axis before the offer axis; untracked deals drop out. */
    private val observedCodes = mutableMapOf<DealId, Int>()

    /** What the last watch pass read for [dealId] on Steam, reported or not; `null` when it read nothing for it. */
    fun observedCode(dealId: DealId): Int? = observedCodes[dealId]

    /**
     * Whether this host can prove at all — Firefox today, and any caller that passes no prover.
     *
     * Keyed on the prover's own id rather than on config, because the id is what the prover asserts about
     * itself and is already the field [LifecycleEvent.ProofSubmitted] carries for this distinction. Fed to
     * [ProofMintPolicy], so "cannot prove" is one decision made in one place: [NoOpNotaryProver] answers
     * with an EMPTY payload, which is delivered and *refused*, and every path that treats that as a verdict
     * about the trade withholds the trade's report for good.
     */
    private val proverAvailable: Boolean get() = notary.id != NoOpNotaryProver.id

    /**
     * `true` if the last background Steam credential refresh failed because no authenticated session
     * was available. The host shows Steam login UI; the flag clears once the next scrape succeeds.
     */
    val needsReLogin: Boolean get() = credentials.lastRefreshFailedLoggedOut

    /** Why the Steam session's last renewal did not land, told once (mobile only). */
    fun takeSteamSessionFailure(): String? = credentials.takeSessionFailure()

    /**
     * `true` if the last DMarket marketplace-credential refresh failed because no authenticated
     * `dmarket.com` session was available. Always `false` when no [MarketplaceCredentialProvider] was
     * wired in (e.g. non-web hosts).
     */
    val needsMarketplaceReLogin: Boolean get() = marketplaceCredentials?.lastRefreshFailedLoggedOut ?: false

    /**
     * Backing field for [marketplaceConnectionMissing]: set when a `/heartbeat` fails with
     * [MarketplaceUnauthorizedException] (the DMarket token is invalid and couldn't be refreshed),
     * cleared on the next successful heartbeat. Mutated only inside [runOnce] under [cycleMutex].
     */
    private var marketplaceConnectionMissingSticky = false

    /**
     * Whether the current missing-connection episode has already announced itself with
     * `ReLoginNeeded("marketplace")`. Its own flag rather than a reading of
     * [marketplaceConnectionMissingSticky], because that sticky is now re-derived at the top of every
     * cycle — cleared as soon as a DMarket credential is in hand, so the top-ranked prompt can never be
     * shown from a stale value while a lower-ranked block does the actual blocking (see [blockingState]).
     * Gating the entry event on the sticky alone would therefore re-emit it on every cycle of a
     * persistent 401. Cleared only by a heartbeat that reaches DMarket, which is the proof the episode is
     * over.
     */
    private var marketplaceReLoginAnnounced = false

    /**
     * `true` when there is no usable DMarket connection — the marketplace bearer token is absent, or it
     * is invalid and could not be refreshed. Folds the reactive heartbeat-401 signal
     * ([marketplaceConnectionMissingSticky]) together with the provider's logged-out flag
     * ([needsMarketplaceReLogin]), so it fully subsumes the latter. Nothing this client does works
     * without a DMarket session, so this blocks the whole cycle and is the **highest-priority** block
     * (see [blockingState]) — and, correspondingly, the first thing every non-idle cycle establishes.
     * Recomputed continuously; not persisted.
     */
    val marketplaceConnectionMissing: Boolean
        get() = marketplaceConnectionMissingSticky || needsMarketplaceReLogin

    /**
     * Backing field for [marketplaceServerError]: set when a `/heartbeat` fails with a non-401
     * [MarketplaceServerErrorException] (DMarket returned a 4xx/5xx — the session is fine, the backend
     * isn't) or with a status-less network failure (fetch rejection, debounced the same way as a 5xx);
     * cleared on the next successful heartbeat. Mutated only inside [runOnce] under [cycleMutex].
     */
    private var marketplaceServerErrorSticky = false

    /**
     * Consecutive transient (5xx) heartbeat failures, for the [SERVER_ERROR_THRESHOLD] debounce.
     * Written through to [loopState] (best-effort) so a persistent outage still crosses the threshold
     * when the MV3 worker dies between retries — a fresh instance restarting the streak at 0 on every
     * respawn would otherwise never surface it. The streak only clears on a round-tripped heartbeat,
     * so "blip → long sleep → blip" can surface a false DM_CONNECTION_ERROR; it self-heals on the next
     * successful heartbeat, which is far cheaper than a real outage staying invisible.
     */
    private var consecutiveServerErrors = 0

    /** Resets the server-error streak (memory + store), skipping the storage write when already clear. */
    private suspend fun clearServerErrorStreak() {
        if (consecutiveServerErrors == 0) return
        consecutiveServerErrors = 0
        runCatching { loopState.setServerErrorCount(0) }
    }

    /**
     * `true` when the DMarket backend is erroring — the `/heartbeat` reached the gateway but returned a
     * non-401 status (a deterministic 4xx, or 5xx that has failed [SERVER_ERROR_THRESHOLD] times), or
     * could not be reached at all (status-less fetch failure, debounced the same way) — so the
     * cycle can't complete. Distinct from [marketplaceConnectionMissing] (a login/token problem), and the
     * **lowest-priority** block: it is the only one the user cannot act on, so every sign-in prompt —
     * including a [linkedSteamIdMismatch], which has a heartbeat-free clear site — outranks it (see
     * [blockingState]). Recomputed continuously; not persisted itself — the underlying
     * [consecutiveServerErrors] streak is, so it re-enters after a worker respawn mid-outage.
     */
    val marketplaceServerError: Boolean get() = marketplaceServerErrorSticky

    /**
     * Backing field for [steamSessionMissing]: set at the Steam-credential gate in [runOnce] when the
     * provider reports corroborated proof that there is no Steam web session
     * ([SteamCredentialProvider.sessionMissing]), and on mobile by a failed Steam read that ended the session ([emit]);
     * cleared the moment a credential is acquired again.
     * Mutated only inside [runOnce] under [cycleMutex].
     *
     * Written through to [loopState] (best-effort), because unlike every other blocking input this one
     * is decided *before* the heartbeat: a Steam logout happens asynchronously, typically inside a live
     * `ttl_seconds` window whose due-time was already advanced by a successful heartbeat, so a
     * respawned worker can legitimately decide [CycleAction.IDLE] and never re-check the session (see
     * [CyclePolicy]). An in-memory-only flag would therefore read as "nothing is blocking" on the first
     * wake of every respawn — and MV3 respawns constantly.
     */
    private var steamSessionMissingSticky = false

    /**
     * `true` when there is no authenticated Steam web session, so no Steam credential can be acquired
     * and the cycle stops at the credential gate before the heartbeat. Outranked only by
     * [marketplaceConnectionMissing], which the cycle establishes just above the gate (see
     * [blockingState]); while it lasts, every input below it is frozen at its last value.
     *
     * Deliberately NOT [needsReLogin]: that flag also turns true for a Steam rate-limit / 5xx / HTML
     * drift (any of which make the scrape return `null`), which must not raise a user-facing
     * "sign into Steam" prompt. See [SteamCredentialProvider.sessionMissing].
     */
    val steamSessionMissing: Boolean get() = steamSessionMissingSticky

    /** Records a resolved Steam-session verdict in memory + store, skipping an unchanged write. */
    private suspend fun setSteamSessionMissing(missing: Boolean) {
        if (steamSessionMissingSticky == missing) return
        steamSessionMissingSticky = missing
        runCatching { loopState.setSteamSessionMissing(missing) }
    }

    /**
     * Whether Steam has already been asked to mint a new session during the current missing-session
     * episode. Deliberately its OWN flag rather than a reading of [steamSessionMissingSticky]: gating the
     * attempt on "we have not recorded the block yet" means it can only ever fire on the exact cycle that
     * first notices, so a client that was already blocked — after a respawn, or an upgrade that introduced
     * the mint — would never attempt one at all. Persisted so one attempt stays one attempt.
     */
    private var steamMintAttemptedSticky = false

    /** Records a mint attempt in memory + store, skipping an unchanged write. */
    private suspend fun setSteamMintAttempted(attempted: Boolean) {
        if (steamMintAttemptedSticky == attempted) return
        steamMintAttemptedSticky = attempted
        runCatching { loopState.setSteamMintAttempted(attempted) }
    }

    /**
     * Backing field for [linkedSteamIdMismatch]: the Steam id of the **token** the last heartbeat found
     * bound to a different DMarket account, or `null` when the accounts agree. Mutated only inside
     * [runOnce] under [cycleMutex].
     *
     * The id rather than a boolean, for two reasons that a boolean cannot express:
     * - **It is falsifiable without a heartbeat.** A credential whose subject differs from it proves the
     *   account changed, so the block can be released the moment one is acquired (see
     *   [clearMismatchOnIdentityChange]) instead of waiting for a heartbeat round trip that may not come.
     * - **It bounds the one re-acquisition** the loop is allowed per wrong-account episode: the block
     *   naming the very credential we hold is exactly the state in which that credential is the suspect
     *   half (see [recheckMismatchedCredential]).
     *
     * Written through to [loopState] for the same reason as [steamSessionMissingSticky]: the host mirrors
     * [blockingState] from inside a synchronous lifecycle event, and [LifecycleEvent.CycleStarted] is
     * emitted *before* anything in the cycle could re-derive this — so an in-memory-only value would
     * publish "nothing is blocking" over a correct persisted prompt on the first wake of every respawn.
     */
    private var mismatchTokenSteamId: SteamId? = null

    /**
     * Records a resolved wrong-account verdict in memory + store, skipping an unchanged write. With the session in the
     * core's vault ([LoopConfig.steamSessionInVault]) only the verdict is kept of another account: its cached token is
     * dropped (owner's decision 2026-12-02), on every verdict, since the wrong-account guard keeps such a session off
     * the credential path anyway.
     */
    private suspend fun setMismatchTokenSteamId(tokenSteamId: SteamId?) {
        if (tokenSteamId != null && config.steamSessionInVault) credentials.dropCachedCredential(tokenSteamId)
        if (mismatchTokenSteamId == tokenSteamId) return
        mismatchTokenSteamId = tokenSteamId
        runCatching { loopState.setSteamMismatchTokenId(tokenSteamId?.value) }
        // A cleared verdict ends the episode, so the re-check it was latching is available again.
        if (tokenSteamId == null) setSteamMismatchRechecked(false)
    }

    /**
     * Whether the credential named by [mismatchTokenSteamId] has already been re-acquired from Steam
     * during the current wrong-account episode.
     *
     * Its own flag rather than a reading of the verdict, by the same argument as [steamMintAttemptedSticky]:
     * the verdict names the credential we hold on *every* wake of a truthful mismatch, so gating on it
     * alone would re-scrape Steam once a minute for as long as the user stays signed into the other
     * account — the shape of a bug that has already been fixed once here. Persisted so one re-acquisition
     * stays one, and cleared by [forceHeartbeatNow] so the host's session-cookie watch (a login, a logout,
     * an account switch) and the debug force-tick are both real retries.
     */
    private var steamMismatchRecheckedSticky = false

    /** Records a wrong-account re-check in memory + store, skipping an unchanged write. */
    private suspend fun setSteamMismatchRechecked(rechecked: Boolean) {
        if (steamMismatchRecheckedSticky == rechecked) return
        steamMismatchRecheckedSticky = rechecked
        runCatching { loopState.setSteamMismatchRechecked(rechecked) }
    }

    /**
     * The `linkedSteamId` the last heartbeat reported — the only source of the account binding; no host or page
     * value is ever consulted. `null` until the first heartbeat, or when the backend supplies no binding (treated
     * as unknown, never a mismatch — see [AccountBinding]).
     */
    private var lastLinkedSteamId: SteamId? = null

    /**
     * The Steam id the last successful heartbeat named as linked to this DMarket account, or `null` before
     * one or when the backend named none. A headless host reads it to refuse a pushed token for another
     * account before it reaches the loop.
     */
    val linkedSteamId: SteamId? get() = lastLinkedSteamId

    /** The deals the last successful heartbeat asked this device to track; empty before one. */
    val trackedDealIds: List<DealId> get() = lastActiveTracking.orEmpty().map { it.dealId }

    /** The deals the last successful heartbeat asked this device to track, as it served them; empty before one. */
    val trackedDeals: List<TrackedDeal> get() = lastActiveTracking.orEmpty()

    /**
     * `true` while the Steam id the backend linked to this DMarket account disagrees with the Steam id of
     * the token the client holds — a wrong-account session. The host shows a "log into the correct Steam
     * account" prompt; **all Steam requests (reads and writes) are blocked** until the accounts agree.
     *
     * Recomputed on every heartbeat, released early by [clearMismatchOnIdentityChange] the moment a
     * credential for a different account is acquired, and persisted across worker respawns (see
     * [mismatchTokenSteamId]).
     */
    val linkedSteamIdMismatch: Boolean get() = mismatchTokenSteamId != null

    /**
     * The single highest-priority reason the tracker is blocked, for the host to render one prompt.
     * Precedence: [TrackerBlock.DM_SESSION_MISSING] > [TrackerBlock.STEAM_SESSION_MISSING] >
     * [TrackerBlock.STEAM_ACCOUNT_MISMATCH] > [TrackerBlock.DM_CONNECTION_ERROR] — most actionable and most
     * upstream first (sign into DMarket → sign into Steam → switch Steam account → the one state the user
     * cannot fix). [runOnce] establishes the inputs in exactly that order, which is what stops a
     * higher-ranked prompt from being served from a frozen value while a lower-ranked block short-circuits
     * the cycle; see [BlockingState.resolve] for the two deliberate exceptions. Derived purely from
     * [marketplaceConnectionMissing] + [steamSessionMissing] + [linkedSteamIdMismatch] +
     * [marketplaceServerError] via [BlockingState.resolve]; the underlying flags are left untouched.
     */
    val blockingState: TrackerBlock
        get() = BlockingState.resolve(
            marketplaceConnectionMissing,
            marketplaceServerError,
            linkedSteamIdMismatch,
            steamSessionMissing,
        )

    /**
     * Runs one full cycle: heartbeat → execute directives → watch + report. Returns a [TickOutcome]
     * summary ([TickOutcome.EMPTY] when idle or logged out).
     */
    suspend fun runOnce(): TickOutcome = cycleMutex.withLock {
        cycleStartedAt = clock.now()
        cycleInFlightSince = cycleStartedAt
        try {
            runLockedCycle()
        } finally {
            // A cycle that threw ends too: only one that never returns keeps its start.
            cycleInFlightSince = null
            lastCycleEndedAt = clock.now()
            heldCreatePending = runCatchingUnlessCancelled { holdsUnansweredCreate() }.getOrDefault(false)
        }
    }

    /** The cycle [runOnce] runs under [cycleMutex]. */
    private suspend fun runLockedCycle(): TickOutcome {
        // Restore BEFORE the first emit: a host mirrors [blockingState] synchronously from inside the
        // event handler, so on a fresh (respawned) instance emitting first would hand it the
        // pre-restore, all-clear state — overwriting a correct persisted prompt with "nothing is
        // blocking" until something later in this cycle happened to emit again.
        restoreLoopStateOnce()
        emit(LifecycleEvent.CycleStarted)
        // What this cycle does — full heartbeat, watch-only, or idle — is [CyclePolicy]'s call (the
        // heartbeat runs on its own backend-`ttl_seconds` cadence, not on every deal-watch wake; see
        // the policy's KDoc). Decided BEFORE any credential work so an idle wake stays fully quiet:
        // a worker respawn with nothing due and nothing to watch triggers no Steam session refresh
        // and no marketplace traffic. Directives only arrive with a heartbeat. A between-heartbeat
        // DMarket logout is surfaced by the host's cookie watch (a forced heartbeat marks the
        // schedule due) or, at the latest, by the next due heartbeat.
        val cached = lastActiveTracking

        // A changed Steam session state is news for DMarket, but not while a refused DMarket credential is backed off.
        suspend fun sessionNews() = consecutiveAuthFailures == 0 &&
            steamSessionResendAt.let { it == null || clock.now() >= it } &&
            steamSessionChangedSinceSent()

        // A respawned worker would idle to the next heartbeat (up to an hour) past the claim's TTL: a held create needs
        // a cycle that reads the sent offers, and only a heartbeat gives a cache-less instance one.
        suspend fun heldCreate() = consecutiveAuthFailures == 0 && cached == null && holdsUnansweredCreate()
        val heartbeatDue = (nextHeartbeatAt?.let { clock.now() >= it } ?: true) || sessionNews() || heldCreate()
        val action = CyclePolicy.decide(heartbeatDue, hasTrackingList = cached != null)
        if (action == CycleAction.IDLE) return TickOutcome.EMPTY
        // Backing off a refused credential: until the retry is due the cycle does nothing, so the watch pass on a
        // cached tracking list cannot keep sending DMarket reports the same refused credential signs.
        if (!heartbeatDue && consecutiveAuthFailures > 0) return TickOutcome.EMPTY
        // Proactive missing-connection guard (web), and the FIRST thing a non-idle cycle establishes: if
        // the DMarket provider already knows there is no session (no token, or one that could not be
        // refreshed), don't fire an unauthenticated `/heartbeat` that the gateway would only 401 — set the
        // missing-connection state and bail. `current()` is the same call the heartbeat would make anyway
        // (via the authenticator), so it adds no network on the happy path; on a fresh cached token it
        // returns immediately, and on a signed-out one the provider's own latch keeps it network-free.
        // Skipped when no provider is wired (a host whose transport authenticates itself). The
        // reactive MarketplaceUnauthorizedException path below stays the backstop for a token that is
        // present but rejected. Because the heartbeat is retried on every due cycle (nextHeartbeatAt is
        // never advanced on this early return), the loop self-heals: the next cycle after the user logs
        // back into DMarket sees a token and heartbeats normally.
        //
        // Ahead of the Steam credential gate ON PURPOSE — this is what makes DM_SESSION_MISSING's top
        // precedence honest (see [BlockingState]): whichever state the cycle establishes first is the one
        // that can short-circuit the others, so the ranking and the evaluation order have to agree, or the
        // top-ranked prompt would be shown from a frozen value while a lower-ranked block did the actual
        // blocking. It also means a between-heartbeat DMarket logout now surfaces on a watch-only wake
        // instead of waiting for the next due heartbeat.
        if (marketplaceCredentials != null) {
            if (marketplaceCredentials.current() == null) {
                // A token the host could not hand over right now (it threw) is a temporary failure, not a logout: no
                // prompt, the connection-error streak instead, and a retry on a later cycle.
                if (marketplaceCredentials.lastFailureTransient) {
                    countConnectionFailure()
                    return TickOutcome.EMPTY
                }
                marketplaceConnectionMissingSticky = true
                if (!marketplaceReLoginAnnounced) {
                    marketplaceReLoginAnnounced = true
                    emit(LifecycleEvent.ReLoginNeeded("marketplace"))
                }
                return TickOutcome.EMPTY
            }
            // A usable DMarket credential is in hand, so drop the reactive-401 memory NOW rather than
            // waiting for the heartbeat to clear it: the cycle can still be short-circuited below (no
            // Steam session, a wrong account), and a stale sticky would keep the top-ranked "sign into
            // DMarket" prompt on screen for the whole of a block the user cannot fix that way. The
            // knowledge is not lost — this cycle's own heartbeat re-derives it a few lines down, and the
            // provider's own logged-out latch ([needsMarketplaceReLogin]) is folded in independently.
            // Announcing is latched separately so re-deriving the state per cycle can't re-emit the event.
            marketplaceConnectionMissingSticky = false
        }
        // Wrong-account guard ahead of the credential, for a session the core holds itself
        // ([LoopConfig.steamSessionInVault]): a session positively someone else's sends nothing to Steam, not even the
        // scrape or refresh that acquiring a credential could start. Only the heartbeat goes, with that session's id.
        otherAccountSession()?.let { other ->
            setMismatchTokenSteamId(other)
            return if (action == CycleAction.HEARTBEAT) heartbeatForOtherAccount(other) else TickOutcome.EMPTY
        }
        var acquired = credentials.current()
        // First cycle of an episode that finds the session gone: ask Steam to mint a new one from the
        // durable "remember me" credential the platform still holds. On the web that is the only way back (an
        // expired session reads GONE there; a mobile refresher re-mints it before it gets here, and answers this
        // mint without a request when it has no refresh cookie or Steam refused the token) — and it is why the
        // user's own "log in" click on Steam completes
        // instantly with no password: the same handshake, run by Steam's page.
        //
        // Exactly ONE attempt per episode, gated on the persisted flag still being clear: a refused mint
        // must never become per-wake traffic (that was the shape of an earlier bug). A refusal therefore
        // falls through to the host prompt, and the next attempt only comes after a session has existed
        // again — which is the only thing that can change the answer.
        //
        // NOT attempted while the wrong-account block is set: the durable credential the mint redeems is
        // whichever account the browser last remembered, so on this axis a mint is as likely to hand back
        // the account the user is trying to leave as the linked one — and it would do so seconds after the
        // "Switch account" logout that the host's cookie watch turns into this very cycle. The linked id is
        // passed so a session minted for somebody else is not mistaken for recovery either.
        if (acquired == null && credentials.sessionMissing && !steamMintAttemptedSticky && !linkedSteamIdMismatch) {
            setSteamMintAttempted(true)
            if (credentials.mintSession(expectedSteamId)) acquired = credentials.current()
        }
        steamCredentialUnavailable = acquired == null
        acquired ?: run {
            // Steam-session guard. The sticky is set (and persisted) BEFORE the event is emitted, per the
            // same discipline as the marketplace paths below: delivery is synchronous and a host reads
            // blockingState from inside the handler. Only the provider's corroborated verdict raises the
            // block — a bare failed scrape (an unparseable cookie, a token of another account) stays the signal-only
            // ReLoginNeeded hint it has always been, so a Steam hiccup never tells a logged-in user to
            // sign in. Unlike the marketplace emits this one is deliberately NOT entry-gated: this path
            // emits nothing else, so repeating it every blocked cycle is what lets an event-mirroring
            // host re-converge (its read-compare-write mirror suppresses the churn). No schedule is
            // advanced here (that happens only after a successful heartbeat), so every due wake retries.
            setSteamSessionMissing(credentials.sessionMissing)
            if (credentials.lastRefreshFailedLoggedOut) emit(LifecycleEvent.ReLoginNeeded("steam"))
            // A host that heartbeats without a Steam session does so for the account it is already bound to, and
            // only when one is due: it stays known to DMarket, not present, and touches nothing on Steam.
            val bound = if (action == CycleAction.HEARTBEAT) credentiallessHeartbeatAccount() else null
            return bound?.let { heartbeatWithoutCredential(it) } ?: TickOutcome.EMPTY
        }
        // A credential in hand proves the Steam session is live — clear the block before anything else can
        // emit, so a host reading blockingState inside a later event in this cycle sees the cleared value.
        // The episode is over, so the mint latch clears with it: the next one gets its own attempt.
        setSteamSessionMissing(false)
        setSteamMintAttempted(false)
        // Wrong-account recovery, deliberately BEFORE the heartbeat that would otherwise re-derive the same
        // verdict from the same suspect credential — and before the write paths below can act on it.
        val credential = recheckMismatchedCredential(acquired)
        clearMismatchOnIdentityChange(credential)
        if (action == CycleAction.WATCH_ONLY) {
            // Skip the deal-watch reads while blocked and wait for the next *due* heartbeat to re-evaluate
            // (don't force one now): a wrong-account session must not touch Steam, and a missing/erroring
            // DMarket connection means the trade-status reports have nowhere to land anyway.
            if (marketplaceConnectionMissing || marketplaceServerError || linkedSteamIdMismatch) {
                return TickOutcome.EMPTY
            }
            val tracking = checkNotNull(cached) // WATCH_ONLY is only decided on a non-null list
            pruneReported(tracking)
            val sentRead = reconcileUnansweredCreates(credential)
            val (reportsSent, proofsSubmitted) = watchAndReport(tracking, credential)
            checkSentOffers(tracking, credential, sentRead)
            val outcome = TickOutcome(reportsSent = reportsSent, proofsSubmitted = proofsSubmitted, watching = tracking.size)
            emit(LifecycleEvent.CycleCompleted(0, reportsSent, proofsSubmitted, outcome.watching))
            return outcome
        }
        // action == HEARTBEAT: the full cycle below.
        val heartbeat = heartbeatOrNull(credential.subjectSteamId, foregroundFor(credential)) ?: return TickOutcome.EMPTY

        // Wrong-account guard: the backend reports which Steam id it linked to this DMarket account. If it
        // disagrees with the token we hold, this session would act on the wrong Steam account — block ALL
        // Steam activity (directives + deal-watch reads) until a later heartbeat sees the ids agree. The
        // heartbeat itself keeps running (that is how the mismatch, and its resolution, are detected).
        // Evaluated BEFORE HeartbeatSent is emitted (same set-state-before-emit discipline as the failure
        // paths above) so a host reading blockingState inside that handler sees THIS heartbeat's verdict,
        // not the previous one. Evaluated BEFORE the schedule advances too: like the failure paths, a
        // blocked heartbeat must never advance the persisted due-time. Leaving the schedule due means every
        // wake re-heartbeats and re-evaluates the binding, so the mismatch clears fast once the right
        // account is back — and the verdict is persisted (see [mismatchTokenSteamId]) so a respawn between
        // wakes reports it instead of the fresh instance's all-clear.
        val linkedSteamId = heartbeat.linkedSteamId
        lastLinkedSteamId = linkedSteamId
        val mismatched = AccountBinding.evaluate(linkedSteamId, credential.subjectSteamId) == AccountBindingStatus.MISMATCH
        setMismatchTokenSteamId(if (mismatched) credential.subjectSteamId else null)
        if (!mismatched) scheduleNextHeartbeat(heartbeat.ttlSeconds)
        installTracking(heartbeat.activeTracking)
        releaseStaleClaims(heartbeat)
        emit(LifecycleEvent.HeartbeatSent(heartbeat.ttlSeconds, heartbeat.activeTracking.size, heartbeat.directives.size))
        if (mismatched) {
            // MISMATCH implies linkedSteamId != null (AccountBinding maps a null expected id to UNKNOWN).
            linkedSteamId?.let { emit(LifecycleEvent.LinkedSteamIdMismatch(it.value, credential.subjectSteamId.value)) }
            return TickOutcome.EMPTY
        }
        // Fail-closed binding for a host that requires it: no linked id means no Steam action at all. Unlike a
        // mismatch the schedule did advance above, because nothing on this side can make the id appear sooner,
        // and the device has to stay present meanwhile.
        if (config.requireLinkedSteamId && linkedSteamId == null) {
            emit(LifecycleEvent.LinkedSteamIdUnknown(credential.subjectSteamId.value))
            return TickOutcome.EMPTY
        }

        pruneReported(heartbeat.activeTracking)
        val sentRead = reconcileUnansweredCreates(credential)
        val directivesExecuted = if (directivesEnabled) executeDirectives(heartbeat, credential) else announceDirectiveGate(heartbeat)
        if (directivesEnabled) pruneHandledDirectives(heartbeat)
        val (reportsSent, proofsSubmitted) = watchAndReport(heartbeat.activeTracking, credential)
        checkSentOffers(heartbeat.activeTracking, credential, sentRead)
        val outcome = TickOutcome(
            directivesExecuted = directivesExecuted,
            reportsSent = reportsSent,
            proofsSubmitted = proofsSubmitted,
            watching = heartbeat.activeTracking.size,
        )
        emit(LifecycleEvent.CycleCompleted(directivesExecuted, reportsSent, proofsSubmitted, outcome.watching))
        return outcome
    }

    /**
     * The steamid of a session the core holds itself that belongs to another account, or `null`: the session is the
     * linked account's, the binding is unknown, or the core does not hold the session ([LoopConfig.steamSessionInVault]
     * off). Judged on the cookie's steamid whatever its expiry. With no `linkedSteamId` known yet (a new process) the
     * host's account ([expectedSteamId]) stands in, and without that a session still naming the account of the
     * persisted verdict counts. One cookie read, no network.
     */
    private suspend fun otherAccountSession(): SteamId? {
        if (!config.steamSessionInVault) return null
        val session = credentials.sessionSteamId() ?: return null
        // The steamid alone, expired or not: an expired session of another account is still not ours to refresh.
        val other = expectedSteamId?.let { session != it } ?: (session == mismatchTokenSteamId)
        return session.takeIf { other }
    }

    /**
     * The heartbeat of a cycle the wrong-account guard stopped before any Steam request ([otherAccountSession]): sent for
     * [session], the account the core's session belongs to, with `foreground: false` since this device cannot act for
     * the linked one. It re-derives the binding exactly as the full cycle does; its directives are not run, and their
     * leases lapse, as on a mismatch found by the full cycle.
     */
    private suspend fun heartbeatForOtherAccount(session: SteamId): TickOutcome {
        val heartbeat = heartbeatOrNull(session, foreground = false) ?: return TickOutcome.EMPTY
        val linked = heartbeat.linkedSteamId
        lastLinkedSteamId = linked
        val mismatched = AccountBinding.evaluate(linked, session) == AccountBindingStatus.MISMATCH
        setMismatchTokenSteamId(if (mismatched) session else null)
        if (!mismatched) scheduleNextHeartbeat(heartbeat.ttlSeconds)
        installTracking(heartbeat.activeTracking)
        releaseStaleClaims(heartbeat)
        emit(LifecycleEvent.HeartbeatSent(heartbeat.ttlSeconds, heartbeat.activeTracking.size, heartbeat.directives.size))
        if (mismatched) linked?.let { emit(LifecycleEvent.LinkedSteamIdMismatch(it.value, session.value)) }
        return TickOutcome(watching = heartbeat.activeTracking.size)
    }

    /**
     * The account a heartbeat with no Steam credential goes for ([LoopConfig.heartbeatWithoutCredential]), `null` for
     * none. Headless: the account the last heartbeat named. Mobile (the session in the vault): only while the session
     * is not [SteamWebSessionState.ALIVE], for [expectedSteamId], so DMarket learns the device can no longer act and
     * stops counting it reachable. An `ALIVE` read here is no proof (the refresher reads a failure as alive), and a
     * heartbeat with it would keep a dead device reachable.
     */
    private suspend fun credentiallessHeartbeatAccount(): SteamId? = when {
        !config.heartbeatWithoutCredential -> null
        !config.steamSessionInVault -> lastLinkedSteamId
        steamSessionState() == SteamWebSessionState.ALIVE -> null
        else -> expectedSteamId
    }

    /**
     * Mobile: whether the session's state differs from the one the last heartbeat sent. DMarket judges the device on
     * that value (reachable needs `ALIVE`) until the next heartbeat, which the 24 h `ttl_seconds` would otherwise put
     * off; so a change makes the heartbeat due, once. No network.
     */
    private suspend fun steamSessionChangedSinceSent(): Boolean {
        if (!config.steamSessionInVault) return false
        val sent = runCatching { loopState.lastSentSteamSession() }.getOrNull()
        return steamSessionState().name != sent
    }

    /**
     * The account the vault's session must belong to: the last heartbeat's `linkedSteamId`, else the host's
     * ([LoopConfig.hostLinkedSteamId], with [LoopConfig.steamSessionInVault] only).
     */
    private val expectedSteamId: SteamId?
        get() = lastLinkedSteamId ?: config.hostLinkedSteamId?.takeIf { config.steamSessionInVault }

    /**
     * The Steam session's state as the app shows it (`TrackerState.steamSession`) and the mobile heartbeat sends it,
     * ranked like [TrackerBlock]: a session that is gone reads [SteamWebSessionState.GONE] whoever it belonged to (on
     * mobile an expired one is not gone: another account's reads `OTHER_ACCOUNT`, the expected account's
     * `NEEDS_REFRESH` while Steam can re-mint it);
     * otherwise a wrong-account verdict ([linkedSteamIdMismatch]) or a session not the linked account's reads
     * [SteamWebSessionState.OTHER_ACCOUNT]. A verdict about a token the core's own session no longer names (a new
     * session was imported since) does not count: the next cycle judges the new one. No network.
     */
    suspend fun steamSessionState(): SteamWebSessionState {
        val state = credentials.sessionState(expectedSteamId)
        if (state == SteamWebSessionState.GONE || state == SteamWebSessionState.OTHER_ACCOUNT) return state
        val verdict = mismatchTokenSteamId ?: return state
        val replaced = config.steamSessionInVault && credentials.sessionSteamId()?.let { it != verdict } == true
        return if (replaced) state else SteamWebSessionState.OTHER_ACCOUNT
    }

    /**
     * Judges the account binding again on a session just imported into the vault, before any cycle: a session of another
     * account sets the wrong-account verdict, a session naming another account than the verdict's clears it. So a create
     * asked for right after the import is judged on the new session, as `TrackerState` already shows it. No network.
     */
    suspend fun judgeImportedSteamSession() = cycleMutex.withLock {
        val other = otherAccountSession()
        val verdict = mismatchTokenSteamId
        if (other != null) {
            setMismatchTokenSteamId(other)
        } else if (verdict != null && credentials.sessionSteamId()?.let { it != verdict } == true) {
            setMismatchTokenSteamId(null)
        }
    }

    /** Renews the Steam session when it is due and not another account's (the app's ON_START check); no import. */
    suspend fun checkSteamSession(): SteamWebSessionState = cycleMutex.withLock {
        if (steamSessionState() == SteamWebSessionState.NEEDS_REFRESH) credentials.refreshSession()
        steamSessionState()
    }

    /**
     * Sends one heartbeat for [steamId] and folds a failure into the DMarket connection states; `null` when it did
     * not round-trip. Runs inside [runOnce], under [cycleMutex].
     */
    private suspend fun heartbeatOrNull(steamId: SteamId, foreground: Boolean): HeartbeatResponse? {
        // Heartbeat-failure guards, in priority order:
        //  - MarketplaceUnauthorizedException (401, token absent/un-refreshable) → missing-connection.
        //  - MarketplaceServerErrorException (non-401 4xx/5xx: DMarket reached but erroring) →
        //    connection-error. The token is fine, so this is NOT missing-connection; it surfaces as a
        //    distinct "can't reach DMarket" state so the host never claims tracking is live while the
        //    heartbeat is failing. A deterministic 4xx surfaces immediately; a transient 5xx must fail
        //    SERVER_ERROR_THRESHOLD cycles in a row first (no error prompt for a single blip).
        //  - RateLimitedException (429, explicit backend backpressure) → idle tick, state untouched.
        //  - Any other Throwable (a status-less failure: fetch rejection — network down, DNS, CORS /
        //    missing host permission — or a decode error) → the heartbeat did not round-trip, so
        //    tracking is NOT live: surfaces as connection-error under the same SERVER_ERROR_THRESHOLD
        //    debounce as a transient 5xx, with statusCode 0 marking the status-less failure. Unlike
        //    the server-error catch it leaves the missing-connection sticky untouched — no HTTP reply
        //    proves nothing about the session.
        // Both sticky states emit their lifecycle event only on ENTRY (avoids per-cycle log spam) and
        // are cleared by the next successful heartbeat below. The sticky is always set BEFORE its event
        // is emitted: delivery is synchronous (a JS host reads blockingState from inside the handler —
        // see CallbackEventObserver), so emitting first would expose the pre-transition state and the
        // host would mirror a stale NONE it is never poked to correct (entry-only events don't repeat).
        val heartbeat = try {
            sendHeartbeat(steamId, foreground)
        } catch (_: MarketplaceUnauthorizedException) {
            marketplaceConnectionMissingSticky = true
            clearServerErrorStreak()
            consecutiveAuthFailures += 1
            // Not persisted: see [consecutiveAuthFailures].
            nextHeartbeatAt = clock.now() + cadence.authFailureBackoff(consecutiveAuthFailures, config.surface, mode)
            if (!marketplaceReLoginAnnounced) {
                marketplaceReLoginAnnounced = true
                emit(LifecycleEvent.ReLoginNeeded("marketplace"))
            }
            return null
        } catch (e: MarketplaceServerErrorException) {
            // A non-401 HTTP reply came back WITH our token, so the DMarket connection is live — this is a
            // server-side error, NOT a logout. Clear any stale missing-connection state (e.g. left over
            // from a prior logout): otherwise it would outrank DM_CONNECTION_ERROR (see [blockingState]) and,
            // on an endpoint that always errors (e.g. a not-yet-deployed route returning 404), never clear
            // — because the successful heartbeat that clears it never comes. A deterministic 4xx surfaces
            // immediately; a transient 5xx must fail SERVER_ERROR_THRESHOLD cycles first.
            val before = blockingState
            holdSteamSessionResend()
            marketplaceConnectionMissingSticky = false
            marketplaceReLoginAnnounced = false
            consecutiveServerErrors += 1
            runCatching { loopState.setServerErrorCount(consecutiveServerErrors) }
            val transient = e.statusCode in 500..599
            if (!transient || consecutiveServerErrors >= SERVER_ERROR_THRESHOLD) marketplaceServerErrorSticky = true
            // Gate the entry event on the RESOLVED-state transition, not the sticky flip alone: the
            // missing-connection clear above can re-expose an already-set server-error sticky (a re-login
            // while the endpoint keeps erroring — the 401/no-token paths never clear it), and a
            // sticky-gated emit would stay silent, leaving an event-mirroring host stuck showing
            // DM_SESSION_MISSING. Still entry-only while DM_CONNECTION_ERROR itself persists.
            if (marketplaceServerErrorSticky && blockingState != before) {
                emit(LifecycleEvent.MarketplaceServerError("heartbeat", e.statusCode))
            }
            return null
        } catch (e: RateLimitedException) {
            holdSteamSessionResend(e.retryAfterSeconds)
            emitIfRateLimited(e)
            return null
        } catch (_: CancellationException) {
            // Teardown, not a network failure: swallow without touching the error counter (pre-existing
            // behavior for a cancelled cycle), so a Tracker.stop mid-heartbeat can't flash an error.
            return null
        } catch (_: Throwable) {
            holdSteamSessionResend()
            countConnectionFailure()
            return null
        }
        heartbeatReturned()
        return heartbeat
    }

    /**
     * A DMarket heartbeat that could not round-trip for a reason with no HTTP status (network, decode, a token the host
     * could not hand over), debounced like a transient 5xx: [SERVER_ERROR_THRESHOLD] in a row raise
     * [TrackerBlock.DM_CONNECTION_ERROR], with statusCode 0. The missing-connection state is left as it is.
     */
    private suspend fun countConnectionFailure() {
        val before = blockingState
        consecutiveServerErrors += 1
        // Persist the streak like the server-error catch: a network outage is exactly when nothing keeps the MV3
        // worker alive between retries, so an in-memory-only counter would restart at 0 on every respawn and the
        // threshold would never be crossed.
        runCatching { loopState.setServerErrorCount(consecutiveServerErrors) }
        if (consecutiveServerErrors >= SERVER_ERROR_THRESHOLD) marketplaceServerErrorSticky = true
        if (marketplaceServerErrorSticky && blockingState != before) {
            emit(LifecycleEvent.MarketplaceServerError("heartbeat", 0))
        }
    }

    /** See [steamSessionResendAt]. */
    private fun holdSteamSessionResend(retryAfterSeconds: Long? = null) {
        val wait = maxOf(cadence.heartbeatFloor(config.surface, mode), (retryAfterSeconds ?: 0).seconds)
        steamSessionResendAt = clock.now() + wait
    }

    /** The heartbeat round-tripped, so the DMarket connection is live: the error states clear. */
    private suspend fun heartbeatReturned() {
        steamSessionResendAt = null
        // The episode is over, so the next logout announces itself again.
        marketplaceConnectionMissingSticky = false
        marketplaceReLoginAnnounced = false
        marketplaceServerErrorSticky = false
        consecutiveAuthFailures = 0
        clearServerErrorStreak()
    }

    /**
     * The heartbeat of a host with no Steam session ([LoopConfig.heartbeatWithoutCredential]), for the Steam account
     * the last heartbeat named as linked, with `foreground: false`. It keeps the device known and the binding and the
     * tracking list current, and re-sends the outcomes the device already holds; it reads nothing on Steam and runs
     * no directive, so their leases lapse to a device that can. Each leased write it does not run is told as a
     * [LifecycleEvent.DirectiveDropped] with its deal: a `cancel_offer` waiting here leaves its offer open on Steam.
     */
    private suspend fun heartbeatWithoutCredential(linked: SteamId): TickOutcome {
        val heartbeat = heartbeatOrNull(linked, foreground = false) ?: return TickOutcome.EMPTY
        lastLinkedSteamId = heartbeat.linkedSteamId
        scheduleNextHeartbeat(heartbeat.ttlSeconds)
        installTracking(heartbeat.activeTracking)
        releaseStaleClaims(heartbeat)
        emit(LifecycleEvent.HeartbeatSent(heartbeat.ttlSeconds, heartbeat.activeTracking.size, heartbeat.directives.size))
        if (directivesEnabled) {
            val plan = DirectivePlanner.plan(heartbeat, progress.loadHandledDirectives())
            resendHandledOutcomes(plan.alreadyHandled)
            val reason = if (config.writesSteam) STEAM_SESSION_MISSING_DROP_REASON else OFFER_WRITES_DISABLED
            (plan.creates + plan.cancels).forEach { emit(it.droppedForDeal(reason)) }
        }
        return TickOutcome(watching = heartbeat.activeTracking.size)
    }

    /**
     * The heartbeat's `foreground`: the host's [LoopConfig.mode], or — with [LoopConfig.foregroundMinTokenLifetime]
     * set — whether this device can act for the account right now: the credential has that long left, and no
     * heartbeat has named another account as linked. A binding not known yet does not hold it back: the gateway
     * checks the body's `steamId` against the account itself and sets no presence on a mismatch, so the first
     * heartbeat after a start already counts.
     */
    private fun foregroundFor(credential: SteamCredential): Boolean {
        val minimum = config.foregroundMinTokenLifetime ?: return mode == TrackerMode.Foreground
        val subject = credential.subjectSteamId
        val anotherAccount = AccountBinding.evaluate(lastLinkedSteamId, subject) == AccountBindingStatus.MISMATCH ||
            mismatchTokenSteamId == subject
        return !anotherAccount && credential.expiresAt - clock.now() >= minimum
    }

    /**
     * The wrong-account recovery step, run once per episode on the cycle's freshly acquired credential.
     *
     * A `MISMATCH` says the backend's `linkedSteamId` and the token we hold name different accounts. Two
     * things can produce that, and they need opposite responses: the browser really is signed into another
     * account (block, and keep blocking), or the token is simply **stale** — a scraped Steam JWT stays fresh
     * by its own clock for ~24h no matter who signs in afterwards, and nothing about it looks wrong. This
     * re-acquires it so the two cases can be told apart, because while the block is up every Steam read is
     * refused, which is also what makes the reactive 401 re-scrape unreachable: without this, a stale token
     * is only ever caught by [SteamSessionRefresher.sessionState]'s zero-network cookie comparison, and that
     * check is fail-open by contract (an unreadable cookie store, an unparseable value, or a stale duplicate
     * cookie row all read as "the cache is fine") — so a single missed read pinned the prompt for the rest
     * of the token's life with no other way out.
     *
     * Bounded to ONE re-acquisition per episode by [steamMismatchRecheckedSticky] (a truthful mismatch must
     * not re-scrape Steam every wake), and re-armed by [forceHeartbeatNow] — which the host calls on every
     * session-cookie change, so an actual re-login is retried immediately rather than on that bound.
     *
     * Returns the credential the rest of the cycle must use: the re-acquired one when there is one,
     * otherwise the one passed in (a failed re-acquisition leaves the verdict exactly as it was).
     */
    private suspend fun recheckMismatchedCredential(credential: SteamCredential): SteamCredential {
        // Only when the block names THIS credential: a verdict about some other token is either already
        // stale (cleared just below by [clearMismatchOnIdentityChange]) or not about us.
        if (mismatchTokenSteamId != credential.subjectSteamId) return credential
        if (steamMismatchRecheckedSticky) return credential
        setSteamMismatchRechecked(true)
        // forceRefresh re-scrapes regardless of freshness and rewrites the vault, so a stale entry cannot
        // survive it. Never throws; `null` (logged out / Steam hiccup) leaves us with what we had.
        return credentials.forceRefresh() ?: credential
    }

    /**
     * Releases the wrong-account block as soon as a credential for a *different* account is in hand.
     *
     * The verdict is only ever computed against a specific token ([mismatchTokenSteamId]), so a credential
     * that is not that token is not evidence for it — and this is the one clear site that does not need a
     * heartbeat, which matters because the heartbeat is exactly what can fail (offline, 5xx, or a prod
     * endpoint that 404s by design) while the user waits for the prompt to go away.
     *
     * Deliberately NOT extended to "no credential at all": an absent credential proves nothing about which
     * account the browser is on, so the block must stay up (fail closed) until something positive replaces it.
     */
    private suspend fun clearMismatchOnIdentityChange(credential: SteamCredential) {
        val blocked = mismatchTokenSteamId ?: return
        if (blocked != credential.subjectSteamId) setMismatchTokenSteamId(null)
    }

    /**
     * Force the next [runOnce] to POST a fresh `/heartbeat` regardless of the backend `ttl_seconds`
     * cadence, so directives + `active_tracking` are re-fetched immediately instead of on the next
     * scheduled wake. Backs a host/debug "refresh now" / "force tick" trigger.
     *
     * Marks the heartbeat due *now* (rather than clearing to `null`) so a worker respawn between this
     * call and the forced cycle can't have [restoreLoopStateOnce] re-restore the old future due-time:
     * a due-time of "now" is never `> now` on the subsequent restore check, so it stays due.
     */
    suspend fun forceHeartbeatNow() {
        val now = clock.now()
        nextHeartbeatAt = now
        // A host that pushes a new credential, or asks for a retry, starts the backoff over.
        consecutiveAuthFailures = 0
        runCatching { loopState.setNextHeartbeatAt(now) }
        // An explicit "run a cycle now" is also a request to retry the session mint, which is otherwise
        // once-per-episode. That is what makes the host's force-tick a usable retry button for a user
        // staring at the re-login prompt, instead of a heartbeat that cannot even be reached.
        setSteamMintAttempted(false)
        // Same for the wrong-account re-check, and this is the load-bearing half of it: a host calls this on
        // every Steam session-cookie change, so a genuine re-login re-arms the one re-acquisition per episode
        // and the block clears on the cycle that login triggered — rather than being latched out by the
        // re-check the previous, still-wrong account already spent.
        setSteamMismatchRechecked(false)
    }

    /** The delay until the next cycle: the sooner of the deal-watch poll cadence and the next heartbeat. */
    fun nextWakeDelay(): Duration {
        val untilHeartbeat = nextHeartbeatAt?.let { at ->
            val remaining = at - clock.now()
            // Came due while a cycle ran, so no cycle has tried it: wake now, not a failed beat's poll floor later.
            val untried = cycleStartedAt.let { it == null || it < at }
            if (remaining <= Duration.ZERO && untried) Duration.ZERO else cadence.heartbeatWakeDelay(remaining, config.surface, mode)
        }
        // A fresh instance with nothing to watch can only idle until the heartbeat is due — don't burn
        // poll/expedited-cadence wakes on cycles that would do nothing (a restored expedited window
        // matters only to a worker that has a tracking list to fast-poll).
        // Except while a create Steam did not answer is held: that makes the next cycle heartbeat (see [runOnce]), so
        // the poll brings it in, not a heartbeat up to an hour away and past the claim's TTL.
        val heldCreate = heldCreatePending && consecutiveAuthFailures == 0
        if (lastActiveTracking == null && untilHeartbeat != null && !heldCreate) return untilHeartbeat
        val pollClass = if (isExpedited()) PollClass.ExpeditedOffer else PollClass.ActiveOffer
        val poll = cadence.nextPollDelay(config.surface, mode, pollClass)
        return if (untilHeartbeat == null) poll else minOf(poll, untilHeartbeat)
    }

    /**
     * Launches a continuous loop in [scope]. Reacts to scheduled wakes and (floor-gated) pushes from a
     * single consumer. Each cycle is wrapped in `runCatching` so one error never stops the loop.
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val scheduledTicks = Channel<Unit>(Channel.CONFLATED)
        val pushDoorbell = Channel<Unit>(Channel.CONFLATED)
        val forwarders = listOf(
            launch { scheduler.ticks.collect { scheduledTicks.trySend(Unit) } },
            launch { pushChannel.signals.collect { pushDoorbell.trySend(Unit) } },
        )
        try {
            runCycle()
            while (isActive) {
                val fromPush = select {
                    scheduledTicks.onReceive { false }
                    pushDoorbell.onReceive { true }
                }
                if (fromPush) {
                    val wait = cadence.pushCoalesceDelay(clock.now(), lastRunAt, config.surface, mode)
                    if (wait > Duration.ZERO) delay(wait)
                    while (pushDoorbell.tryReceive().isSuccess) { /* coalesce the burst */ }
                }
                runCycle()
            }
        } finally {
            forwarders.forEach { it.cancel() }
            scheduler.cancel()
        }
    }

    /**
     * Direct entry for a push nudge (OS push callback, or the web FE's request-cycle bridge). A push is
     * cadence-respecting: between heartbeats it runs the watch pass on the cached tracking list. A fresh
     * instance has no cache — nothing cadence-respecting to do — so the nudge is honoured with a
     * heartbeat (marked due) instead of a silent idle: the pusher is telling us something changed, and
     * the pre-idle behavior of a fresh worker was to heartbeat on any cycle anyway.
     */
    suspend fun wakeFromPush(signal: PushSignal): TickOutcome? {
        if (signal == PushSignal.CheckSentOffers) sentOffersCheckRequested = true
        if (lastActiveTracking == null) forceHeartbeatNow()
        // Reporting, not raw: a push arrives on a host-owned promise, and a throw there used to be both
        // invisible and enough to skip the caller's re-arm. `null` = the cycle failed (see [runOnceReporting]).
        return runOnceReporting()
    }

    // ---- private -----------------------------------------------------------------------------------

    private suspend fun runCycle() {
        runCatching { runOnce() }.onFailure { failure ->
            // A swallowed throw used to be indistinguishable from a quiet cycle. Cancellation is teardown,
            // not a failure — reporting it would flash an error on every `stopTracker`.
            if (failure !is CancellationException) emit(LifecycleEvent.CycleFailed(failure.redactedSummary()))
        }
        lastRunAt = clock.now()
        scheduler.schedule(nextWakeDelay())
    }

    /**
     * One cycle with the same failure discipline as [runCycle] but **without** rescheduling — for a driver
     * that owns its own re-arm (the web `chrome.alarms` path). A genuine throw is reported and swallowed so
     * the caller always reaches its own re-arm: an aborted cycle must not also cost the next wake, which is
     * what used to happen on web (the throw skipped the re-arm and surfaced only as a console error).
     * Cancellation is rethrown — teardown must stay teardown, and must NOT re-arm anything.
     */
    suspend fun runOnceReporting(): TickOutcome? = try {
        runOnce()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        emit(LifecycleEvent.CycleFailed(e.redactedSummary()))
        null
    }

    private suspend fun sendHeartbeat(steamId: SteamId, foreground: Boolean): HeartbeatResponse {
        val request = HeartbeatRequest(
            clientVersion = config.clientVersion,
            platform = config.surface.platformWireName,
            foreground = foreground,
            steamId = steamId,
            deviceId = deviceId.current(),
            steamSession = if (config.steamSessionInVault) steamSessionState() else null,
            network = heartbeatContext.network,
            backgroundProveAllowed = heartbeatContext.backgroundProveAllowed,
            wakeId = heartbeatContext.wakeId,
        )
        // Read before the request leaves: a lease the backend takes while answering cannot have started earlier, so a
        // slow answer shortens the window this device counts and never stretches it.
        val sentAt = leaseClock?.elapsed()
        val response = marketplace.heartbeat(request)
        if (sentAt != null) recordLeases(response.directives, sentAt)
        request.steamSession?.let { sent -> runCatching { loopState.setLastSentSteamSession(sent.name) } }
        return response
    }

    /** One directive's lease as this device counts it: from [leasedAt] on the lease clock, for [ttl]. */
    private class LeaseWindow(val leasedAt: Duration, val ttl: Duration) {
        fun left(now: Duration): Duration = leasedAt + ttl - now
    }

    /** The lease windows of the directives served to this device, by directive; guarded by [leaseLock]. */
    private val leases = mutableMapOf<DirectiveId, LeaseWindow>()
    private val leaseLock = Mutex()

    /** One renewal heartbeat at a time: the create chains run concurrently and would each send their own. */
    private val leaseRenewal = Mutex()

    /**
     * Starts the lease window of each of [directives] at [sentAt], when the request that served them was sent: a
     * directive served again (the backend serves a directive only while it is unleased or leased to this device) gets
     * a new window. A directive not served again keeps its old one. Windows already over are dropped.
     */
    private suspend fun recordLeases(directives: List<Directive>, sentAt: Duration) = leaseLock.withLock {
        leases.entries.removeAll { it.value.left(sentAt) <= Duration.ZERO }
        directives.forEach { leases[it.directiveId] = LeaseWindow(sentAt, it.leaseTtl ?: config.leaseTtl) }
    }

    /** What is left of [directive]'s lease now, on the lease clock; zero when none was recorded. */
    private suspend fun leaseLeft(directive: Directive, clock: ElapsedClock): Duration = leaseLock.withLock {
        leases[directive.directiveId]?.left(clock.elapsed())?.coerceAtLeast(Duration.ZERO) ?: Duration.ZERO
    }

    /**
     * The lease fence, checked right before each Steam write (create and cancel). Off without a [leaseClock].
     *
     * With at least [LoopConfig.leaseRenewBefore] of the lease left the write goes. With less, or with the window
     * already over, one heartbeat goes first: a heartbeat that serves the directive again renews its lease, and the
     * write goes only if that leaves at least [LoopConfig.leaseRenewBefore]. Otherwise it does not go: another device
     * may hold the lease by now, and two writes are two Steam offers. The window counts from when the request was
     * sent, on a clock that runs through sleep and that no wall clock moves.
     */
    private suspend fun leaseAllowsWrite(directive: Directive, credential: SteamCredential): Boolean {
        val clock = leaseClock ?: return true
        val margin = config.leaseRenewBefore
        if (leaseLeft(directive, clock) >= margin) return true
        leaseRenewal.withLock {
            // A sibling chain may have renewed it while this one waited.
            if (leaseLeft(directive, clock) >= margin) return true
            renewLeases(credential)
        }
        return leaseLeft(directive, clock) >= margin
    }

    /**
     * The lease fence's second look, right before a create's POST and after its bind read: at least
     * [LoopConfig.leaseRenewBefore] left, with no renewal (the write itself needs that time to land and be reported
     * inside the lease, as the first look asks). Off without a [leaseClock].
     */
    private suspend fun leaseStillAllowsWrite(directive: Directive): Boolean =
        leaseClock?.let { leaseLeft(directive, it) >= config.leaseRenewBefore } ?: true

    /**
     * The `time_historical_cutoff` of a create's bind read: where the lease before this one may have started (this
     * lease's start, counted back on the lease clock and turned into Steam's time by the wall clock, less one lease TTL),
     * less [com.dmarket.p2p.tracker.config.SteamWriteConfig.bindLookbackMargin]. Without a [leaseClock] no lease start is
     * known, and the read counts back from now.
     */
    private suspend fun bindCutoff(directive: Directive): Instant = leaseLock.withLock {
        val window = leases[directive.directiveId]
        val sinceLeased = leaseClock?.let { lease -> window?.let { lease.elapsed() - it.leasedAt } } ?: Duration.ZERO
        val ttl = window?.ttl ?: directive.leaseTtl ?: config.leaseTtl
        clock.now() - sinceLeased - ttl - config.tunables.steamWrites.bindLookbackMargin
    }

    /**
     * Before every create writes, on every host, the offer an earlier lease of it made, maybe on another device that
     * never reported it (the backend serves the same `create_offer` again and does not say so): a sent offer to [partner]
     * giving exactly the directive's assets, in a state [CreateOfferMatch.BINDABLE_STATES] names, read with
     * `active_only=1` from [bindCutoff], and not another deal's ([offersOfOtherDeals]). Its result is reported as the
     * create's own, and nothing is created. [Result.success] of `null`: no such offer. A failed read is a
     * [Result.failure]: the caller creates nothing this cycle, and the read runs again when the directive is served again.
     * A Steam read client that does not list sent offers fails every read, so a host without one creates nothing.
     * The read is the cycle's one ([CreateBindScope.sentOffers]), made by the first create that gets here.
     */
    private suspend fun boundOffer(
        directive: Directive,
        partner: SteamId,
        credential: SteamCredential,
        tracking: List<TrackedDeal>,
        bind: CreateBindScope,
    ): Result<CreateOfferResult?> {
        val read = bind.sentOffers {
            // One read covers every create of the cycle, so it reaches back to the earliest cutoff among them.
            val cutoff = (bind.creates + directive).minOf { bindCutoff(it) }
            // A stopped cycle is no failed read: let it through to withDealClaim, which releases the claim on disk.
            runCatchingUnlessCancelled { steamReader.sentOffers(credential, cutoff) }.onFailure {
                // Once per cycle, into the throttle before anything awaits, as a refused POST is: chains re-gate on
                // every step.
                recordBindReadFailure(partner, it)
                emitIfRateLimited(it)
                emit(LifecycleEvent.SteamReadFailed("sent_offers", it.redactedSummary()))
            }
        }
        return read.map { offers ->
            val excluded = offersOfOtherDeals(directive.dealId, tracking) + bind.cancelling
            CreateOfferMatch.bindable(offers, partner, directive.assetIds.toSet(), excluded)?.createResult()
        }
    }

    /**
     * The offers known to belong to a deal other than [dealId]: tracked under another deal, or created for another deal
     * by this device (its create claim). The same item bought again after a cancel is listed by the old deal's offer
     * until that cancel lands, and binding it would report the old deal's offer for the new one.
     */
    private suspend fun offersOfOtherDeals(dealId: DealId?, tracking: List<TrackedDeal>): Set<OfferId> {
        val tracked = tracking.filter { it.dealId != dealId }.mapNotNull { it.steamOfferId }
        val claimed = claims.all()
            .filter { it.action == DirectiveAction.CREATE_OFFER && it.dealId != dealId }
            .mapNotNull { it.outcome?.steamOfferId }
        return (tracked + claimed).toSet()
    }

    /**
     * The heartbeat the lease fence sends to renew this device's leases ([sendHeartbeat] records them). Its tracking
     * list and new directives wait for the next cycle. An answer that names another Steam account than [credential]'s
     * renews nothing: the next cycle blocks on it.
     */
    private suspend fun renewLeases(credential: SteamCredential) {
        val heartbeat = heartbeatOrNull(credential.subjectSteamId, foregroundFor(credential)) ?: return
        emit(LifecycleEvent.HeartbeatSent(heartbeat.ttlSeconds, heartbeat.activeTracking.size, heartbeat.directives.size))
        if (AccountBinding.evaluate(heartbeat.linkedSteamId, credential.subjectSteamId) == AccountBindingStatus.MISMATCH) {
            leaseLock.withLock { heartbeat.directives.forEach { leases.remove(it.directiveId) } }
        }
    }

    private suspend fun scheduleNextHeartbeat(ttlSeconds: Int) {
        val at = clock.now() + cadence.nextHeartbeatDelay(ttlSeconds, config.surface, mode)
        nextHeartbeatAt = at
        loopState.setNextHeartbeatAt(at)
    }

    /**
     * Reconciles the write-claim ledger against what the backend says it is watching, so a claim guards the
     * deal for exactly as long as a duplicate is still possible: a completed create stops guarding once its
     * deal leaves `active_tracking` (done or gone) or comes back **without** a `steam_offer_id` (the backend
     * says no offer exists, so a re-create is legitimate rather than a duplicate). This is also what keeps
     * the stored set bounded to live deals on every platform.
     *
     * Only ever called right after a **successful** heartbeat: [DealWriteGuard.staleClaims] reads an empty
     * tracking list as "watching nothing", which is only true then.
     */
    private suspend fun releaseStaleClaims(heartbeat: HeartbeatResponse) {
        // The writes this heartbeat is leasing keep their claims: that is the re-leased-under-a-fresh-id case
        // the guard exists for, and releasing here would hand it a second Steam write.
        val leased = heartbeat.directives.mapNotNull { directive ->
            directive.dealId?.takeIf {
                directive.action == DirectiveAction.CREATE_OFFER || directive.action == DirectiveAction.CANCEL_OFFER
            }?.let { DealWriteKey(it, directive.action) }
        }.toSet()
        val stale = DealWriteGuard.staleClaims(
            claims = claims.all(),
            activeTracking = heartbeat.activeTracking,
            leasedWrites = leased,
            now = clock.now(),
            ttl = config.tunables.writeClaims.claimTtl,
        )
        if (stale.isNotEmpty()) claims.release(stale)
        // Same reconciliation point, same reason: drop create cooldowns whose deadline has passed so the
        // stored set stays bounded to counterparties actually being held back.
        throttle.prune(clock.now())
    }

    /**
     * Says out loud that a directive arrived and this client will not execute it, once per directive.
     * Always returns 0 (nothing was executed) so it can stand in for the [executeDirectives] call.
     *
     * A loop built with [directivesEnabled] off never answers `/trade-actions`, so the backend re-leases
     * every directive on every heartbeat and the deal parks — for the whole life of the client. That is
     * indistinguishable from a healthy idle client unless it is reported, and it went undiagnosed on the
     * web path for exactly that reason. Reuses [LifecycleEvent.DirectiveDropped], the same event the
     * planner's malformed drops use, on the same reasoning: a directive nobody will act on is a drop.
     */
    private suspend fun announceDirectiveGate(heartbeat: HeartbeatResponse): Int {
        heartbeat.directives.forEach {
            emit(it.dropped("directive execution is disabled on this client"))
        }
        return 0
    }

    /** Execute each leased directive once (single-flight), reporting the outcome. Returns the count run. */
    private suspend fun executeDirectives(heartbeat: HeartbeatResponse, credential: SteamCredential): Int {
        val handled = progress.loadHandledDirectives()
        val plan = DirectivePlanner.plan(heartbeat, handled)
        resendHandledOutcomes(plan.alreadyHandled)
        // Surface every directive this client refuses, then answer for the ones that are answerable.
        plan.dropped.forEach {
            emit(it.directive.dropped(it.reason))
        }
        plan.unsupported.forEach {
            // The backend's own token, not our UNKNOWN placeholder — see DirectiveDropped.kind.
            emit(it.dropped(UNSUPPORTED_ACTION_REASON, kind = it.rawAction ?: it.action.wireName))
        }
        // ABOVE the executability gate on purpose: a heartbeat that leases nothing but refusals is
        // exactly the case this reporting exists for, and returning first would leave those leases held
        // until their TTL — every heartbeat, for as long as the cause lasts.
        reportRefusals(plan.refusals)
        if (plan.isEmpty) return 0

        var done = 0
        if (!config.writesSteam) {
            (plan.creates + plan.cancels).forEach { emit(it.droppedForDeal(OFFER_WRITES_DISABLED)) }
            plan.creates.forEach { resolveCreateWaiter(it, CreateOfferResult.Failed(OFFER_WRITES_DISABLED)) }
            plan.inventoryScans.forEach { if (runInventory(it, credential)) done++ }
            return done
        }
        // This heartbeat's own tracking list backs the role guard, not the cached one: it is the freshest
        // statement of which side we are on for each deal, and it is what leased these very directives.
        val tracking = heartbeat.activeTracking
        // BOTH Steam write surfaces buffer their outcomes here and are reported in ONE /trade-actions call: a
        // heartbeat can lease many creates AND many cancels, and answering each with its own POST made the
        // report volume scale with the write volume. With [LoopConfig.reportEachWrite] each write has already
        // reported itself ([reportWrite]) and the batch carries only what the backend did not accept.
        // `report_inventory` is not here — it answers on its own endpoint (/inventory), which is already one call
        // per directive by contract.
        val attempts = mutableListOf<WriteAttempt>()
        // Creates run before cancels: an offer a cancel of this cycle targets is another deal's, never one to bind.
        val bind = CreateBindScope(plan.creates, cancelling = plan.cancels.mapNotNullTo(mutableSetOf()) { it.steamOfferId })
        attempts += executeCreateChains(plan.creates, credential, heartbeat.linkedSteamId, tracking, bind)
        plan.cancels.forEach { attempts += reportWrite(runCancel(it, credential, heartbeat.linkedSteamId, tracking)) }
        done += flushWriteOutcomes(attempts)
        reportCancelledOfferCodes(attempts.mapNotNull { it.offerReport })
        plan.inventoryScans.forEach { if (runInventory(it, credential)) done++ }
        return done
    }

    /**
     * Sends the offer codes this cycle's settled cancels read ([LoopConfig.reportNotActionable]) on `/trade-events`, in
     * one call. A code the deal's baseline already holds is not sent again; an accepted one joins the baseline, so a deal
     * that returns to tracking does not report it twice.
     *
     * A refusal (`accepted: false` — the backend discards it for a deal already closed) is told and dropped, not
     * retried: the report belongs to the read that settled the cancel, and that cancel is handled, so nothing reads
     * its offer again. It is diagnostic for the backend, and nothing here depends on it landing.
     */
    private suspend fun reportCancelledOfferCodes(reports: List<TradeStatusReport>) {
        if (reports.isEmpty()) return
        val baseline = runCatching { progress.loadReported() }.getOrElse { emptyMap() }
        val fresh = reports.filter { baseline[it.dealId]?.lastOfferCode != it.steamStatusCode }
        if (fresh.isEmpty()) return
        val acks = runCatching { marketplace.reportTradeStatus(fresh) }.fold(
            onSuccess = { ReportAcknowledgement.match(fresh, it) },
            onFailure = { failure -> fresh.map { ReportAck(it, accepted = false, reason = failure.redactedSummary()) } },
        )
        for (ack in acks) {
            val report = ack.report
            if (ack.accepted) {
                emit(LifecycleEvent.TradeStatusReported(report.dealId.value, report.source.wireName, report.steamStatusCode))
            } else {
                emit(
                    LifecycleEvent.TradeStatusReportFailed(
                        report.dealId.value,
                        report.source.wireName,
                        report.steamStatusCode,
                        ack.reason.redactedRemoteText(),
                    ),
                )
            }
        }
        runCatching { persistReported(acks.filter { it.accepted }.map { it.report }, baseline) }
    }

    /**
     * Settles the creates Steam did not answer ([LoopConfig.unansweredCreateGrace]): one read of the account's sent
     * offers decides each held claim ([UnansweredCreateCheck]). Returns the whole read, received offers included when
     * [scanReceivedOffers], so the guard checks it at no extra cost. An offer found completes the claim and is reported
     * `needs_confirmation`/`success` with its id, under the directive that made it; none found past the grace releases
     * the claim and is reported `failed`, so the next lease creates again; too soon, or a failed read, waits for a later
     * cycle. A claim whose window closed is let go of unreported, still guarding the deal until its TTL.
     *
     * Runs before the cycle's directives, so a create re-leased for the deal meets the settled claim. No read at all
     * while nothing is held.
     */
    private suspend fun reconcileUnansweredCreates(credential: SteamCredential): List<SteamSentOffer>? {
        val grace = config.unansweredCreateGrace?.takeIf { directivesEnabled } ?: return null
        val ttl = config.tunables.writeClaims.claimTtl
        val now = clock.now()
        val held = claims.all().mapNotNull { claim ->
            claim.unanswered?.takeIf { claim.phase == ClaimPhase.IN_FLIGHT }?.let { claim to it }
        }
        if (held.isEmpty()) return null
        val (closed, open) = held.partition { (claim, unanswered) -> UnansweredCreateCheck.isClosed(claim, unanswered, now, ttl) }
        closed.forEach { (claim, _) ->
            claims.replace(claim, claim.copy(unanswered = null))
            emit(Directive(claim.directiveId, DirectiveAction.CREATE_OFFER, claim.dealId).droppedForDeal(UNANSWERED_CREATE_UNSETTLED))
        }
        if (open.isEmpty()) return null
        val read = runCatching { readOffers(credential) }.getOrElse {
            emit(LifecycleEvent.SteamReadFailed("sent_offers", it.redactedSummary()))
            return null
        }
        // A received offer is never the one this device's create made.
        val sent = read.filter { it.direction == OfferDirection.SENT }
        val attempts = mutableListOf<WriteAttempt>()
        for ((claim, unanswered) in open) {
            // The answer the create never got, as Steam's offer list gives it.
            val result = when (val verdict = UnansweredCreateCheck.evaluate(claim, unanswered, sent, now, grace)) {
                UnansweredCreateVerdict.NotYet -> continue
                UnansweredCreateVerdict.Absent -> {
                    // On mobile (a lease clock) with unsent creates unreported, no answer and no offer is no proof the
                    // seller failed: the claim goes, nothing is reported, and the lease lapses to the next serve.
                    if (!config.reportUnsentCreates && leaseClock != null) {
                        val directive = Directive(claim.directiveId, DirectiveAction.CREATE_OFFER, claim.dealId)
                        if (claims.replace(claim, null)) emit(directive.droppedForDeal(UNANSWERED_CREATE_ABSENT))
                        continue
                    }
                    CreateOfferResult.Failed(UNANSWERED_CREATE_ABSENT)
                }
                is UnansweredCreateVerdict.Found -> verdict.offer.createResult()
            }
            val outcome = Directive(claim.directiveId, DirectiveAction.CREATE_OFFER, claim.dealId).createOutcome(result)
            val found = result !is CreateOfferResult.Failed
            // Settled only if the claim is still this one: one that lapsed and was taken again is another create's.
            val settled = claim.copy(phase = ClaimPhase.COMPLETED, outcome = outcome, unanswered = null).takeIf { found }
            if (!claims.replace(claim, settled)) continue
            if (found) {
                // The offer exists: the directive must never reach Steam again, exactly as after an answered create.
                markHandled(outcome)
                recordCreateResult(unanswered.partner, result)
                if (result is CreateOfferResult.NeedsConfirmation) armExpedited()
            }
            emitExecuted(outcome)
            attempts += WriteAttempt(outcome = outcome, wroteToSteam = found)
        }
        flushWriteOutcomes(attempts)
        return read
    }

    /** The account's offers for the guard: both directions when [scanReceivedOffers], else the sent ones in one read. */
    private suspend fun readOffers(credential: SteamCredential): List<SteamSentOffer> =
        if (scanReceivedOffers) steamReader.offers(credential) else steamReader.sentOffers(credential)

    /**
     * Runs [SuspiciousOfferCheck] over the account's sent offers, and the received ones when [scanReceivedOffers], and
     * emits the offers it flags for the first time (or at a new level) as [LifecycleEvent.SuspiciousOutgoingOffers],
     * with the earlier warnings this read shows no longer apply. Never writes to Steam.
     *
     * [alreadyRead] is an offers list this cycle read for another reason; it is checked at no cost. Otherwise
     * the check reads Steam only when there is a tracked deal or the host asked ([PushSignal.CheckSentOffers]), and
     * at most once per `CadenceConfig.activeOfferIntervalMs` (per [HOST_REQUESTED_SENT_OFFERS_FLOOR] when the host asked),
     * by a stamp that survives respawns. With no tracked
     * deal and no request it adds no Steam read at all. The persona names of the active sent offers' partners are read
     * for the impersonation check, and with `TrackerConfig.receivedOfferNameCheck` on also those of the received
     * candidates not on the known-scam list, which DMarket is then asked about ([dmarketVerdicts]); when the names read
     * fails the other checks still run, without names.
     */
    private suspend fun checkSentOffers(tracking: List<TrackedDeal>, credential: SteamCredential, alreadyRead: List<SteamSentOffer>?) {
        val offerGuard = offerGuard ?: return
        val now = clock.now()
        val sent = alreadyRead ?: run {
            if (tracking.isEmpty() && !sentOffersCheckRequested) return
            val last = runCatching { offerGuard.lastScanAt() }.getOrNull()
            // The user is looking at the offers page: answer within seconds, not at the next interval.
            val interval = if (sentOffersCheckRequested) HOST_REQUESTED_SENT_OFFERS_FLOOR else config.tunables.cadence.activeOfferInterval
            if (last != null && now - last < interval) return
            runCatching { readOffers(credential) }.getOrElse {
                emit(LifecycleEvent.SteamReadFailed("sent_offers", it.redactedSummary()))
                return
            }
        }
        sentOffersCheckRequested = false
        runCatching { offerGuard.setLastScanAt(now) }
        val nameCheck = config.tunables.receivedOfferNameCheck
        val nameCandidates = sent.filter {
            (it.direction == OfferDirection.SENT && SuspiciousOfferCheck.candidate(it)) ||
                (nameCheck && SuspiciousOfferCheck.receivedNameCandidate(it, knownScamPartners))
        }
        val partners = nameCandidates.mapTo(mutableSetOf()) { it.partner }
        val personaNames = if (partners.isEmpty()) {
            emptyMap()
        } else {
            runCatching { steamReader.personaNames(credential, partners) }.getOrElse {
                emit(LifecycleEvent.SteamReadFailed("persona_names", it.redactedSummary()))
                emptyMap()
            }
        }
        val sentIds = sent.mapTo(mutableSetOf()) { it.offerId }
        val held = mutableSetOf<OfferId>()
        val serverTimes = mutableMapOf<OfferId, Instant>()
        val verdicts = if (nameCheck) dmarketVerdicts(sent, sentIds, personaNames, offerGuard, held, serverTimes) else emptyMap()
        // The grace is measured on DMarket's clock, this "not ours" reply's Date minus the first one's, persisted so a
        // respawn does not restart it and a device clock change cannot move it.
        val notOursFor = if (nameCheck) {
            val since = runCatching {
                offerGuard.recordNotOurs(verdicts, sentIds, serverTimes)
            }.getOrDefault(emptyMap())
            serverTimes.mapNotNull { (id, at) -> since[id]?.let { id to at - it } }.toMap()
        } else {
            emptyMap()
        }
        val found = SuspiciousOfferCheck.evaluate(
            sent = sent,
            tracking = tracking,
            leases = offerGuard.leases(),
            trustedPartners = offerGuard.trustedPartners(),
            knownScamPartners = knownScamPartners,
            now = now,
            personaNames = personaNames,
            receivedNameCheck = nameCheck,
            dmarketVerdicts = verdicts,
            isTradeOurGrace = config.tunables.isTradeOurGrace,
            notOursFor = notOursFor,
        )
        // Without DMarket's answer a received warning cannot be re-derived, so those offers count as unlisted: never
        // cleared. Without the partner's name (a failed read, or a profile the read left out) only a warning made on the
        // name is kept; one made on the known-scam list or on the offer itself is still judged.
        val judged = sent.filter { it.offerId !in held }.mapTo(mutableSetOf()) { it.offerId }
        val nameless = nameCandidates.filter { it.partner !in personaNames }.mapTo(mutableSetOf()) { it.offerId }
        val delta = offerGuard.unreported(found, judged, nameless)
        if (delta.fresh.isNotEmpty() || delta.cleared.isNotEmpty()) {
            emit(LifecycleEvent.SuspiciousOutgoingOffers(delta.fresh, delta.cleared))
        }
    }

    /**
     * DMarket's answers for the received offers whose verdict rests on them ([SuspiciousOfferCheck.asksDmarket]): one
     * request per offer, at most [MAX_DMARKET_VERIFICATIONS_PER_SCAN] per scan, with a remembered `true` answering
     * without one. The offers left without an answer (no verifier, a failed request, past the cap) are added to
     * [held], so a warning already shown for one is kept rather than cleared on missing evidence. The first failed
     * request ends the asking for this scan: a DMarket that is down would otherwise hold the cycle once per offer.
     *
     * A received offer already warned about is asked about too when its partner's name no longer poses as DMarket: a
     * rename is not DMarket's "ours", so its "not ours" holds the warning, and only a `true` (or the offer leaving the
     * read, or the name check going off) clears it.
     *
     * The cap goes first to offers not yet warned about, newest first: a warned offer stays warned without an answer,
     * and only a `true` is remembered (in memory, lost on a respawn), so read order alone would ask the same offers
     * every scan and never reach the rest. Ordering by the persisted warnings survives the respawns.
     *
     * Each `false` that came with a server time (the reply's `Date`) puts it in [serverTimes].
     */
    private suspend fun dmarketVerdicts(
        offers: List<SteamSentOffer>,
        offerIds: Set<OfferId>,
        personaNames: Map<SteamId, String>,
        offerGuard: OfferGuardStore,
        held: MutableSet<OfferId>,
        serverTimes: MutableMap<OfferId, Instant>,
    ): Map<OfferId, Boolean> {
        dmarketOwnedOffers.retainAll(offerIds)
        val warned = runCatching { offerGuard.reported() }.getOrDefault(emptySet())
        val renamed = { offer: SteamSentOffer ->
            offer.offerId in warned &&
                SuspiciousOfferCheck.receivedNameCandidate(offer, knownScamPartners) &&
                offer.partner in personaNames
        }
        val candidates = offers
            .filter { SuspiciousOfferCheck.asksDmarket(it, knownScamPartners, personaNames) || renamed(it) }
            .sortedWith(compareBy<SteamSentOffer> { it.offerId in warned }.thenByDescending { it.createdAt })
        val verdicts = mutableMapOf<OfferId, Boolean>()
        var asked = 0
        var deferred = 0
        var failed = false
        for (offer in candidates) {
            val id = offer.offerId
            if (id in dmarketOwnedOffers) {
                verdicts[id] = true
                continue
            }
            val verifier = offerVerifier
            if (verifier == null || failed || asked == MAX_DMARKET_VERIFICATIONS_PER_SCAN) {
                if (verifier != null && !failed) deferred++
                held += id
                continue
            }
            asked++
            val reply = try {
                verifier.isOurs(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(LifecycleEvent.SteamReadFailed(IS_TRADE_OUR_AXIS, e.redactedSummary()))
                failed = true
                held += id
                continue
            }
            when (reply.isOurs) {
                null -> {
                    emit(LifecycleEvent.SteamReadFailed(IS_TRADE_OUR_AXIS, "no answer for offer ${id.value}"))
                    failed = true
                    held += id
                }
                true -> {
                    dmarketOwnedOffers += id
                    verdicts[id] = true
                }
                false -> {
                    verdicts[id] = false
                    reply.serverTime?.let { serverTimes[id] = it }
                    if (!SuspiciousOfferCheck.asksDmarket(offer, knownScamPartners, personaNames)) held += id
                }
            }
        }
        if (deferred > 0) {
            emit(LifecycleEvent.SteamReadFailed(IS_TRADE_OUR_AXIS, "$deferred offers left for the next scan"))
        }
        return verdicts
    }

    /**
     * Reports every Steam write this cycle performed in **one** `/trade-actions` call, then prunes the stored
     * outcomes the backend accepted. Returns how many directives to count as executed.
     *
     * Reporting is deferred to here rather than done inside each write because a cycle can perform a create per
     * counterparty chain step plus a cancel per leased cancel directive, and a POST per outcome made the report
     * volume scale with the write volume. Deferring is safe on the axis that matters: each outcome was already
     * `markHandled` + persisted at the moment its Steam write succeeded, so a worker that dies before this flush
     * cannot re-execute the write — the backend re-leases the directive and [resendHandledOutcomes] re-sends the
     * stored outcome instead. With [LoopConfig.reportEachWrite] the writes reported themselves ([reportWrite]): an
     * accepted or rejected one carries no outcome here, so this call holds only the ones absent from their response or
     * lost to the network (often none, and then no request is made).
     */
    private suspend fun flushWriteOutcomes(attempts: List<WriteAttempt>): Int {
        if (attempts.isEmpty()) return 0
        val accepted = reportOutcomes(attempts.mapNotNull { it.outcome })
        // One store write for the whole set: each prune is a full read-modify-write of the persisted outcome
        // map on every platform, so pruning per id would cost one of those per accepted write.
        pruneOutcomes(attempts.mapNotNullTo(mutableSetOf()) { it.prunableId(accepted) })
        return attempts.count { it.counted(accepted) }
    }

    /**
     * Reports [attempt]'s outcome in a `/trade-actions` call of its own, right after its Steam write answered
     * ([LoopConfig.reportEachWrite]; otherwise [attempt] is returned as it is, for the batch). Accepted: its stored
     * outcome is pruned now and the attempt leaves the batch, still counted ([WriteAttempt.countedOutOfBand]). Rejected
     * by the backend: it leaves the batch too, since the same report would be rejected again, and its stored outcome
     * waits for the re-lease ([resendHandledOutcomes]). Absent from the response or lost to the network: unchanged, so
     * [flushWriteOutcomes] sends it again, and after that it waits for the re-lease as well.
     */
    private suspend fun reportWrite(attempt: WriteAttempt): WriteAttempt {
        val outcome = attempt.outcome
        if (!config.reportEachWrite || outcome == null) return attempt
        val ack = reportOutcomeAcks(listOf(outcome)).single()
        return when {
            ack.accepted -> {
                attempt.prunableId(mapOf(outcome.directiveId to true))?.let { pruneOutcome(it) }
                attempt.copy(outcome = null, countedOutOfBand = true)
            }
            ack.reason != DirectiveAcknowledgement.NO_RESULT -> attempt.copy(outcome = null)
            else -> attempt
        }
    }

    /**
     * A re-served handled directive means our earlier `/trade-actions` report never landed (the
     * backend's lease expired and it re-leased) — re-send the stored outcome, **never** re-execute the
     * Steam write, and prune it once the backend accepts. One attempt per heartbeat: the retry cadence
     * stays backend-controlled. A handled directive with no stored outcome (pre-persistence legacy, or
     * already pruned) is skipped, visibly.
     */
    private suspend fun resendHandledOutcomes(reServed: List<Directive>) {
        if (reServed.isEmpty()) return
        val stored = runCatching { progress.loadDirectiveOutcomes() }.getOrElse { emptyMap() }
        val resend = mutableListOf<DirectiveOutcome>()
        for (directive in reServed) {
            val outcome = stored[directive.directiveId]
            if (outcome == null) {
                emit(LifecycleEvent.HandledDirectiveSkipped(directive.action.wireName, directive.directiveId.value))
            } else {
                resend += outcome
            }
        }
        // One call for the whole re-served set: the backend can re-lease many directives in a single heartbeat,
        // and this path used to answer each of them with its own POST.
        val accepted = reportOutcomes(resend)
        pruneOutcomes(resend.mapNotNullTo(mutableSetOf()) { it.directiveId.takeIf { id -> accepted[id] == true } })
        for (outcome in resend) {
            emit(
                LifecycleEvent.DirectiveOutcomeResent(
                    kind = outcome.action.wireName,
                    directiveId = outcome.directiveId.value,
                    status = outcome.status.name,
                    accepted = accepted[outcome.directiveId] == true,
                ),
            )
        }
    }

    /**
     * Persists one handled `directive_id` immediately. A Steam **write** must be marked handled the
     * moment it succeeds — before its `/trade-actions` report — because a failed report makes the
     * backend re-lease the directive on a later heartbeat, and re-executing a completed write means a
     * duplicate live Steam offer (which the backend cannot dedupe).
     */
    private suspend fun markHandled(id: DirectiveId) {
        runCatching { progress.recordHandledDirectives(setOf(id)) }
    }

    /**
     * [markHandled] + persist the outcome so it can be re-sent on a re-lease ([resendHandledOutcomes]).
     * Handled id first, outcome second: a crash between the two degrades to the (safe) skip-event
     * behaviour, whereas the reverse order could re-execute a completed Steam write.
     */
    private suspend fun markHandled(outcome: DirectiveOutcome) {
        markHandled(outcome.directiveId)
        runCatching { progress.recordDirectiveOutcome(outcome) }
    }

    /** Drops a stored outcome once its report was accepted — nothing left to re-send. */
    private suspend fun pruneOutcome(id: DirectiveId) = pruneOutcomes(setOf(id))

    /**
     * Drops [ids]' stored outcomes in one store write. Worth batching rather than looping [pruneOutcome]: every
     * implementation of [TrackerProgressStore.clearDirectiveOutcomes] is a read-modify-write of the whole
     * persisted map (on web, one mutex-serialised `storage.local` round trip), so per-id pruning costs one of
     * those per accepted write.
     */
    private suspend fun pruneOutcomes(ids: Set<DirectiveId>) {
        if (ids.isEmpty()) return
        runCatching { progress.clearDirectiveOutcomes(ids) }
    }

    /**
     * Runs this cycle's leased `create_offer` directives as **one chain per counterparty**: sequential inside
     * a chain, chains concurrent with each other, and a chain abandoned at its first failure. Returns how
     * many directives to count as executed.
     *
     * Why grouped rather than flat: Steam counts **outstanding offers per partner** and refuses creates past
     * that cap, while the backend leases every create it wants done — in the session that motivated this, up
     * to 30 per heartbeat, all for one partner. Run flat, that meant ~20 doomed POSTs per heartbeat and
     * eventually Steam refusing the create surface outright. Per-partner chains fix both halves: within a
     * partner one create at a time means a refusal is learned **once** instead of once per leased directive,
     * and across partners the isolation means one counterparty over quota cannot starve the rest.
     *
     * Concurrency: `coroutineScope` + `async` per chain, so a failure in one chain cannot cancel a sibling
     * (each chain converts its own failures into results; nothing throws out of a chain) and the whole set is
     * awaited before the cycle moves on. The shared state a chain touches — the claim store, the progress
     * store, the throttle — is each guarded by its own mutex.
     *
     * On the **web** target the POSTs themselves still serialize: `FetchSteamOfferCreator` holds a single
     * create mutex because its anti-CSRF `Referer` rewrite installs one fixed `declarativeNetRequest` rule
     * for the fixed create URL, and two overlapping creates would clobber each other's rule. So there the
     * chains are *logically* concurrent — independent progress, independent failure, fair ordering — while
     * the transport is one-at-a-time. Every property this method exists for survives that; only the wall-clock
     * overlap waits for a target without the rule constraint.
     */
    private suspend fun executeCreateChains(
        creates: List<Directive>,
        credential: SteamCredential,
        linkedSteamId: SteamId?,
        tracking: List<TrackedDeal>,
        bind: CreateBindScope,
    ): List<WriteAttempt> {
        if (creates.isEmpty()) return emptyList()
        // A token too close to its expiry would leave an offer the seller cannot confirm in time on this
        // session: defer every create, unreported, so the lease lapses and returns once a fresh token is in.
        config.minWriteTokenLifetime?.let { minimum ->
            if (credential.expiresAt - clock.now() < minimum) {
                creates.forEach { emitDeferredCreate(it, TOKEN_EXPIRING_DEFER_REASON, retryAfterSeconds = null) }
                return emptyList()
            }
        }
        val chainPlan = CreateChainPlanner.plan(
            creates = creates,
            throttle = throttle.snapshot(),
            now = clock.now(),
            limits = config.tunables.steamWrites,
        )
        chainPlan.deferred.forEach { emitDeferredCreate(it.directive, it.reason, it.retryAfterSeconds) }
        if (chainPlan.isEmpty) return emptyList()
        return coroutineScope {
            chainPlan.chains
                .map { chain -> async { runCreateChain(chain, credential, linkedSteamId, tracking, bind) } }
                .awaitAll()
                .flatten()
        }
    }

    /**
     * One counterparty's creates, strictly one at a time. Stops at the first failure — or as soon as the
     * throttle parks this partner or the whole surface, which a **sibling** chain's failure can do mid-flight,
     * hence the re-check on every step rather than only in the planner.
     */
    private suspend fun runCreateChain(
        chain: CreateChain,
        credential: SteamCredential,
        linkedSteamId: SteamId?,
        tracking: List<TrackedDeal>,
        bind: CreateBindScope,
    ): List<WriteAttempt> {
        val attempts = mutableListOf<WriteAttempt>()
        chain.directives.forEachIndexed { index, directive ->
            throttledCreate(chain.partner)?.let { throttled ->
                // The gate fired before this create ran, so it is abandoned along with everything after it.
                abandonChain(chain, directive, throttled.deferReason(), index, throttled.retryAfterSeconds)
                return attempts
            }
            val attempt = reportWrite(runCreate(directive, credential, linkedSteamId, tracking, bind))
            attempts += attempt
            if (attempt.stopChain) {
                // This create did run (and failed), so the abandoned tail starts after it.
                abandonChain(chain, directive, attempt.reason ?: "create failed", index + 1, null, attempt.notSent)
                return attempts
            }
        }
        return attempts
    }

    /**
     * Gives up on the rest of [chain] from [tailFrom] onwards: one summary event naming the chain, the
     * directive it stopped at and how many creates were dropped, then a per-directive deferral for each one so
     * none of them vanishes from the log silently. A chain that stopped on its own last directive has an empty
     * tail and says nothing — there is nothing left to abandon.
     *
     * A chain stopped by a create the transport could not send ([notSent]: the Steam proxy is unreachable) holds its
     * tail back for that reason, as that create was: each one deferred with the proxy reason, its waiter answered
     * [notSent], and never reported.
     */
    private suspend fun abandonChain(
        chain: CreateChain,
        at: Directive,
        reason: String,
        tailFrom: Int,
        retryAfterSeconds: Int?,
        notSent: CreateOfferResult.NotSent? = null,
    ) {
        val tail = chain.directives.drop(tailFrom)
        if (tail.isEmpty()) return
        emit(
            LifecycleEvent.CreateChainStopped(
                partnerSteamId = chain.partner.value,
                directiveId = at.directiveId.value,
                reason = reason,
                skipped = tail.size,
            ),
        )
        tail.forEach {
            if (notSent != null) {
                emitDeferred(it, notSent.reason, retryAfterSeconds = null)
                resolveCreateWaiter(it, notSent)
            } else {
                emitDeferredCreate(it, PARTNER_PARKED_MID_CHAIN, retryAfterSeconds)
            }
        }
    }

    /**
     * `create_offer`: POST the Steam trade, stopping at NeedsConfirmation.
     *
     * Does **not** report: it returns its [DirectiveOutcome] inside a [WriteAttempt] for [reportWrite] and
     * [flushWriteOutcomes] to report. It also tells its chain whether to
     * stop, which is a different question from whether this directive is done with. See [executeCreateChains].
     */
    private suspend fun runCreate(
        directive: Directive,
        credential: SteamCredential,
        linkedSteamId: SteamId?,
        activeTracking: List<TrackedDeal>,
        bind: CreateBindScope,
    ): WriteAttempt {
        val partner = directive.partnerSteamId ?: return WriteAttempt.SKIPPED
        // Wrong-account guard (defense-in-depth: runOnce already skips executeDirectives on a mismatch).
        // Never write to Steam for a wrong-account session; report FAILED to release the lease, but do NOT
        // markHandled — nothing was written, so a re-lease is simply re-blocked (safely idempotent).
        // It also ends the chain: the session is wrong for every deal, not just this one.
        if (!accountAllowsWrite(linkedSteamId, credential.subjectSteamId, directive.action.wireName)) {
            resolveCreateWaiter(
                directive,
                CreateOfferResult.AccountMismatch(linkedSteamId ?: credential.subjectSteamId, credential.subjectSteamId),
            )
            if (!config.reportUnsentCreates) {
                emit(directive.dropped(ACCOUNT_MISMATCH_ERROR))
                return WriteAttempt(stopChain = true, reason = ACCOUNT_MISMATCH_ERROR)
            }
            emit(directive.executedFailed(ACCOUNT_MISMATCH_ERROR))
            return WriteAttempt(
                outcome = directive.outcome(DirectiveStatus.FAILED, error = ACCOUNT_MISMATCH_ERROR),
                stopChain = true,
                reason = ACCOUNT_MISMATCH_ERROR,
            )
        }
        // Role guard, on the same terms: writes belong to the seller alone, so a deal this heartbeat reports
        // us as the BUYER on can never earn one, whatever the backend leased. Unlike the account guard this is
        // per-deal, so the chain continues — the next deal for this partner may well be ours to write.
        if (!roleAllowsWrite(activeTracking, directive)) {
            resolveCreateWaiter(directive, CreateOfferResult.Failed(BUYER_ROLE_WRITE_ERROR))
            return WriteAttempt.SKIPPED
        }
        // Deal-keyed duplicate guard: directive-id single-flight cannot see a *fresh* directive_id leased
        // for a deal whose offer this device already created (a lost /trade-actions report, or a backend
        // retry), and Steam would happily create a second live offer for it.
        // Set once the POST starts: from then on a cancelled cycle cannot tell whether Steam made the offer.
        var posted: UnansweredCreate? = null
        return withDealClaim(
            dealId = directive.dealId,
            action = DirectiveAction.CREATE_OFFER,
            directiveId = directive.directiveId,
            heldIfCancelled = { posted },
            onDuplicate = { verdict ->
                // A suppressed duplicate wrote nothing and says nothing about Steam's appetite — carry on. Its
                // replay reports itself (it restates an *earlier* write's outcome, not this cycle's), so it is
                // already tallied and must not join the batch.
                val replayed = resendClaimedOutcome(verdict.claim, directive.directiveId)
                resolveCreateWaiter(
                    directive,
                    replayed?.steamOfferId?.let(
                        CreateOfferResult::AlreadyCreated,
                    ) ?: CreateOfferResult.CreateInFlight(verdict.claim.dealId),
                )
                WriteAttempt(countedOutOfBand = replayed != null)
            },
            credential = credential,
        ) {
            // Checked past the claim guard, so a create this device already made is still restated above. The claim
            // is released: nothing was written, and the backend re-leases the create once the pause is lifted.
            if (createsPaused) {
                emit(directive.droppedForDeal(CREATES_PAUSED_DROP_REASON))
                resolveCreateWaiter(directive, CreateOfferResult.CreatesPaused)
                return@withDealClaim WriteAttempt.SKIPPED to ClaimEnd.Released
            }
            // Last before the POST. The rest of the chain was leased with this create, so it stops here too.
            if (!leaseAllowsWrite(directive, credential)) {
                emit(directive.droppedForDeal(LEASE_LAPSED_DROP_REASON))
                resolveCreateWaiter(directive, CreateOfferResult.Failed(LEASE_LAPSED_DROP_REASON))
                return@withDealClaim WriteAttempt(stopChain = true, reason = LEASE_LAPSED_DROP_REASON) to ClaimEnd.Released
            }
            // Before the POST, so the suspicious-offer check already knows this offer when Steam lists it, whatever
            // happens to the create's answer. Before the bind read too: the offer it finds is this deal's.
            directive.dealId?.let { offerGuard?.addLease(CreateLease(it, partner, directive.assetIds.toSet(), clock.now())) }
            // An unread offer list is no proof there is no offer: creating now could make the deal's second one.
            val bound = boundOffer(directive, partner, credential, activeTracking, bind).getOrElse {
                // The proxy kept the read from Steam: the create is not sent, exactly as when it keeps the POST.
                if (it is SteamProxyUnreachableException) {
                    val notSent = CreateOfferResult.NotSent(STEAM_PROXY_UNREACHABLE_REASON)
                    emitDeferred(directive, notSent.reason, retryAfterSeconds = null)
                    resolveCreateWaiter(directive, notSent)
                    return@withDealClaim WriteAttempt(stopChain = true, reason = notSent.reason, notSent = notSent) to ClaimEnd.Released
                }
                emit(directive.droppedForDeal(BIND_READ_FAILED_DROP_REASON))
                resolveCreateWaiter(directive, CreateOfferResult.Failed(BIND_READ_FAILED_DROP_REASON))
                return@withDealClaim WriteAttempt(stopChain = true, reason = BIND_READ_FAILED_DROP_REASON) to ClaimEnd.Released
            }
            // The read may have waited for another chain's and taken a refresh: check the lease again before the POST,
            // with no renewal now. A bound offer writes nothing to Steam, so it needs no lease left.
            if (bound == null && !leaseStillAllowsWrite(directive)) {
                emit(directive.droppedForDeal(LEASE_LAPSED_DROP_REASON))
                resolveCreateWaiter(directive, CreateOfferResult.Failed(LEASE_LAPSED_DROP_REASON))
                return@withDealClaim WriteAttempt(stopChain = true, reason = LEASE_LAPSED_DROP_REASON) to ClaimEnd.Released
            }
            // A throwing creator (a rejected fetch — network down, missing host permission, CORS — or
            // body/regex drift) is a FAILED create, exactly as it is on the cancel surface and on the host
            // fast path: fold it into the outcome below so it is reported and surfaced. Returning early
            // instead left the lease held with no /trade-actions answer and no lifecycle event, so the
            // backend re-leased the directive forever and the deal stalled invisibly.
            // Only with a grace to settle it: without one nothing reads a held claim before its TTL.
            if (bound == null && config.unansweredCreateGrace != null) {
                posted = UnansweredCreate(partner, directive.assetIds.toSet(), directive.deadline)
            }
            // A cancellation is let through: the cycle was stopped, which says nothing about Steam or the seller.
            val result = bound ?: runCatchingUnlessCancelled {
                offerCreator.createOffer(credential, TradeDraft(partner, directive.assetIds, directive.tradeToken))
            }.getOrElse { CreateOfferResult.Failed(it.redactedSummary()) }.diagnosed()
            // Steam refused it, or it never left: nothing was written, so a cancel from here on releases the claim. A
            // created offer keeps it held, or the release would let the deal be created twice.
            val refused = result is CreateOfferResult.Failed && result.cause != SteamCreateFailureCause.TRANSPORT
            if (refused || result is CreateOfferResult.NotSent) posted = null
            // Feed the surface's verdict back FIRST, before anything that awaits: the sibling chains are running
            // concurrently and re-gate on every step, so the sooner a refusal lands in the throttle the fewer
            // doomed creates they attempt. A bound offer is no write, so it says nothing about the surface.
            if (bound == null) recordCreateResult(partner, result)
            resolveCreateWaiter(directive, result)
            // Never sent (the account's Steam proxy could not be reached): deferred like a create the token is too
            // short for, so it is never reported failed, and the claim goes with nothing written. The chain stops:
            // the next create for this partner would go the same way.
            if (result is CreateOfferResult.NotSent) {
                emitDeferred(directive, result.reason, retryAfterSeconds = null)
                return@withDealClaim WriteAttempt(stopChain = true, reason = result.reason, notSent = result) to ClaimEnd.Released
            }
            // No answer from Steam: held, not reported, and the chain stops as on any failed create.
            holdIfUnanswered(result, directive)?.let {
                val error = (result as CreateOfferResult.Failed).error
                return@withDealClaim WriteAttempt(stopChain = true, reason = error) to ClaimEnd.Held(it)
            }
            val wroteToSteam = result is CreateOfferResult.NeedsConfirmation || result is CreateOfferResult.Created
            val outcome = directive.createOutcome(result)
            // Marked handled the moment the write succeeds, BEFORE its report leaves — which is exactly what
            // makes deferring the report to the end of the cycle safe: a worker that dies in between cannot
            // re-execute the write, it re-sends the stored outcome on the backend's next re-lease.
            //
            // A FAILED create wrote nothing to Steam, so it stays unhandled (and unclaimed) and is re-executed
            // on the next re-lease regardless of whether its FAILED report was accepted — an accepted report
            // means "received", not "stop retrying". The backend ends the retries by no longer re-serving the
            // directive; until it does, the throttle above is what keeps those re-leases off Steam.
            if (wroteToSteam) markHandled(outcome)
            // Expedite the deal-watch while the new offer awaits the seller's mobile confirmation (state
            // 9). This runs inside the cycle, so runCycle()'s trailing reschedule picks up the window.
            if (result is CreateOfferResult.NeedsConfirmation) armExpedited()
            emitExecuted(outcome)
            val attempt = WriteAttempt(
                outcome = outcome,
                wroteToSteam = wroteToSteam,
                // Any Steam-side refusal ends this partner's chain for the cycle: the next create for them
                // would learn nothing new, and pushing on is what escalates a quota refusal into a blocked
                // surface. A rate-limit/transport failure additionally opened a cooldown above.
                stopChain = result is CreateOfferResult.Failed,
                reason = (result as? CreateOfferResult.Failed)?.error,
            )
            attempt to outcome.takeIf { wroteToSteam }.claimEnd()
        }
    }

    /**
     * `cancel_offer`: cancel the dangling Steam offer.
     *
     * Like [runCreate], it does **not** report — it returns its [DirectiveOutcome] inside a [WriteAttempt] for
     * [reportWrite] and [flushWriteOutcomes], which reports the cycle's creates and cancels together in one call.
     */
    private suspend fun runCancel(
        directive: Directive,
        credential: SteamCredential,
        linkedSteamId: SteamId?,
        activeTracking: List<TrackedDeal>,
    ): WriteAttempt {
        val offerId = directive.steamOfferId ?: return WriteAttempt.SKIPPED
        // Wrong-account guard, on the same terms as the create ([accountAllowsWrite]) — and it matters here
        // for its own reason: a cancel POSTed from another account's cookie session cannot cancel OUR offer,
        // yet the loop reads Steam's answer as the whole outcome, so a cancel that changed nothing could be
        // reported SUCCESS while the offer is still live (and its create claim released for a re-create).
        // Report FAILED to release the lease; nothing was written, so no markHandled — a re-lease is simply
        // re-blocked.
        if (!accountAllowsWrite(linkedSteamId, credential.subjectSteamId, directive.action.wireName)) {
            emit(directive.executedFailed(ACCOUNT_MISMATCH_ERROR))
            return WriteAttempt(outcome = directive.outcome(DirectiveStatus.FAILED, error = ACCOUNT_MISMATCH_ERROR))
        }
        // Role guard: a buyer-role deal earns no write on either surface. Cancel matters as much as create —
        // the buyer cancelling the seller's offer would abort a live delivery from the wrong side of it.
        if (!roleAllowsWrite(activeTracking, directive)) return WriteAttempt.SKIPPED
        // Guarded like the create: cancelling twice is not as damaging as creating twice, but it is still a
        // non-idempotent write whose second attempt can only fail (the offer is already gone) and be
        // reported as a failure the backend then retries.
        return withDealClaim(
            dealId = directive.dealId,
            action = DirectiveAction.CANCEL_OFFER,
            directiveId = directive.directiveId,
            onDuplicate = { verdict ->
                // The replay reports itself (it restates an earlier write's outcome), so it is already tallied
                // and must not join this cycle's batch.
                WriteAttempt(countedOutOfBand = resendClaimedOutcome(verdict.claim, directive.directiveId) != null)
            },
        ) {
            if (!leaseAllowsWrite(directive, credential)) {
                emit(directive.droppedForDeal(LEASE_LAPSED_DROP_REASON))
                return@withDealClaim WriteAttempt.SKIPPED to ClaimEnd.Released
            }
            // Steam's own (redacted) refusal travels with the FAILED outcome, exactly as it does on the
            // create surface — the port goes out of its way to produce it (`failOnRefusal` throws
            // "Steam cancel refused with EResult <n>", and a non-OK HTTP status throws its own sanitized
            // summary), and a flat "cancel failed" threw all of it away. That string is the only thing the
            // backend can tell two very different situations apart by: an offer Steam has already killed or
            // cannot find — where re-leasing the directive can never succeed and the offer is not in fact
            // dangling — versus a transport blip or a 5xx, where the next re-lease very likely works. Without
            // it every failure looks identical, so the retries run out their fixed budget and the give-up
            // carries no diagnosis (observed on the open beta: cancel asks failing with nothing to read).
            val result = runCatchingUnlessCancelled { offerCanceller.cancelOffer(credential, offerId) }
                .getOrElse { CancelOfferResult.Refused(it.redactedSummary()) }
            // Never sent (the account's Steam proxy could not be reached): the offer is as it was, so there is nothing
            // to read and nothing to report. Deferred like a create not sent, its claim released; the backend re-leases
            // it once the lease lapses.
            if (result is CancelOfferResult.NotSent) {
                emitDeferred(directive, result.reason, retryAfterSeconds = null)
                return@withDealClaim WriteAttempt.SKIPPED to ClaimEnd.Released
            }
            val write = result.write()
            // One read of the offer for any cancel that did not plainly land ([LoopConfig.checkFailedCancels]): its
            // state is what tells a live offer from one already gone, and an unanswered write from a landed one.
            val verdict = if (write == null || !config.checkFailedCancels) null else checkFailedCancel(credential, offerId)
            val decision = if (write == null) {
                CancelDecision.Report(DirectiveStatus.SUCCESS, null, settled = true)
            } else {
                FailedCancelCheck.decide(write, result.error().orEmpty(), verdict, config.reportNotActionable)
            }
            val checked = verdict?.let {
                LifecycleEvent.FailedCancelChecked(directive.dealId?.value, offerId.value, it.kind.wireName, it.offerState)
            }
            if (decision !is CancelDecision.Report) {
                // Whether the write landed is unknown and the read did not tell: report nothing, keep nothing, and let
                // the lease lapse. A `failed` would be an instruction to cancel again on the strength of nothing.
                emit(directive.droppedForDeal(CANCEL_UNANSWERED_UNREAD))
                checked?.let { emit(it) }
                return@withDealClaim WriteAttempt.SKIPPED to ClaimEnd.Released
            }
            val outcome = directive.outcome(decision.status, error = decision.error)
            // Over for this device: the offer is gone, or can never be active again, so a re-lease is answered
            // with this outcome rather than another write.
            val settled = decision.settled
            // Marked handled before the report leaves, which is what makes the deferred (batched) report safe:
            // a worker that dies in between re-sends the stored outcome instead of re-cancelling.
            //
            // Any other failed cancel changed nothing on Steam (the offer may still dangle), so it stays unhandled
            // (and unclaimed) and is re-executed on the backend's next re-lease, whether or not the FAILED report
            // was accepted. The backend ends the retries by no longer re-serving it.
            if (settled) markHandled(outcome)
            // A cancelled offer is gone, so the create claim for this deal has nothing left to protect — and
            // a re-create is now the expected next step. Release it causally rather than making the deal wait
            // out the TTL: this, not the tracking heuristic, is what unblocks a legitimate cancel-then-recreate.
            if (decision.status == DirectiveStatus.SUCCESS) {
                directive.dealId?.let { claims.release(setOf(DealWriteKey(it, DirectiveAction.CREATE_OFFER))) }
            }
            emitExecuted(outcome, offerId)
            checked?.let { emit(it) }
            val offerReport = cancelledOfferReport(directive, verdict, settled, activeTracking)
            WriteAttempt(outcome = outcome, wroteToSteam = settled, offerReport = offerReport) to outcome.takeIf { settled }.claimEnd()
        }
    }

    /**
     * The offer code a settled cancel read, as a report for `/trade-events` ([LoopConfig.reportNotActionable]): the
     * backend learns what the offer became, which an EResult `11` alone does not say. Only for a deal this heartbeat
     * does not track — a tracked deal's offer is the watch's to report, behind any proof it owes — and only from the
     * read that settles the cancel, which is what makes it one-shot: the cancel is handled, so it is never read again.
     */
    private fun cancelledOfferReport(
        directive: Directive,
        verdict: FailedCancelVerdict?,
        settled: Boolean,
        activeTracking: List<TrackedDeal>,
    ): TradeStatusReport? {
        if (!config.reportNotActionable || !settled) return null
        val state = verdict?.offerState ?: return null
        val dealId = directive.dealId?.takeIf { deal -> activeTracking.none { it.dealId == deal } } ?: return null
        return TradeStatusReport(dealId, TradeStatusSource.OFFER, state, clock.now())
    }

    /** What Steam's answer said about a write that did not plainly land; `null` for one that did. */
    private fun CancelOfferResult.write(): CancelWrite? = when (this) {
        CancelOfferResult.Cancelled -> null
        CancelOfferResult.NotLive -> CancelWrite.NOT_LIVE
        is CancelOfferResult.Unanswered -> CancelWrite.UNANSWERED
        // Not sent, so not landed; deferred before it is ever read this way.
        is CancelOfferResult.Refused, is CancelOfferResult.NotSent -> CancelWrite.REFUSED
    }

    /** The text a cancel that did not land reports; `null` for one that did. */
    private fun CancelOfferResult.error(): String? = when (this) {
        CancelOfferResult.Cancelled -> null
        CancelOfferResult.NotLive -> CANCEL_NOT_LIVE_ERROR
        is CancelOfferResult.Unanswered -> error
        is CancelOfferResult.Refused -> error
        is CancelOfferResult.NotSent -> reason
    }

    /**
     * What one read of [offerId] says about a cancel Steam refused ([LoopConfig.checkFailedCancels]). A failed read
     * is told as any other and leaves the failure standing.
     */
    private suspend fun checkFailedCancel(credential: SteamCredential, offerId: OfferId): FailedCancelVerdict {
        val state = runCatching { steamReader.offerSnapshots(credential, setOf(offerId))[offerId]?.state }.getOrElse {
            emit(LifecycleEvent.SteamReadFailed("offer", it.redactedSummary()))
            null
        }
        return FailedCancelCheck.verdict(state)
    }

    /**
     * `report_inventory`: scan the seller's Steam inventory and report the **present** asset ids of the
     * directive's on-sale set; the backend computes the stale diff. `scan_complete=false` on a failed
     * scan so the backend skips cancelling (mass-cancel guard).
     */
    private suspend fun runInventory(directive: Directive, credential: SteamCredential): Boolean {
        // Completeness now rides the port's own return value (a truncated page, an unusable body, an
        // exhausted page budget or a throw all yield complete=false), so there is no reader-identity
        // special case here any more — including for NoOpSteamInventoryReader, which reports INCOMPLETE.
        val scan = runCatching { inventoryReader.scanOwnInventory(credential) }.getOrElse { InventoryScan.INCOMPLETE }
        // Still only the directive's on-sale set, never the whole inventory. On an incomplete scan this
        // is a PARTIAL intersection, which is fine: the backend ignores the payload when scanComplete is
        // false, and if it ever didn't, a partial list is strictly safer than an empty one.
        val present = directive.assetIds.filter { it in scan.assetIds }
        val report = InventoryReport(
            directiveId = directive.directiveId,
            steamId = credential.subjectSteamId,
            deviceId = deviceId.current(),
            scanComplete = scan.complete,
            presentAssetIds = present,
            contextId = directive.contextId,
        )
        val inventoryAck = runCatching { marketplace.reportInventory(report) }
        val accepted = inventoryAck.getOrNull()?.accepted == true
        if (!accepted) {
            emit(
                LifecycleEvent.DirectiveReportFailed(
                    kind = directive.action.wireName,
                    directiveId = directive.directiveId.value,
                    reason = inventoryAck.getOrNull()?.reason.redactedRemoteText()
                        ?: inventoryAck.exceptionOrNull()?.redactedSummary(),
                ),
            )
        }
        // The report *is* the execution here (a re-scan is a harmless read), so acceptance-gating
        // the handled mark is correct: an unreported scan should be retried on re-lease. Completeness
        // gates it too — a truncated scan the backend accepted told it nothing actionable, so marking it
        // handled would single-flight the directive out and the seller's inventory would never be
        // re-scanned. Leaving it unhandled means the next re-lease tries again.
        if (accepted && scan.complete) markHandled(directive.directiveId)
        emit(LifecycleEvent.DirectiveExecuted("report_inventory", if (report.scanComplete) "SUCCESS" else "FAILED"))
        return accepted
    }

    companion object {
        /**
         * How long a deal may be missing from the backend's active tracking before its reported codes leave the
         * journal. One heartbeat that lacks a deal is not the deal leaving: the backend serves no code to re-seed it
         * from, so a row dropped at once costs that deal a repeated report and, on a deal that requires proofs, a
         * second notary session when it is back.
         */
        val REPORTED_ABSENCE_GRACE: Duration = 24.hours
    }

    /**
     * Drops the reported codes of the deals that have been missing from the [tracking] set for [REPORTED_ABSENCE_GRACE],
     * once per cycle, at its start and with no early return in front of it (the last deal leaving is what empties the
     * list). The journal is union-only otherwise, re-read every cycle and kept on disk, so a restart would not shrink it.
     * A deal missing from one heartbeat keeps its row: the backend sends no code to re-seed it, so without the row the
     * deal's next cycle would report its code again and, when it requires proofs, open another notary session. When a
     * deal went missing is held in memory, so after a restart a stored row of an untracked deal waits the whole grace
     * from this instance's first cycle. Ahead of the directives on purpose: a cancel that settles an untracked deal's
     * offer joins the baseline in its own cycle ([reportCancelledOfferCodes]) and goes on the next one. Fail-open, like
     * the ledgers beside it: a failed read or write keeps the rows and is tried again next cycle.
     */
    private suspend fun pruneReported(tracking: List<TrackedDeal>) {
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        // A failed read is said once, by the watch pass of this cycle that reads the same key.
        val stored = try {
            progress.loadReported().keys
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return
        }
        val now = clock.now()
        val absent = stored - trackedIds
        reportedAbsentSince.keys.retainAll(absent)
        absent.forEach { reportedAbsentSince.getOrPut(it) { now } }
        val expired = reportedAbsentSince.filterValues { now - it >= REPORTED_ABSENCE_GRACE }.keys.toSet()
        if (expired.isEmpty()) return
        try {
            progress.retainReported(stored + trackedIds - expired)
            reportedAbsentSince.keys.removeAll(expired)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            emit(LifecycleEvent.ProgressStoreFailed("retainReported", e.redactedSummary()))
        }
    }

    /** When each deal with a stored reported row was first seen missing from the active tracking, by this instance. */
    private val reportedAbsentSince = mutableMapOf<DealId, Instant>()

    /**
     * The deal each directive served to this instance was for, as far as this instance has seen it. The stored handled
     * set keeps only ids, so this is how a handled directive is tied to a deal. Bounded by [pruneHandledDirectives]
     * and in memory: after a restart an id this instance has not been served again is not tied to any deal.
     */
    private val directiveDeals = mutableMapOf<DirectiveId, DealId?>()

    /**
     * What the first heartbeat after load found, kept until it has been used: the stored handled ids no heartbeat had
     * served yet, which are the ones [directiveDeals] cannot tie to a deal, and when that heartbeat ran. Null before
     * that heartbeat and again once those ids are settled.
     */
    private var restartLeftovers: RestartLeftovers? = null
    private var restartLeftoversTaken = false

    /** The longest directive lease served to this instance, and never shorter than [LoopConfig.leaseTtl]. */
    private var longestLeaseTtl: Duration = config.leaseTtl

    /** When the window began: on the [leaseClock] when the loop has one ([since]), else on the wall clock ([sinceWall]). */
    private class RestartLeftovers(val since: Duration?, val sinceWall: Instant, val ids: MutableSet<DirectiveId>)

    /**
     * Drops the handled directive ids that nothing needs to single-flight any more, once per heartbeat cycle, after
     * [executeDirectives]. Dropped: an id this instance has tied to a deal ([directiveDeals]) that is no longer
     * tracked and that this heartbeat does not lease (the backend re-serves a lease until it is acknowledged); and
     * the ids stored before a restart that no heartbeat has served since, once [RESTART_SETTLE_LEASE_TTLS] directive
     * lease TTLs have passed since this instance's first heartbeat. The TTL is the longest lease served to this
     * instance, and at least [LoopConfig.leaseTtl]. Until then such an id is kept: an unanswered directive is leased
     * again within one TTL, and dropping it earlier would plan it again. An acknowledged one is held by the backend,
     * not leased again, while its report settles (up to 10 minutes); one served after the window is planned again, and
     * the write claim keeps that from a second create. The window is held in memory by each instance, so it ends only
     * in an instance that lives that long. It is measured on the [leaseClock] when the loop has one; without one it is
     * measured on the wall clock, which a forward jump ends early.
     */
    private suspend fun pruneHandledDirectives(heartbeat: HeartbeatResponse) {
        val trackedIds = heartbeat.activeTracking.mapTo(HashSet()) { it.dealId }
        heartbeat.directives.forEach { directiveDeals[it.directiveId] = it.dealId }
        heartbeat.directives.forEach { d -> d.leaseTtl?.let { if (it > longestLeaseTtl) longestLeaseTtl = it } }
        val leased = heartbeat.directives.mapTo(HashSet()) { it.directiveId }
        val gone = directiveDeals.filter { (id, deal) -> id !in leased && (deal == null || deal !in trackedIds) }.keys.toMutableSet()
        directiveDeals.keys.removeAll(gone)
        val stored = runCatchingUnlessCancelled { progress.loadHandledDirectives() }.getOrNull()
        val elapsed = leaseClock?.elapsed()
        val now = clock.now()
        if (!restartLeftoversTaken && stored != null) {
            restartLeftoversTaken = true
            restartLeftovers = RestartLeftovers(elapsed, now, (stored - directiveDeals.keys - gone - leased).toMutableSet())
        }
        restartLeftovers?.let { left ->
            left.ids.removeAll(directiveDeals.keys)
            left.ids.removeAll(leased)
            val passed = if (elapsed != null && left.since != null) elapsed - left.since else now - left.sinceWall
            if (passed >= longestLeaseTtl * RESTART_SETTLE_LEASE_TTLS) {
                gone += left.ids
                restartLeftovers = null
            }
        }
        if (gone.isEmpty() || stored == null) return
        runCatchingUnlessCancelled { progress.retainHandledDirectives(progress.loadHandledDirectives() - gone) }
            .onFailure { emit(LifecycleEvent.ProgressStoreFailed("retainHandledDirectives", it.redactedSummary())) }
    }

    /** Watch the tracked deals, report changed raw codes, and submit decisive proofs. Returns (reports, proofs). */
    private suspend fun watchAndReport(tracking: List<TrackedDeal>, credential: SteamCredential): Pair<Int, Int> {
        // Bytes for a deal no longer tracked are never sent again: they would keep its manual update past the permit.
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        dropUndeliveredProofs { _, dealId -> dealId !in trackedIds }
        // A request is held only while its deal is tracked: the scheduler drops it then, and nothing is left to wait for.
        // Told in the same pass: no request of a deal that left tracking stays in the scheduler, and none proves for nobody.
        withdrawRequestsOf(pendingProofs.values.mapNotNullTo(LinkedHashSet()) { it.dealId.takeIf { id -> id !in trackedIds } })
        if (tracking.isEmpty()) return 0 to 0
        var proofsSubmitted = 0
        // Whether this pass has already spent a proof. The deadline bounds the CHAIN, so it cannot refuse the
        // first one — a cycle that woke milliseconds before the heartbeat was due would otherwise arrive here
        // already over budget and mint nothing at all. See [ProofMintPolicy.decide].
        var mintedThisCycle = false
        // The cycle's proving budget: stop minting once the next heartbeat is due.
        //
        // Proofs are minted one at a time, inline, under `cycleMutex` — so N due proofs serialize into
        // N × the prover's own timeout of held mutex, and the heartbeat cannot run for any of it. Measured on
        // dev: six `proofRequired` deals and a prover that wedged on every attempt held one cycle for ~16 min,
        // and the loop went 412 s between heartbeats against a 90 s advertised cadence. Presence lapsed, the
        // FE told the seller their extension was offline, and the deals it was about could not progress.
        //
        // The deadline is the heartbeat's own due time because that is the thing being starved. It is always
        // in the future here: a HEARTBEAT cycle just advanced it, and a WATCH_ONLY cycle only exists because
        // it has not arrived yet. So the FIRST proof of a cycle is never blocked — this bounds the chain, not
        // the individual proof. A single proof that outlives the whole cadence is the host's timeout to cap
        // (`notaryProofTimeoutMs` on web); nothing here can preempt a suspend that is already running.
        //
        // Null (no heartbeat yet) means no deadline to protect, so the pre-existing behaviour stands.
        val proofDeadline = nextHeartbeatAt
        // DMA-280's freshness demands, resolved FIRST and deliberately above everything below.
        //
        // A demand needs neither the dedup baseline nor a Steam observation — the backend names the trade and
        // the proven read is what discovers the code — so it must not be lost to a store blip on a read it
        // never uses, and it must not sit behind the empty-plan return, which is *precisely* the state a
        // demand exists in. It runs before the transition intents for the same reason: a mark is a payout on a
        // ~2-minute clock, while a transition's report is re-detected next cycle.
        // Taken BEFORE the journal loads, like [pendingAtLoad] on the intent path: a verdict that lands after the read
        // clears its slot from `pendingProofs`, but the snapshot below still predates it.
        val demandedAtLoad = pendingProofs.keys.toSet()
        val freshProgress = loadFreshProofProgress(tracking)
        val freshness = ProofFreshness.due(tracking, freshProgress)
        // Read only when something is actually going to mint — see the note at the intent-path read below for
        // why that gate exists. Loaded here when a demand is due, topped up there when only intents are.
        val onlineBudgets: MutableMap<DealId, Int> =
            if (freshness.demands.isEmpty()) mutableMapOf() else loadOnlineBudgets(tracking)
        for (dealId in freshness.unbindable) {
            // A mark naming no trade cannot be served by anyone. It is also invisible everywhere else — the
            // deal reports nothing and the backend's own view is "asked, unanswered" — so it is said here.
            emit(LifecycleEvent.ProofSuppressed(dealId.value, FreshProofDemand.AXIS.wireName, ProofFreshness.UNBINDABLE))
        }
        for (demand in freshness.demands) {
            // Its proof is with the scheduler: nothing to ask again, and nothing new to say.
            if (demand in pendingProofs || demand in demandedAtLoad) continue
            emit(LifecycleEvent.FreshProofDemanded(demand.dealId.value, demand.tradeId.value, demand.proveAfter.toString()))
            val now = clock.now()
            val standing = freshProgress[demand.dealId]
            // Bytes made for this mark and not delivered go again before any gate: no notary session, nothing to spend.
            val resend = undeliveredProof(demand, now)
            if (resend == null) {
                val verdict =
                    ProofMintPolicy.decideFreshness(
                        standing,
                        now,
                        proverAvailable,
                        notaryThrottle.parkedUntil(now),
                        mintedThisCycle,
                        proofDeadline,
                        proofsDeferred,
                        proofsOutOfBudget,
                    )
                if (verdict is ProofMintVerdict.Skip) {
                    emitProofSkip(demand.dealId, FreshProofDemand.AXIS.wireName, verdict)
                    continue
                }
                // Off the cycle nothing here waits for a proof, so none spends the cycle's proving budget.
                if (proofScheduler == null) mintedThisCycle = true
            }
            // The wire's trade id and nothing else: no `steamOfferId` (the history read's template fills only
            // `{tradeId}` and the token) and no fallback to a local correlation, which can match a *different*
            // trade of the same asset after a rollback — the scenario the mark exists for.
            val binding = ProvenReadBinding(
                dealId = demand.dealId,
                tradeId = demand.tradeId,
                minOnlineBudget = onlineBudgets[demand.dealId],
            )
            if (proofScheduler != null) {
                requestProof(
                    slot = demand,
                    kind = ProofRequestKind.HoldExpiry,
                    deadline = tracking.firstOrNull { it.dealId == demand.dealId }?.deadline,
                    offerId = tracking.firstOrNull { it.dealId == demand.dealId }?.steamOfferId,
                    binding = binding,
                    source = FreshProofDemand.AXIS,
                    credential = credential,
                    onlineBudgets = onlineBudgets,
                    resend = resend,
                    demanded = true,
                ) { result -> settleDemand(demand, standing, result) }
                continue
            }
            val result =
                mintAndSubmit(binding, FreshProofDemand.AXIS, credential, now, onlineBudgets, demand, resend, demanded = true) ?: continue
            if (result.verified) proofsSubmitted++
            settleDemand(demand, standing, result)
        }
        // The dedup baseline is loaded ONCE for the whole pass and threaded into [observeTracked], which needs
        // the same snapshot to decide whether a rollback still lacks attribution. It used to be read twice
        // with *opposite* failure policies — fail-open there, fail-fast here — so one flaky store read either
        // silently re-armed attribution or unwound the entire cycle after the Steam reads had already run,
        // leaving no artifact anywhere. Now: one guarded read, and a failure skips the pass out loud.
        val reportedBaseline = runCatching { progress.loadReported() }.getOrElse {
            emit(LifecycleEvent.ProgressStoreFailed("loadReported", it.redactedSummary()))
            // Whatever the demand half above already submitted survives: it never used this read.
            return 0 to proofsSubmitted
        }.let { startOverForNewOffers(tracking, it) }
        // Fold in what the BACKEND already holds before deciding what changed. [reportedBaseline] is this
        // device's own record, so a fresh install or a second device would otherwise re-detect — and re-prove —
        // transitions the backend closed long ago. Merged in memory only, never persisted: the heartbeat
        // re-supplies it every cycle, and writing backend-derived state into our own ledger would blur which
        // of the two we are looking at when one of them is wrong. Hence two names that stay distinct for the
        // rest of the pass — everything that *decides* reads the seeded map, and the one thing that *persists*
        // reads the earned one.
        val seededBaseline = BaselineSeed.merge(tracking, reportedBaseline)
        val attributionRetriable = mutableSetOf<DealId>()
        val uncorrelated = mutableSetOf<DealId>()
        val observed = observeTracked(tracking, credential, seededBaseline, attributionRetriable, uncorrelated)
        observedCodes.keys.retainAll(tracking.mapTo(HashSet()) { it.dealId })
        observed.forEach { (id, trade) -> (trade.historyStatus ?: trade.offerState)?.let { observedCodes[id] = it } }
        // Steam now shows another code on the axis: that transition is past and its bytes go. An axis not read keeps them.
        dropUndeliveredProofs { slot, _ ->
            slot is ProofIntent &&
                observed[slot.dealId]?.let { if (slot.source == TradeStatusSource.HISTORY) it.historyStatus else it.offerState }
                    ?.let { it != slot.steamStatusCode } == true
        }
        // Keep the expedited window open while any watched deal is still in a transient (state-9) offer
        // state. Must run before the empty-plan return: a persisting state 9 is deduped to no report, but
        // we still want to keep fast-polling for the imminent confirmation.
        if (ExpeditedTransitions.anyExpedited(observed.values)) armExpedited()
        val plan: ReportPlan = TrackerTick.reduce(clock.now(), tracking, observed, seededBaseline)
        // The cycle's verdict, emitted BEFORE the empty-plan return: a watch pass that reports nothing must
        // still say why. Without this, "every code matched the baseline" and "we never managed to see the
        // axis at all" were the same silent cycle — which is exactly how an unreported rollback hid.
        emit(
            LifecycleEvent.WatchSummary(
                watched = tracking.size,
                observed = observed.size,
                historyObserved = observed.values.count { it.historyStatus != null },
                uncorrelated = uncorrelated.size,
                planned = plan.reports.size,
                suppressed = plan.suppressed,
                demanded = freshness.demands.size,
            ),
        )
        // Whatever the demand half submitted survives this return too: the change detector having nothing to
        // say is the NORMAL state of a cycle that answered a mark.
        if (plan.isEmpty) return 0 to proofsSubmitted

        // Which transitions are now corroborated. Drives the report gate below, so it must be the
        // intent itself and not a (deal, axis) pair: a later decisive code on the same axis is a
        // different transition and must not inherit this one's verdict.
        val proofVerified = mutableSetOf<ProofIntent>()
        val proofFailed = mutableSetOf<Pair<DealId, TradeStatusSource>>()
        // Which transitions will get NO verdict this cycle, so their report goes out unproven instead of
        // waiting for one. Kept apart from `proofFailed` because they answer different questions: that set
        // is about not advancing a baseline, this one is about whether the backend hears anything at all.
        val proofUnprovable = mutableSetOf<ProofIntent>()
        // Taken BEFORE the journal loads: a verdict that lands after them clears its slot from `pendingProofs`, but the
        // snapshots below still say "not accepted", so the check must also see the slot as it was when they were read.
        val pendingAtLoad = pendingProofs.keys.toSet()
        // The buyer's refused transitions, a subset of `proofUnprovable`: their report goes once unproven, and DMarket
        // taking it settles them (the seller's proof was there first), unlike any other unproven report.
        val buyerRefused = mutableSetOf<ProofIntent>()
        val acceptedProofs = loadAcceptedProofs(tracking)
        val refusedProofs = loadRefusedProofs(tracking)
        val claimSpent = loadUnprovenClaims(tracking)
        // What earlier refusals taught about each deal's online-decryption budget.
        //
        // Read only when there is a proof to spend it on, unlike the ledger above — that read is unconditional
        // because its stale-row prune rides it, and this one prunes on its own line below. For a wake whose
        // deals the backend has not flagged `proof_required`, `proofIntents` is empty and no mark is stamped,
        // so an unconditional read would be a storage round-trip that nothing would ever consult.
        //
        // Topped up rather than assigned: the demand half above may already have loaded it, and the two mint
        // loops must share one map. `learnOnlineBudget` writes into it as it goes, because two axes of one
        // deal can both fail in a single pass and a lesson written against a pass-start snapshot would not see
        // what the first one just stored — costing a redundant identical write.
        if (plan.proofIntents.isNotEmpty() && freshness.demands.isEmpty()) onlineBudgets.putAll(loadOnlineBudgets(tracking))
        // A demand on the same (deal, axis) proves the SAME read — `GetTradeStatus?tradeid=…` — and
        // `SubmitProofRequestDto` is only `{dealId, proofPayload}`, so the two submissions are byte-equivalent
        // and the backend cannot tell them apart: two ~30 MB MPC sessions for one fact. Reachable whenever a
        // history transition is still live through a protection hold, which is exactly when a mark is stamped.
        //
        // Deliberately NOT cross-corroborated into `proofVerified`: if Steam now says 12 the demand's proof
        // attests 12, and letting that release a report of 3 is the money bug in reverse. The report simply
        // waits one cycle, by which point either the mark is satisfied or a real change is detected.
        val demandedAxes = freshness.demands.mapTo(HashSet()) { it.dealId to FreshProofDemand.AXIS }
        // The archive is the device's copy, never a reason to fail the pass.
        if (plan.proofIntents.isNotEmpty()) runCatching { proofArchive.prune(clock.now()) }
        for (intent in plan.proofIntents) {
            if ((intent.dealId to intent.source) in demandedAxes) {
                emit(LifecycleEvent.ProofSuppressed(intent.dealId.value, intent.source.wireName, SUPERSEDED_BY_DEMAND))
                // No verdict for THIS transition this cycle — the demand proves the same read but attests
                // whatever Steam says now, which may be a different code. So the report goes out unproven
                // rather than waiting: if the demand's proof happens to satisfy this transition too, the
                // next cycle sends it again, proven, and that path outranks the spent claim.
                proofUnprovable += intent
                continue
            }
            // Its proof is with the scheduler: the report waits for the verdict, and nothing is asked twice (P4). Once an
            // attempt at that proof has failed, though, no verdict is coming soon: the report goes out unproven, once (the
            // spent claim holds it after that), as a failed proof's report does on the inline path, and a proof that
            // verifies later still sends it again, proven.
            if (intent in pendingProofs || intent in pendingAtLoad) {
                if (pendingProofs[intent]?.attemptFailed == true) proofUnprovable += intent
                continue
            }
            // Its last request ended with no proof (a failure retrying cannot mend, a pool that is closed or cannot
            // start the prover): asked again below, and its report does not wait for that one either.
            if (failedProofRequests.remove(intent)) proofUnprovable += intent
            // Whether this proof is spent at all is [ProofMintPolicy]'s call, not this loop's: four reasons it
            // might not be, in one ordered decision. The ordering is the part that has to be somewhere it can
            // be tested — a spending gate evaluated before a settled backend answer withholds a report for an
            // unrelated reason, which is exactly what shipped once.
            //
            // The park is read per intent rather than once per pass on purpose: a failure inside this very loop
            // arms it, and the deals behind that failure should then be given up rather than each spending
            // their own ~30 MB to prove the same prover is still broken. That is the shape of the dev incident
            // — six tracked deals, every attempt wedged.
            val now = clock.now()
            // Bytes made for this transition and not delivered go again before any gate (DMA-1016): sending them is no
            // notary session, so none of the gates that ration one applies. They exist only while no verdict came, so
            // neither the refusal latch nor an acceptance can stand against them.
            val resend = undeliveredProof(intent, now)
            val role = DealRoleBinding.roleOf(tracking, intent.dealId)
            val verdict = if (resend != null) {
                null
            } else {
                ProofMintPolicy.decide(
                    intent = intent,
                    now = now,
                    refused = proofRejected + refusedProofs,
                    accepted = acceptedProofs,
                    acceptedTtlMs = config.tunables.notary.acceptedProofTtlMs,
                    proverAvailable = proverAvailable,
                    proverParkedUntil = notaryThrottle.parkedUntil(now),
                    mintedThisCycle = mintedThisCycle,
                    cycleDeadline = proofDeadline,
                    networkDeferred = proofsDeferred,
                    wakeBudget = proofsOutOfBudget,
                )
            }
            if (verdict is ProofMintVerdict.Skip) {
                // An ALREADY_ACCEPTED skip still counts as verified, so the report it corroborates goes out.
                // Read off the reason rather than re-derived here, so the two cannot disagree.
                if (verdict.reason.corroborated) proofVerified += intent
                // …and a skip that submitted nothing means no verdict is coming for this transition, so its
                // report goes out unproven instead of waiting for one that will never arrive. Also read off
                // the reason, for the same reason: the gate and the decision share one source.
                if (verdict.reason.unprovable) proofUnprovable += intent
                if (verdict.reason == ProofSkipReason.ALREADY_REFUSED && role == DealRole.BUYER) {
                    proofUnprovable += intent
                    buyerRefused += intent
                }
                emitProofSkip(intent.dealId, intent.source.wireName, verdict)
                continue
            }
            val deal = tracking.firstOrNull { it.dealId == intent.dealId }
            val binding = ProvenReadBinding(
                dealId = intent.dealId,
                steamOfferId = deal?.steamOfferId,
                // The history axis's proven read addresses a single trade by this id, so a history proof cannot
                // be built without it. Absent means Steam has not set it yet (the offer is pre-acceptance),
                // which is also a state that has no history row to prove — the mapper's `requireNotNull` turns
                // any residual case into a loud ProofFailed rather than a malformed read.
                tradeId = observed[intent.dealId]?.tradeId,
                minOnlineBudget = onlineBudgets[intent.dealId],
            )
            // Marked before the outcome is known: a FAILED attempt spends the same wall clock and the same MPC
            // session as a successful one, and the budget is about what the cycle can still afford.
            if (resend == null && proofScheduler == null) mintedThisCycle = true
            if (proofScheduler != null) {
                requestProof(
                    slot = intent,
                    kind = ProofRequestKind.Status,
                    deadline = deal?.deadline,
                    offerId = deal?.steamOfferId,
                    binding = binding,
                    source = intent.source,
                    credential = credential,
                    onlineBudgets = onlineBudgets,
                    resend = resend,
                    demanded = false,
                    archive = intent,
                ) { result -> settleIntent(intent, result) }
                continue
            }
            // Null means the backend never saw the proof — generation or delivery failed, and the attempt has
            // already had its say (ProofFailed, the breaker fold, any budget lesson). Retry next tick: undelivered
            // bytes are sent again, a failed prove runs again.
            val result = mintAndSubmit(binding, intent.source, credential, now, onlineBudgets, intent, resend, archive = intent) ?: run {
                proofFailed += intent.dealId to intent.source
                // The backend never saw it, so it will never rule on it — same standing as a skip that
                // submitted nothing. Report the transition unproven and keep retrying the proof.
                proofUnprovable += intent
                continue
            }
            // Delivered but verified=false is terminal — the backend has ruled on these bytes; resubmitting
            // the identical proof can't change the verdict, so latch it off. (Resent bytes that had landed the first
            // time come back verified from [mintAndSubmit], so only a resend the deal still waits on is refused here.) Either way it is emitted, because
            // "rejected once, forever" is the outcome least visible from the counters: it moves neither
            // proofsSubmitted nor the retry path.
            if (result.verified) {
                proofsSubmitted++
                proofVerified += intent
            } else if (role == DealRole.BUYER) {
                // The buyer's refusal: latched like any (in [settleIntent]), but its report is not held. The seller's tracker
                // may have proven the transition first, and p2p then refuses the second proof (the deal moved on) but takes
                // the report of a proven transition; else the report goes once unproven, like the late proof of a return from
                // Steam. A refusal that comes back through the proof scheduler is settled the same way on the next cycle, as
                // an ALREADY_REFUSED skip.
                proofUnprovable += intent
                buyerRefused += intent
            }
            settleIntent(intent, result)
        }

        // PROOFS FIRST, then the reports they corroborate.
        //
        // The backend refuses a `proofRequired` deal's report with `P2P_PROOF_REQUIRED` until the proof for
        // that exact transition has verified, so reporting first bought one guaranteed-refused POST per cycle
        // per deal — and printed the refusal ABOVE the proof that would have satisfied it, which is a large
        // part of why this path read as a client defect for three rounds of debugging.
        //
        // Gated per (deal, axis, code), by VALUE: [ProofIntent] and [TradeStatusReport] carry exactly those
        // three fields, so a report finds its intent without any positional pairing (the same discipline the
        // acknowledgement matching below exists for). A report with NO intent — `proofRequired` false, or a
        // non-decisive code — is untouched and still goes out unconditionally: there is no proof for it to
        // wait for, and gating it would mean a broken prover stopped the backend learning anything at all.
        // **The gate withholds on "a verdict is coming", not on "the code is decisive"**, and the order of
        // these three tests is the whole rule:
        //
        //  1. no proof was due, or one has verified          -> send (unchanged);
        //  2. no verdict will EVER arrive (nothing submitted) -> send unproven, ONCE per transition;
        //  3. otherwise                                       -> withhold, awaiting the verdict.
        //
        // Withholding used to be everything but (1), which withheld indefinitely: a refused report never
        // enters the dedup baseline, so the transition is re-detected forever and the report never leaves.
        // On a host that cannot prove, a closure the backend would have refused — and acted on — became a
        // closure it never heard about, and the deal drifted to its 18-hour deadline instead.
        //
        // (1) is tested BEFORE the spent claim, which is the seam that would fail silently: a transition
        // claimed unproven while the prover was down must still report once the proof finally verifies.
        val dueProofs = plan.proofIntents.toSet()
        val claimable = mutableSetOf<ProofIntent>()
        val (sendable, withheld) = plan.reports.partition { report ->
            val intent = ProofIntent(report.dealId, report.source, report.steamStatusCode)
            when {
                intent !in dueProofs || intent in proofVerified -> true
                intent !in proofUnprovable -> false
                intent in claimSpent -> false
                else -> claimable.add(intent)
            }
        }
        // A withheld report sends nothing, so it has to SAY so. Silence would make it indistinguishable from
        // a cycle that observed nothing — the exact failure mode every other event on this path exists to
        // break, and the one that cost a live debugging session when the proof latch skipped in silence.
        for (report in withheld) {
            val intent = ProofIntent(report.dealId, report.source, report.steamStatusCode)
            emit(
                LifecycleEvent.TradeStatusReportDeferred(
                    report.dealId.value,
                    report.source.wireName,
                    report.steamStatusCode,
                    // The two reasons are opposite situations that would otherwise read alike: waiting for a
                    // verdict, versus having given up on one and already said so.
                    if (intent in claimSpent) REPORT_CLAIM_SPENT else REPORT_AWAITS_PROOF,
                ),
            )
        }

        // Pair each report with ITS result — never positionally. A batch carries both axes of the same deal
        // and the response may be short, reordered or collapsed, so a zip could mark one axis accepted off
        // another's acknowledgement; an accepted code enters the dedup baseline and is never re-sent again.
        // Matched-or-not-accepted, and every non-acceptance is emitted (a rejected report was previously
        // filtered out in silence, and a thrown batch vanished entirely).
        var accepted = emptyList<TradeStatusReport>()
        if (sendable.isNotEmpty()) {
            // Whether the batch was DELIVERED, which is a different question from whether any row in it was
            // accepted — and the difference is load-bearing for the unproven claims below. On a transport
            // failure the fold synthesizes non-accepted acks that are shape-identical to a backend rejection,
            // so reading "not accepted" as "delivered" would spend a claim on a report the backend never saw,
            // and that transition would then stay silent for good.
            //
            // A batch split by a body-size cap can be delivered in part: then only its leading reports were
            // heard, and only those count as delivered.
            var delivered = sendable
            val acks = runCatching { marketplace.reportTradeStatus(sendable) }.fold(
                onSuccess = { ReportAcknowledgement.match(sendable, it) },
                onFailure = { failure ->
                    val partial = failure as? TradeStatusBatchInterruptedException
                    delivered = sendable.take(partial?.deliveredCount ?: 0)
                    // The unheard rest is explained by what stopped the batch, not by the wrapper.
                    emitIfRateLimited(partial?.cause ?: failure)
                    val reason = (partial?.cause ?: failure).redactedSummary()
                    val answered = partial?.let { ReportAcknowledgement.match(delivered, it.results) }.orEmpty()
                    answered + sendable.drop(delivered.size).map { ReportAck(it, accepted = false, reason = reason) }
                },
            )
            accepted = acks.filter { it.accepted }.map { it.report }
            // Spend each unproven claim only once its report actually reached the backend. Written before the
            // event is emitted, so a worker that dies between the two has recorded the claim rather than
            // announced one it did not keep.
            val heardIntents = delivered.mapTo(HashSet()) { ProofIntent(it.dealId, it.source, it.steamStatusCode) }
            for (intent in claimable) {
                if (intent !in heardIntents) continue
                runCatching { unprovenClaims.claim(intent) }
                emit(LifecycleEvent.TradeStatusClaimedUnproven(intent.dealId.value, intent.source.wireName, intent.steamStatusCode))
            }
            for (ack in acks) {
                val report = ack.report
                if (ack.accepted) {
                    emit(LifecycleEvent.TradeStatusReported(report.dealId.value, report.source.wireName, report.steamStatusCode))
                } else {
                    emit(
                        LifecycleEvent.TradeStatusReportFailed(
                            report.dealId.value,
                            report.source.wireName,
                            report.steamStatusCode,
                            // Either our own summary (already scrubbed) or the backend's rejection string,
                            // which is scrubbed + capped here — it is unbounded and not ours to vouch for.
                            ack.reason.redactedRemoteText(),
                        ),
                    )
                }
            }
        }

        // A rollback we reported without an initiator is not finished: the backend reads a missing actor as
        // "undecided" and parks the deal. Steam signs out whoever reversed the trade, so the attribution
        // read usually fails on exactly the tick 12 first appears — persisting the baseline now would dedup
        // the code away and the deal would park permanently, with no back-fill path. Withhold it instead
        // (same mechanism as a failed proof) so the 12 is re-detected until attribution resolves.
        //
        // Only for deals where attribution is actually RETRIABLE. When Steam gave us no correlation inputs
        // at all, no number of retries can resolve an actor, and withholding would re-report that rollback
        // on every tick forever — so those are reported once, as undecided, and deduped normally.
        val attributionPending = plan.reports
            .filter { it.source == TradeStatusSource.HISTORY && it.dealId in attributionRetriable }
            .map { it.dealId to it.source }
            .toSet()

        // Persist the dedup baseline only for codes the backend accepted AND whose decisive proof (if
        // one was due) was submitted — anything else must be re-detected and retried next tick.
        //
        // Against the EARNED baseline, not the seeded one: what we persist is this device's own record of
        // accepted reports, and a seeded offer code is the backend's claim, not ours. Passing the merged map
        // would write that claim into our ledger the first time some *other* axis of the same deal was
        // accepted — quietly making a value we chose not to trust indistinguishable from one we earned.
        // An UNPROVEN report is excluded too, and for the same reason as a failed proof: the transition still
        // owes its proof. Advancing the baseline on the strength of a report the backend merely *accepted*
        // would close the transition for good — no further intent would ever be planned for it — and the
        // acceptance says only that the closure was heard, not that it was corroborated or acted on. So the
        // code stays re-detectable, the proof keeps being attempted, and it is the CLAIM (not the baseline)
        // that stops the report itself from repeating.
        val stillOpen = proofUnprovable - buyerRefused
        val unprovenReported = plan.reports
            .filter { ProofIntent(it.dealId, it.source, it.steamStatusCode) in stillOpen }
            .mapTo(HashSet()) { it.dealId to it.source }
        persistReported(
            accepted.filterNot {
                (it.dealId to it.source) in proofFailed ||
                    (it.dealId to it.source) in attributionPending ||
                    (it.dealId to it.source) in unprovenReported
            },
            reportedBaseline,
        )
        // An accepted report is the end of that transition: its code is now in the dedup baseline, so no
        // further intent will be planned for it and the stored verdict has nothing left to corroborate.
        // Pruned here rather than left to expire so the ledger tracks live work only.
        val acceptedIntents = accepted.map { ProofIntent(it.dealId, it.source, it.steamStatusCode) }.toSet()
        clearAcceptedProofs(acceptedIntents)
        // An unproven report leaves the transition open (no baseline), so its refusal stands; a buyer's settled one does not.
        // A 12 still waiting on its attribution is reported again, so a new process must still see its refusal.
        clearRefusedProofs((acceptedIntents - stillOpen).filterNotTo(HashSet()) { (it.dealId to it.source) in attributionPending })
        // The unproven claims are released on the same event, MINUS the ones that were just claimed: those
        // transitions are still open by the paragraph above, so releasing their claim would re-send the same
        // unproven report on the next cycle, and every cycle after it. A claim is released when the
        // transition genuinely settles — its report accepted with a proof behind it.
        val settled = acceptedIntents.filterNotTo(HashSet()) { it in stillOpen }
        if (settled.isNotEmpty()) runCatching { unprovenClaims.release(settled) }
        return accepted.size to proofsSubmitted
    }

    /** A skipped proof: [LifecycleEvent.ProofDeferred] when the network gate held it, [LifecycleEvent.ProofSuppressed] otherwise. */
    private suspend fun emitProofSkip(dealId: DealId, source: String, verdict: ProofMintVerdict.Skip) {
        if (verdict.reason == ProofSkipReason.NETWORK_DEFERRED) {
            emit(LifecycleEvent.ProofDeferred(dealId.value, source))
        } else {
            emit(
                LifecycleEvent.ProofSuppressed(dealId.value, source, verdict.reason.message, retryAfterSeconds = verdict.retryAfterSeconds),
            )
        }
    }

    /** Tells the host about a 429 among [failure]'s kinds; the caller's own handling is unchanged. */
    private suspend fun emitIfRateLimited(failure: Throwable) {
        when {
            failure is RateLimitedException -> emit(LifecycleEvent.RateLimited("marketplace", failure.retryAfterSeconds))
            failure is SteamRateLimitedException -> emit(LifecycleEvent.RateLimited("steam", failure.retryAfterSeconds))
            failure is HttpStatusException && failure.statusCode == HTTP_TOO_MANY_REQUESTS ->
                emit(LifecycleEvent.RateLimited("steam", failure.retryAfterSeconds))
        }
    }

    /**
     * Mint one proof for [binding] on [source] and submit it, returning the backend's [ProofResult] — or
     * `null` when the backend never saw it, in which case the attempt has already had its say.
     *
     * **Shared by both proof axes because everything in here is a property of the PROVER, not of what is
     * being proved:** the `countedFailureMinMs` exclusion, the two `CancellationException` carve-outs, the
     * breaker fold and the online-budget lesson. Each of those was arrived at from a specific incident, and a
     * second hand-maintained copy for the freshness axis is exactly how this codebase's other duplicated
     * vocabularies (`LIFECYCLE_PROBLEMS`, the curated block union) came to disagree with the thing they
     * mirrored.
     *
     * **What it deliberately does NOT do is the verdict bookkeeping or the `ProofSubmitted` emit.** Both are
     * per-axis: a transition keys a persisted acceptance ledger and an in-memory refusal latch on its
     * [ProofIntent], a demand advances its own persisted ladder, and their events differ. Keeping the emit at
     * the call site also preserves this file's ordering rule — the state a host might read is set *before* the
     * event that announces it — which an emit from in here would silently invert.
     *
     * [now] is the caller's pre-attempt clock reading, and it is used only for the success fold. The failure
     * fold re-reads the clock on purpose: it has to *measure* the attempt, and [now] predates it.
     *
     * A 4xx refusal of the submission is the backend's verdict, not a delivery failure: see [submitForVerdict].
     *
     * **A proof made but not delivered** (DMA-1016, §6.3) is kept under [slot], what it attests, for the hour p2p
     * still takes it; the caller passes it back as [resend] and it goes again, the same bytes, with no notary session.
     * A resend answered `verified: false` is read off its text, then the deal ([ResentProof]): bytes that had landed come
     * back verified.
     */
    private suspend fun mintAndSubmit(
        binding: ProvenReadBinding,
        source: TradeStatusSource,
        credential: SteamCredential,
        now: Instant,
        onlineBudgets: MutableMap<DealId, Int>,
        slot: Any,
        resend: UndeliveredProof? = null,
        demanded: Boolean = false,
        archive: ProofIntent? = null,
    ): ProofResult? {
        val attemptStartedAt = clock.now()
        val proof = resend?.proof ?: prove(binding, source, credential, now, onlineBudgets, demanded) { attemptStartedAt } ?: return null
        return deliver(proof, binding.dealId, source, now, slot, resend, attemptStartedAt, demanded, archive)
    }

    /**
     * Sends [proof] and returns the backend's [ProofResult], or `null` when it never reached it (the bytes are kept under
     * [slot] for a resend). The second half of [mintAndSubmit], and what a finished off-cycle proof is delivered with.
     * [attemptStartedAt] is when the proof's making began, [resend] the kept bytes when this is a resend.
     */
    private suspend fun deliver(
        proof: ProofSubmission,
        dealId: DealId,
        source: TradeStatusSource,
        now: Instant,
        slot: Any,
        resend: UndeliveredProof?,
        attemptStartedAt: Instant,
        demanded: Boolean,
        archive: ProofIntent?,
    ): ProofResult? {
        // The whole ProofResult, not just its Boolean: the backend's `reason` is the only text that says WHY a
        // proof was refused, and projecting it away here is what made `"empty proof_payload"` — the backend
        // naming the exact defect — invisible to every consumer of the event stream.
        val outcome = runCatching { submitForVerdict(proof) }
        val result = outcome.getOrElse { failure ->
            // No verdict (a 5xx, a 408, the network, a 429, a cancelled cycle): p2p takes the same bytes again within the
            // attestation's hour (§6.3), so they are kept, from before the first prove started, and not proved again.
            // Stored before anything suspends: a cancelled cycle throws at its next suspension.
            undeliveredProofs = undeliveredProofs + (slot to UndeliveredProof(proof, resend?.provedFrom ?: attemptStartedAt))
            // The prover did its part: a delivery failure must not park it, nor stand in for a notary failure.
            if (resend == null && failure !is CancellationException) notaryThrottle.onResult(generated = true, now = now)
            // DMarket's 429 on `/notary` is said as the rate limit it is, so a manual update shows the wait.
            if (failure is RateLimitedException) {
                emitIfRateLimited(failure)
            } else if (failure !is CancellationException) {
                emit(
                    LifecycleEvent.ProofFailed(
                        dealId.value,
                        source.wireName,
                        failure.redactedSummary(),
                        demanded,
                        undelivered = true,
                    ),
                )
            }
            return null
        }
        undeliveredProofs = undeliveredProofs - slot
        // Sent, whatever the verdict: the device keeps its copy of an end-of-deal proof (D2). [now] is the cycle that
        // read the final status and proved it, which is when the retention starts.
        if (archive != null && ProofArchiveStore.endsDeal(archive.source, archive.steamStatusCode)) {
            runCatching { proofArchive.keep(archive.dealId, archive.source, archive.steamStatusCode, proof.proofPayload, now) }
        }
        // The prover produced a proof and it reached the backend — whatever the verdict, this prover works, so
        // the failure ladder clears. Deliberately not keyed on `verified`: a backend that starts refusing
        // proofs must not park the client's ability to make them. A resend ran no prover and says nothing of it.
        if (resend == null) notaryThrottle.onResult(generated = true, now = now)
        // Bytes p2p already accepted are refused when they come again, with no code: the deal says which it was.
        if (resend != null && !result.verified && resentProofLanded(dealId, result.reason)) return result.copy(verified = true)
        return result
    }

    /** The verdict bookkeeping of a transition's proof once the backend has ruled on it, then the event that says so. */
    private suspend fun settleIntent(intent: ProofIntent, result: ProofResult) {
        if (result.verified) {
            // Remember the verdict so a report the backend refuses anyway does not buy another MPC
            // session on the next wake. Persisted, because an MV3 worker respawns between most cycles.
            recordAcceptedProof(intent)
            clearRefusedProofs(setOf(intent))
        } else {
            proofRejected += intent
            recordRefusedProof(intent)
            // A fresh proof for this transition was just refused, so any earlier acceptance of it is no
            // longer the backend's position — drop it rather than let a respawn (which clears the
            // in-memory latch above) reuse a verdict that has since been overturned.
            clearAcceptedProofs(setOf(intent))
        }
        emit(
            LifecycleEvent.ProofSubmitted(
                intent.dealId.value,
                intent.source.wireName,
                verified = result.verified,
                // The backend's own string, so it is scrubbed and capped here exactly as the report
                // rejection above is — it is unbounded and not ours to vouch for.
                reason = result.reason?.redactedRemoteText(),
                prover = notary.id,
            ),
        )
    }

    /** [settleIntent] for a freshness demand, whose standing is [standing] when the backend rules on its proof. */
    private suspend fun settleDemand(demand: FreshProofDemand, standing: FreshProofProgress?, result: ProofResult) {
        if (result.verified) {
            recordFreshProofProgress(demand.dealId, ProofFreshness.satisfied(standing, demand))
        } else {
            // Never `proofRejected` and never `clearAcceptedProofs` — neither is expressible for a demand,
            // which is the point of it not being a ProofIntent. The ladder is the whole bound, and it is
            // armed for EVERY refusal reason rather than a parsed one: see [ProofFreshness.refused].
            val breaker = config.tunables.notary.breaker
            val laddered =
                ProofFreshness.refused(standing, demand, clock.now(), breaker.cooldownBaseMs, breaker.cooldownMaxMs, random)
            recordFreshProofProgress(demand.dealId, laddered)
        }
        emit(
            LifecycleEvent.ProofSubmitted(
                demand.dealId.value,
                FreshProofDemand.AXIS.wireName,
                verified = result.verified,
                reason = result.reason?.redactedRemoteText(),
                prover = notary.id,
                demanded = true,
            ),
        )
    }

    /**
     * The proofs handed to the [proofScheduler] and not yet over (queued, proving or failing), by the slot they were asked
     * for and the deal. A cycle that finds its slot here does not ask again (P4); the queue is not persisted, so after a
     * restart it is empty and the next cycle asks for what the journal still owes.
     */
    private val pendingProofs = mutableMapOf<Any, OffCycleProof>()

    /** The status proofs whose request ended with no proof ([ProofOutcome.Failed]) since the last watch pass. */
    private val failedProofRequests = mutableSetOf<ProofIntent>()

    /**
     * Hands the proof for [slot] to the scheduler and returns: nothing here waits for it. Its bytes, when made, are
     * delivered by [reportScope]'s own coroutine, which then runs [settle] with the backend's verdict. Bytes kept from an
     * earlier undelivered attempt ([resend]) go again the same way, with no scheduler and no notary session.
     * [deadline] is `TrackedDeal.deadline`, handed on as is.
     */
    private suspend fun requestProof(
        slot: Any,
        kind: ProofRequestKind,
        deadline: Instant?,
        offerId: OfferId?,
        binding: ProvenReadBinding,
        source: TradeStatusSource,
        credential: SteamCredential,
        onlineBudgets: MutableMap<DealId, Int>,
        resend: UndeliveredProof?,
        demanded: Boolean,
        archive: ProofIntent? = null,
        settle: suspend (ProofResult) -> Unit,
    ) {
        val scheduler = checkNotNull(proofScheduler)
        val dealId = binding.dealId
        val deadlineMs = deadline?.toEpochMilliseconds()
        val session =
            OffCycleProof(slot, dealId, offerId, deadlineMs, binding, source, credential, onlineBudgets, resend, demanded, archive, settle)
        pendingProofs[slot] = session
        if (resend != null) {
            session.deliverKept(resend)
            return
        }
        try {
            scheduler.request(dealId, kind, deadlineMs, session)
        } catch (e: Throwable) {
            if (pendingProofs[slot] === session) pendingProofs.remove(slot)
            throw e
        }
    }

    /** Withdraws every request of [deals], in the loop and in the scheduler: none is left behind to wait for nothing. */
    private fun withdrawRequestsOf(deals: Set<DealId>) {
        if (deals.isEmpty()) return
        pendingProofs.values.removeAll { it.dealId in deals }
        deals.forEach { dealId -> proofScheduler?.cancel(dealId) }
    }

    /**
     * Takes the tracking a heartbeat served, on every path that heartbeats, credentialless or not, and lets go of what its
     * axes no longer admit ([withdrawOffAxisProofs]) at once: a running prover is stopped then, not when a later pass gets
     * to it.
     */
    private fun installTracking(tracking: List<TrackedDeal>) {
        lastActiveTracking = tracking
        withdrawOffAxisProofs()
    }

    /**
     * Withdraws, one by one, the requests whose deal's latest watch no longer admits their axis: each leaves the loop and
     * the scheduler ([ProofScheduler.withdraw]), a prover running for it is stopped, and the next pass asks anew for what
     * the deal's phase verifies. The deal's other requests, an admitted axis's or a demanded proof, are not touched. The
     * bytes kept from a transition proof on such an axis go too: no intent will send them again, and they must not count
     * as a resend owed ([hasUndeliveredProof]). A demanded proof's kept bytes stay, as the demand is exempt from the gate.
     */
    private fun withdrawOffAxisProofs() {
        pendingProofs.values.filter { !it.axisAdmitted() }.forEach { it.withdrawOffAxis() }
        dropUndeliveredProofs { slot, dealId -> slot is ProofIntent && !axisStillAdmitted(dealId, slot.source) }
    }

    /**
     * Whether [dealId]'s latest watch still admits a proof on [source]. A deal the latest tracking does not name is not
     * judged here: dropping it is the tracking pass's.
     */
    private fun axisStillAdmitted(dealId: DealId, source: TradeStatusSource): Boolean =
        lastActiveTracking?.firstOrNull { it.dealId == dealId }?.mayProveOn(source) ?: true

    /** What the scheduler runs and tells: one proof of the loop, made when it is granted a slot, delivered by [reportScope]. */
    private inner class OffCycleProof(
        private val slot: Any,
        val dealId: DealId,
        /** The Steam offer its deal had when the request was made: a demand's binding names none, so it is kept here. */
        val offerId: OfferId?,
        private val deadlineMs: Long?,
        private val binding: ProvenReadBinding,
        private val source: TradeStatusSource,
        private val credential: SteamCredential,
        private val onlineBudgets: MutableMap<DealId, Int>,
        private val resend: UndeliveredProof?,
        private val demanded: Boolean,
        private val archive: ProofIntent?,
        private val settle: suspend (ProofResult) -> Unit,
    ) : ProofSession {
        private var startedAt: Instant = clock.now()

        /**
         * Whether this request still holds its slot. Asked of the request itself, not of the slot: a slot withdrawn for a new
         * offer is asked again under the same key, and the old request must not take the new one's place.
         */
        private val pending: Boolean get() = pendingProofs[slot] === this

        /** An attempt at this proof has failed (it is held for another, or turned failing): no verdict is coming soon. */
        var attemptFailed = false
            private set

        /** Whether the deal's latest heartbeat still admits this proof's axis; a demanded proof always is. */
        fun axisAdmitted(): Boolean = demanded || axisStillAdmitted(dealId, source)

        /** Leaves the loop and the scheduler, this request alone, and says why. */
        fun withdrawOffAxis() {
            endOffAxis()
            // A scheduler that cannot drop one request drops the deal's: the loop then lets go of all of them, so none
            // is left waiting for an answer that will not come, and the next pass asks again for those it still wants.
            if (proofScheduler?.withdraw(dealId, this) == true) pendingProofs.values.removeAll { it.dealId == dealId }
        }

        /**
         * Ends this request for its axis, once: it leaves the loop and `ProofSuppressed` says why. Every place that finds
         * the deal moved to the other axis goes through here; the scheduler's own end of it is the caller's.
         */
        private fun endOffAxis() {
            if (!pending) return
            release()
            launchReport { emit(LifecycleEvent.ProofSuppressed(dealId.value, source.wireName, AXIS_NO_LONGER_WATCHED)) }
        }

        /**
         * Asked by a scheduler as it grants this request a slot, before any prover starts: the latest heartbeat may have
         * moved the deal to the other axis while it waited. A refused request leaves the loop and is said here; the
         * scheduler ends it.
         */
        override fun refuseAtGrant(): ProofFailure? {
            if (axisAdmitted()) return null
            endOffAxis()
            return proofWithdrawn()
        }

        override fun onAttemptFailed() {
            attemptFailed = true
        }

        private fun release() {
            if (pending) pendingProofs.remove(slot)
        }

        /** The slot was granted: the breaker measures the prover's own run from here, not the wait for it (P13). */
        override fun onStarted() {
            startedAt = clock.now()
        }

        override suspend fun prove(): ProofSubmission {
            // Checked again when the scheduler runs it, against the latest heartbeat. Only this request ends: the scheduler
            // hears the throw, and the deal's other requests stand.
            if (!axisAdmitted()) {
                endOffAxis()
                throw ProofNotMadeException(dealId)
            }
            startedAt = clock.now()
            // The session the cycle held may be gone after a long wait for a slot: the account's own, as of now.
            val live = credentials.current() ?: credential
            return prove(binding, source, live, startedAt, onlineBudgets, demanded) { startedAt }
                ?: throw ProofNotMadeException(dealId)
        }

        override fun onOutcome(outcome: ProofOutcome) {
            when (outcome) {
                // Withdrawn while it ran (its deal left tracking, or a new offer replaced the one it proves): its bytes are dropped.
                is ProofOutcome.Proved -> if (pending) launchDelivery { deliverAndSettle(outcome.submission, resend = null, startedAt) }
                // Held, still failing: stays pending until the deal leaves tracking, so no request storm.
                ProofOutcome.Failing -> {
                    attemptFailed = true
                    launchReport { emit(LifecycleEvent.ProofFailing(dealId.value, deadlineMs)) }
                }
                ProofOutcome.Failed -> {
                    if (pending && slot is ProofIntent) failedProofRequests += slot
                    release()
                }
            }
        }

        /** Sends the bytes kept from an attempt that never reached the backend; no proof is made. */
        fun deliverKept(kept: UndeliveredProof) = launchDelivery { deliverAndSettle(kept.proof, kept, kept.provedFrom) }

        private suspend fun deliverAndSettle(proof: ProofSubmission, resend: UndeliveredProof?, attemptStartedAt: Instant) {
            // And once more before the bytes go: the deal may have moved to the other axis while the proof ran. A heartbeat
            // installs its tracking first and withdraws the off-axis requests one by one, so one still pending can be told
            // its proof (from the event or the scheduler call of another's withdrawal) after its deal left the axis.
            if (!axisAdmitted()) {
                endOffAxis()
                return
            }
            val result = deliver(proof, dealId, source, clock.now(), slot, resend, attemptStartedAt, demanded, archive) ?: return
            // Withdrawn while it was on its way (the deal left tracking, or a new offer replaced the one it proves): the
            // backend has ruled on another offer's transition, and nothing of this deal's standing follows from it.
            if (!pending) return
            settle(result)
        }

        /** [launchReport] that ends the request, whatever came of the delivery. */
        private fun launchDelivery(block: suspend () -> Unit) = launchReport {
            try {
                block()
            } finally {
                release()
            }
        }

        /**
         * A coroutine of the tracker's scope: its failure is said and stays here, the cycle runs on. It starts where the
         * scheduler told the outcome and runs to its first suspension, so a proof made is on its way at once.
         */
        private fun launchReport(block: suspend () -> Unit) {
            checkNotNull(reportScope).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    emit(LifecycleEvent.ProofFailed(dealId.value, source.wireName, e.redactedSummary(), demanded))
                }
            }
        }
    }

    /** The attempt to make [dealId]'s proof ended with none; it has already had its say (`ProofFailed`, the breaker fold). */
    private class ProofNotMadeException(dealId: DealId) : RuntimeException("no proof was made for ${dealId.value}")

    /** Whether a prove that ended with [failure] (`null`: a proof) had a notary session; see [onNotarySession]. */
    private fun spentNotarySession(failure: Throwable?): Boolean = when (failure) {
        null -> true
        // Cut after the notary's 101, by the user's Cancel or the cycle's deadline: the notary spent the session. Any other
        // cancellation (the cycle's deadline included) came before it, or says nothing of it: not counted.
        is NotarySessionCutException -> true
        is CancellationException, is RateLimitedException -> false
        is HostedProofException -> when (val cause = failure.failure) {
            is ProofFailure.NotStarted, is ProofFailure.UpgradeRefused, is ProofFailure.NotaryUnreachable -> false
            is ProofFailure.ProverKilled -> cause.cause != KillCause.CONNECT_DEADLINE
            else -> true
        }
        // The prover's own words, with nothing to say whether the notary was reached: counted, as before.
        else -> true
    }

    /**
     * Mobile: the credential that replaced [credential] during the cycle's reads (Steam rejected its token and the session
     * was renewed), if it is the same account's; else [credential]. No network.
     */
    private suspend fun currentCredential(credential: SteamCredential): SteamCredential {
        if (!config.steamSessionInVault) return credential
        val stored = runCatchingUnlessCancelled { credentials.stored() }.getOrNull()
        return stored?.takeIf { it.subjectSteamId == credential.subjectSteamId } ?: credential
    }

    /**
     * One notary session for [binding]: the proof, or `null` when it failed, in which case the attempt has already had its
     * say. See [mintAndSubmit] for why the failure handling lives here and nowhere else.
     */
    private suspend fun prove(
        binding: ProvenReadBinding,
        source: TradeStatusSource,
        credential: SteamCredential,
        now: Instant,
        onlineBudgets: MutableMap<DealId, Int>,
        demanded: Boolean,
        attemptStartedAt: () -> Instant,
    ): ProofSubmission? {
        val current = currentCredential(credential)
        val outcome = runCatching { notary.proveTransition(binding, source, current) }
        if (spentNotarySession(outcome.exceptionOrNull())) onNotarySession?.invoke(binding.dealId)
        return outcome.getOrElse { failure ->
            // Withdrawn by this loop as the slot was granted: said once, as ProofSuppressed, and no failure of any kind.
            if ((failure as? HostedProofException)?.failure?.isWithdrawal() == true) return null
            // DMarket's 429 (the notary token's own call): the prover did its part and the notary is not at fault.
            if (failure is RateLimitedException) {
                notaryThrottle.onResult(generated = true, now = now)
                emitIfRateLimited(failure)
                return null
            }
            // Fold it into the parked-prover ladder BEFORE returning, so a second failure in this same pass
            // parks the surface and the deals behind it are skipped rather than each spending an MPC session.
            // Cancellation is teardown, not a prover failure — same carve-out as the event below.
            //
            // A failure that returned faster than `countedFailureMinMs` is excluded: it never engaged the
            // prover, so it spent none of the cost the breaker exists to bound and says nothing about the
            // prover's health. The case this is for is a stale proving context right after a host reload,
            // which failed two proofs in 7 ms and 15 ms and parked nine healthy deals for it. The clock is
            // re-read rather than reusing `now`: `now` predates the attempt, and the fold must measure it.
            //
            // A Steam proxy that could not be reached is excluded too: the proof never got past the proxy, so it
            // says nothing about the prover, and a park it armed would outlast the proxy's recovery. So is a proof the
            // host cut because the account's first proxy was pushed mid-proof (headless): it must run again at once.
            val spentEnough = clock.now() - attemptStartedAt() >= config.tunables.notary.breaker.countedFailureMinMs.milliseconds
            val hosted = (failure as? HostedProofException)?.failure
            val proxyDown = hosted is ProofFailure.ProxyUnreachable
            val proxyCut = hosted is ProofFailure.ProverKilled && hosted.cause == KillCause.PROXY_PINNED
            // A request that never started waited, it did not prove: refused at the grant or dropped at close, its clock
            // began at the wait. Waiting never counts toward the breaker.
            val neverStarted = hosted is ProofFailure.NotStarted
            // An upgrade refused for the account's rate (Kong's 429) never reached the notary or engaged the prover:
            // the host paces it and runs it again, and a park it armed would hold every deal of the account for it.
            val rateLimited = hosted is ProofFailure.UpgradeRefused && hosted.status == UPGRADE_RATE_LIMITED
            if (failure !is CancellationException && spentEnough && !proxyDown && !proxyCut && !neverStarted && !rateLimited) {
                notaryThrottle.onResult(generated = false, now = clock.now())
            }
            // A refusal that names the online budget it needed is the one failure on this path that teaches
            // something. Learned per deal and persisted, so the MPC session it cost is spent once rather than
            // on every wake. Deliberately no event of its own: the value it sets is printed on the next
            // attempt's issuance line (`maxRecvOnline=`), so an event would only restate it.
            learnOnlineBudget(binding.dealId, failure.message, onlineBudgets)
            // A cancelled cycle is teardown, not a notary problem — same carve-out as CycleFailed. Everything
            // else gets a voice: the withheld baseline in the caller makes the deal re-report its code every
            // tick, and without the event that looks like broken dedup rather than a proof that cannot be
            // produced.
            if (failure !is CancellationException) {
                emit(LifecycleEvent.ProofFailed(binding.dealId.value, source.wireName, failure.redactedSummary(), demanded))
            }
            null
        }
    }

    /** Whether resent bytes that came back `verified: false` had landed the first time ([ResentProof]). */
    private suspend fun resentProofLanded(dealId: DealId, reason: String?): Boolean {
        // p2p's own word about these bytes needs no deal read.
        if (ResentProof.landed(needsStatusUpdate = null, reason)) return true
        val deal = try {
            marketplace.getDeal(dealId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return ResentProof.landed(deal?.needsStatusUpdate, reason)
    }

    /** [slot]'s kept bytes while their hour runs, dropping every kept proof whose hour is over. */
    private fun undeliveredProof(slot: Any, now: Instant): UndeliveredProof? {
        val live = undeliveredProofs.filterValues { now - it.provedFrom < PROOF_RESEND_WINDOW }
        if (live.size != undeliveredProofs.size) undeliveredProofs = live
        return live[slot]
    }

    /** Drops the kept bytes whose slot and deal are [stale]. */
    private fun dropUndeliveredProofs(stale: (slot: Any, dealId: DealId) -> Boolean) {
        val kept = undeliveredProofs.filter { (slot, proof) -> !stale(slot, proof.proof.dealId) }
        if (kept.size != undeliveredProofs.size) undeliveredProofs = kept
    }

    /**
     * Whether a proof for [dealId] was made and not yet delivered, within its hour: sending it again is no notary
     * session, so a manual update whose permit is spent still runs to send it. Read off the cycle lock.
     */
    fun hasUndeliveredProof(dealId: DealId): Boolean {
        val now = clock.now()
        return undeliveredProofs.values.any { it.proof.dealId == dealId && now - it.provedFrom < PROOF_RESEND_WINDOW }
    }

    /**
     * Submit [proof] and return the backend's verdict on it, counting a **4xx refusal as that verdict**.
     *
     * A 4xx means the backend heard the proof and refused it (`P2P_DEAL_CLOSED`, `404 P2P_DEAL_NOT_FOUND`), a
     * terminal answer like a delivered `verified = false`: the caller latches the transition, and the prover's
     * breaker folds a success, because the prover did its part. Anything else, a 5xx or a `408` included,
     * propagates unchanged and stays a delivery failure.
     */
    private suspend fun submitForVerdict(proof: ProofSubmission): ProofResult = try {
        marketplace.submitProof(proof)
    } catch (e: MarketplaceServerErrorException) {
        // 408 Request Timeout: the proof was not refused, only not answered.
        if (e.statusCode !in 400..499 || e.statusCode == 408) throw e
        ProofResult(proof.dealId, verified = false, reason = listOfNotNull("HTTP ${e.statusCode}", e.errorCode).joinToString(" "))
    }

    /**
     * The accepted-proof ledger, narrowed to the deals still being tracked.
     *
     * **Fail-open, and deliberately quiet about the consequence:** an unreadable ledger yields an empty map,
     * which means every due proof is minted — the behaviour before the ledger existed. The opposite policy
     * (abort the pass, as the dedup-baseline read does) would trade a cost regression for a correctness one,
     * and this read gates nothing the backend depends on. The failure is still emitted, because a store that has
     * started failing is worth knowing about before the notary bill says so.
     *
     * Pruning by the tracked set bounds the ledger exactly as [assetIdCache] and the latches beside it are
     * bounded: a terminated deal must not leave a row behind forever. A deal merely *absent* from one
     * heartbeat therefore loses its record and re-proves once — a cost, not a correctness problem, and the
     * same trade every cache here already makes.
     *
     * Called once per pass that has a plan, and deliberately NOT narrowed further to passes that have proof
     * intents: the prune rides this read, so gating it on intents would leave a terminated deal's row behind
     * until some other deal happened to need a proof. One `storage.local` read on a cycle that turns out not
     * to need the ledger is the cheaper half of that trade, and on the healthy path the map is empty anyway
     * (an accepted report prunes its own row in the same cycle that wrote it).
     */
    private suspend fun loadAcceptedProofs(tracking: List<TrackedDeal>): Map<ProofIntent, Instant> {
        val stored = runCatching { progress.loadAcceptedProofs() }.getOrElse {
            emit(LifecycleEvent.ProgressStoreFailed("loadAcceptedProofs", it.redactedSummary()))
            return emptyMap()
        }
        if (stored.isEmpty()) return stored
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        val stale = stored.keys.filterTo(HashSet()) { it.dealId !in trackedIds }
        if (stale.isNotEmpty()) clearAcceptedProofs(stale)
        return stored - stale
    }

    /**
     * The transitions already reported unproven, narrowed to the deals still being tracked — and the rows for
     * the rest released, which is this ledger's only prune.
     *
     * **Fail-open**, like the budgets and the freshness standing: an unreadable ledger reads as "nothing
     * claimed", so a closure is reported once more. That costs one refused POST. The opposite default would
     * read a storage hiccup as "already told them", and the closure the backend never heard about is exactly
     * what this path exists to prevent.
     */
    private suspend fun loadUnprovenClaims(tracking: List<TrackedDeal>): Set<ProofIntent> {
        val stored = runCatching { unprovenClaims.load() }.getOrElse { return emptySet() }
        if (stored.isEmpty()) return stored
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        val stale = stored.filterTo(HashSet()) { it.dealId !in trackedIds }
        if (stale.isNotEmpty()) runCatching { unprovenClaims.release(stale) }
        return stored - stale
    }

    /**
     * This device's freshness standing, narrowed to the deals still being tracked.
     *
     * **Fail-open, and silently**, like [loadOnlineBudgets] and unlike the dedup-baseline read: an unreadable
     * map reads as "no mark satisfied", so a demand already answered is answered once more. That costs one MPC
     * session; the opposite policy would strand a payout on a transient `storage.local` failure, and the whole
     * point of this axis is that a payout does not get stranded. No event of its own, because the demand it
     * affects emits `FreshProofDemanded` and its outcome anyway — one would only restate the other.
     *
     * The prune matches the ledgers beside it: a permanent per-deal row must not outlive its deal, and a deal
     * merely absent from one heartbeat re-answers a mark it had already satisfied at the price of one proof.
     * Called unconditionally, above the empty-plan return, because a demand exists precisely when the plan is
     * empty — so gating the read on a plan would be gating it on the state it is for.
     */
    private suspend fun loadFreshProofProgress(tracking: List<TrackedDeal>): Map<DealId, FreshProofProgress> {
        val stored = runCatching { progress.loadFreshProofProgress() }.getOrElse { return emptyMap() }
        if (stored.isEmpty()) return stored
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        val stale = stored.keys.filterTo(HashSet()) { it !in trackedIds }
        if (stale.isNotEmpty()) runCatching { progress.clearFreshProofProgress(stale) }
        return stored - stale
    }

    /**
     * Persist [standing] for [dealId]. Best-effort, like the ledgers beside it: losing the write costs one
     * re-answered mark on a later wake, which is strictly better than failing a cycle that has just delivered
     * a proof the backend accepted.
     */
    private suspend fun recordFreshProofProgress(dealId: DealId, standing: FreshProofProgress) {
        runCatching { progress.recordFreshProofProgress(dealId, standing) }
    }

    /**
     * The learned online-budget map, narrowed to the deals still being tracked.
     *
     * Fail-open and silent, unlike [loadAcceptedProofs]: an unreadable map costs one refused MPC session and
     * nothing else, and the refusal it leads to is emitted on its own. The prune matches that ledger's — this
     * is a permanent per-deal row, so a terminated deal must not leave one behind forever, and a deal merely
     * absent from one heartbeat re-learns at the price of one refusal.
     */
    private suspend fun loadOnlineBudgets(tracking: List<TrackedDeal>): MutableMap<DealId, Int> {
        val stored = runCatching { progress.loadOnlineBudgets() }.getOrElse { return mutableMapOf() }
        if (stored.isEmpty()) return mutableMapOf()
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        val stale = stored.keys.filterTo(HashSet()) { it !in trackedIds }
        if (stale.isNotEmpty()) runCatching { progress.clearOnlineBudgets(stale) }
        return (stored - stale).toMutableMap()
    }

    /**
     * Reads an online-budget requirement out of a refused proof and records it for the deal.
     *
     * Silent when the failure says nothing about the budget, which is every other failure on this path — a
     * wedge, a dead realm, an unreachable notary; [OnlineBudgetLesson.learn] also answers `null` when the
     * lesson is not new, so there is no is-this-a-change check here. Best-effort persistence: losing the
     * lesson costs one more refusal, never a stuck deal. [budgets] is updated alongside the store so a second
     * failing axis in the same pass sees what the first one learned.
     */
    private suspend fun learnOnlineBudget(dealId: DealId, error: String?, budgets: MutableMap<DealId, Int>) {
        val learned = OnlineBudgetLesson.learn(
            error = error,
            previous = budgets[dealId],
            floor = config.tunables.notary.maxRecvDataOnline,
            marginPercent = config.tunables.notary.onlineBudgetMarginPercent,
        ) ?: return
        budgets[dealId] = learned
        runCatching { progress.recordOnlineBudget(dealId, learned) }
    }

    private suspend fun recordAcceptedProof(intent: ProofIntent) {
        runCatching { progress.recordAcceptedProof(intent, clock.now()) }
            .onFailure { emit(LifecycleEvent.ProgressStoreFailed("recordAcceptedProof", it.redactedSummary())) }
    }

    /**
     * Starts a deal's record over when its tracked offer is not the one [stored] belongs to (DMA-1299), and returns
     * the baseline with those deals reset.
     *
     * A deal id outlives its offer: the same buyer and listing get the same deal id again, and a dead offer is
     * replaced under a deal still tracked. Everything keyed by the deal and a Steam code (the dedup baseline, the
     * accepted-proof ledger, the unproven claims, the refusal latch, kept proof bytes) then describes the old offer,
     * and the new one closing on the same code (a buyer declining twice) was deduped and never proved, so the
     * deal stayed open. The online budget and the freshness standing are not reset.
     */
    private suspend fun startOverForNewOffers(
        tracking: List<TrackedDeal>,
        stored: Map<DealId, ReportedStatus>,
    ): Map<DealId, ReportedStatus> {
        val fresh = tracking.mapNotNull { deal ->
            deal.steamOfferId?.takeIf { it != stored[deal.dealId]?.offerId }?.let { deal.dealId to ReportedStatus(offerId = it) }
        }.toMap()
        if (fresh.isEmpty()) return stored
        // Written first: a ledger wiped under a baseline that did not stick would be wiped again every pass.
        runCatching { progress.recordReported(fresh) }.onFailure {
            emit(LifecycleEvent.ProgressStoreFailed("recordReported", it.redactedSummary()))
            return stored
        }
        val dealIds = fresh.keys
        proofRejected.removeAll { it.dealId in dealIds }
        dropUndeliveredProofs { slot, dealId -> slot is ProofIntent && dealId in dealIds }
        // A request still with the scheduler that was made for another offer proves that offer, and the pool would hand
        // its proof to a new request of the same deal and kind. The deal's requests go as if it had left tracking, so the
        // new offer's transitions are asked anew and a verdict for the old one settles nothing; a request of this pass
        // among them (a freshness demand) is asked again on the next one, its standing kept. A deal first seen, whose
        // requests were all made for the offer it has now, keeps them.
        val offerOf = tracking.associate { it.dealId to it.steamOfferId }
        withdrawRequestsOf(
            pendingProofs.values.mapNotNullTo(LinkedHashSet()) { request ->
                request.dealId.takeIf { it in dealIds && request.offerId != offerOf[it] }
            },
        )
        runCatching { progress.loadAcceptedProofs() }.getOrNull()
            ?.keys?.filterTo(HashSet()) { it.dealId in dealIds }
            ?.let { clearAcceptedProofs(it) }
        if (config.persistRefusedProofs) {
            runCatching { progress.loadRefusedProofs() }.getOrNull()
                ?.keys?.filterTo(HashSet()) { it.dealId in dealIds }
                ?.let { clearRefusedProofs(it) }
        }
        runCatching { unprovenClaims.load() }.getOrNull()
            ?.filterTo(HashSet()) { it.dealId in dealIds }
            ?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { unprovenClaims.release(it) } }
        return stored + fresh
    }

    /**
     * The refusals an earlier process recorded ([LoopConfig.persistRefusedProofs]; empty without it), narrowed to the
     * tracked deals and to `acceptedProofTtlMs`; the rest are released. Fail-open: an unreadable ledger costs one
     * notary session, never a transition that can no longer be proven.
     */
    private suspend fun loadRefusedProofs(tracking: List<TrackedDeal>): Set<ProofIntent> {
        if (!config.persistRefusedProofs) return emptySet()
        val stored = runCatching { progress.loadRefusedProofs() }.getOrElse {
            emit(LifecycleEvent.ProgressStoreFailed("loadRefusedProofs", it.redactedSummary()))
            return emptySet()
        }
        if (stored.isEmpty()) return emptySet()
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        val now = clock.now()
        val ttlMs = config.tunables.notary.acceptedProofTtlMs
        // A clock that moved back reads as expired, like an acceptance: a bad clock costs a proof, never a deal.
        val stale = stored.filter { (intent, at) ->
            val age = now - at
            intent.dealId !in trackedIds || age.isNegative() || age.inWholeMilliseconds >= ttlMs
        }.keys
        clearRefusedProofs(stale)
        return stored.keys - stale
    }

    private suspend fun recordRefusedProof(intent: ProofIntent) {
        if (!config.persistRefusedProofs) return
        runCatching { progress.recordRefusedProof(intent, clock.now()) }
            .onFailure { emit(LifecycleEvent.ProgressStoreFailed("recordRefusedProof", it.redactedSummary())) }
    }

    private suspend fun clearRefusedProofs(intents: Set<ProofIntent>) {
        if (!config.persistRefusedProofs || intents.isEmpty()) return
        runCatching { progress.clearRefusedProofs(intents) }
            .onFailure { emit(LifecycleEvent.ProgressStoreFailed("clearRefusedProofs", it.redactedSummary())) }
    }

    private suspend fun clearAcceptedProofs(intents: Set<ProofIntent>) {
        if (intents.isEmpty()) return
        runCatching { progress.clearAcceptedProofs(intents) }
            .onFailure { emit(LifecycleEvent.ProgressStoreFailed("clearAcceptedProofs", it.redactedSummary())) }
    }

    /**
     * A deal's `assetId` is immutable for its lifetime, so it is fetched once and cached — steady-state
     * cycles then issue zero `/p2p/deals/{id}` reads on the watch path (was an N+1 per history-watched
     * deal, every tick). In-memory: a respawned worker simply re-fetches on the next history read.
     * Only for a backend that does not name the asset on the watch entry ([TrackedDeal.assetId]).
     */
    private val assetIdCache = mutableMapOf<DealId, AssetId>()

    /**
     * Deals whose cached asset id has already been discarded and re-read once because it correlated to
     * nothing. Bounds the re-key attempt to **one per deal per loop instance**: a genuinely wrong join key
     * is worth one extra `/p2p/deals/{id}` read, but a deal Steam simply has no row for must not turn into a
     * per-tick read for the life of the worker. Pruned alongside [assetIdCache].
     */
    private val assetIdRefetched = mutableSetOf<DealId>()

    /**
     * Deals whose already-reported rollback has had its reversal actor re-asserted once. Bounds the
     * back-fill attempt for a `12` that is **already in the dedup baseline** — see the reasoning at its use
     * site. Pruned alongside [assetIdCache].
     */
    private val initiatorReasserted = mutableSetOf<DealId>()

    /**
     * Deals whose already-reported history code has had its settlement window re-asserted once. Same bound,
     * same reason as [initiatorReasserted] — a re-assert cannot be bounded by acceptance, because only an
     * accepted report sets the sticky flag and a refused duplicate would otherwise buy a `/trade-events`
     * POST every tick. Pruned alongside [assetIdCache].
     */
    private val settlementReasserted = mutableSetOf<DealId>()

    /**
     * Transitions whose proof the backend has already **refused** (`verified = false`).
     *
     * Keyed by the [ProofIntent] itself — the axis *and* the exact code it covered — so a later decisive code
     * on the same deal still proves. That is the plan's own key type, held right here in the loop, and it is a
     * data class, so its value equality is already what a set needs.
     *
     * This is what makes the "don't retry a rejected proof" rule in [watchAndReport] actually hold. That rule
     * was only ever enforced through the dedup baseline — and the baseline is persisted solely for reports the
     * backend ACCEPTED, while a proof-enforcing backend withholds acceptance until a proof verifies. So the
     * one regime the rule exists for was the one regime it could not reach: the plan re-minted the identical
     * report and the identical proof on every single tick, and the observed cost was a futile POST pair per
     * minute until the deal's deadline cancelled it. Cheap with the stub; one full MPC session per minute per
     * stuck deal once the real prover is on.
     *
     * The report is deliberately NOT suppressed — only the proof. A refused report is worth retrying (the
     * backend can change its mind, and the operator can fix the client's config); resubmitting identical
     * proof bytes cannot change their verdict.
     *
     * In-memory and pruned alongside [assetIdCache], exactly like [assetIdRefetched] and its siblings: a
     * respawned worker granting one more attempt is correct here, because a respawn is also when a newly
     * published notary URL takes effect — the one thing that CAN change the answer. A debug endpoint switch
     * restarts the loop, so it clears this too. With [LoopConfig.persistRefusedProofs] (mobile) a refusal is also kept
     * in the progress store for `acceptedProofTtlMs`, so a wake or a cold start in a new process does not prove it again.
     *
     * Deliberately **not** re-armed by [forceHeartbeatNow], unlike the two Steam-session latches it does clear.
     * That is called on every Steam session-cookie change, and a Steam session rotating says nothing about a
     * proof the backend has already refused — re-arming there would resurrect exactly the per-cycle futile
     * submission this latch exists to stop.
     */
    private val proofRejected = mutableSetOf<ProofIntent>()

    /**
     * Proofs made but not delivered, by what they attest (a [ProofIntent], or a [FreshProofDemand]), kept for
     * [PROOF_RESEND_WINDOW] to be sent again (DMA-1016). In memory only: a proof is kept on the device no longer than
     * its hour, and a new process proves afresh. Written by the cycle and read by [hasUndeliveredProof] off its lock, so
     * replaced whole rather than changed in place.
     */
    @Volatile
    private var undeliveredProofs: Map<Any, UndeliveredProof> = emptyMap()

    /**
     * Whether to spend a `GetTradeHistory` read this cycle.
     *
     * The revert watch is the sparse axis by contract — reverts are rare and non-urgent, so it is meant to be
     * polled about hourly (`CadenceConfig.revertWatchIntervalMs`) — but nothing enforced that:
     * [PollClass.RevertWatch] is selected by no production caller and there was no interval gate inside a
     * cycle, so the read fired on **every** wake for as long as any deal watched history. Measured on a real
     * session: 47 reads × 14.6 KB in 72 minutes, ~83 s apart, against a config pinning the interval at 1 h.
     * That is a live Steam rate-limit exposure and a silent no-op knob.
     *
     * **It is not a plain interval gate**, because two things are only learnable promptly:
     *
     *  1. *The protection window.* Steam **clears** `time_settlement` on the row it flips to `12`, so a
     *     rollback structurally carries none — the only chance to capture one is a read taken while the row
     *     still had it. A flat hourly gate would lose it for any deal that rolled back inside its first hour.
     *     So a deal whose history code is not yet in the dedup baseline is read promptly.
     *  2. *The reversal actor.* Steam signs out whoever reversed a trade, so attribution usually fails on the
     *     very tick a `12` appears — and the backend reads a missing actor as "undecided" and **parks the
     *     deal**. Going sparse there would park it for an hour. So a baselined rollback whose actor has not
     *     been reported yet also stays prompt. (Found by a pre-existing regression test, not by reasoning.)
     *
     * Only once every watched deal is past both does the axis go sparse — which is exactly the regime the
     * sparse cadence was written for: watching an already-resolved row for a change.
     *
     * **A DMA-280 freshness demand deliberately does NOT promote this gate**, and that is the whole reason
     * the demand path is built the way it is. At hold expiry a watched deal's history code is already
     * baselined and attributed, so this returns the sparse answer — an hour, against the backend's ~2-minute
     * release grace. Promoting it would also buy nothing: the read is account-wide and bounded to
     * `historyMaxTrades`, and a days-old trade is very likely outside that window. So the demand is answered
     * from the trade id the BACKEND supplies and spends no poll at all. Do not "fix" this by making a marked
     * deal prompt — it would re-arm the measured 47-reads-in-72-minutes regression this gate exists to close,
     * and still not see the row. Pinned by `answering_a_mark_costs_no_steam_history_read`.
     *
     * The settlement *re-assert* path ([settlementReasserted]) is deliberately NOT prompt: it recovers a
     * window that became readable only after the code was baselined, which the next sparse read still does —
     * an hour's delay on a 7-day window is immaterial, and making it prompt would hold the axis at
     * every-cycle cadence forever for any trade Steam never gives a window at all.
     */
    private suspend fun historyDue(tracking: List<TrackedDeal>, reportedBaseline: Map<DealId, ReportedStatus>): Boolean {
        val watched = tracking.filter { it.watchesHistory }
        if (watched.isEmpty()) return false
        // Never observed, or a rollback still missing its actor — see (1) and (2) above.
        val unresolved = watched.any { deal ->
            val seen = reportedBaseline[deal.dealId]
            seen?.lastHistoryCode == null ||
                (seen.lastHistoryCode == ROLLBACK_STATUS && !seen.historyInitiatorReported)
        }
        if (unresolved) return true
        val last = runCatching { loopState.revertWatchAt() }.getOrNull() ?: return true
        return clock.now() - last >= cadence.targetInterval(PollClass.RevertWatch)
    }

    /** Both Steam axes per tracked deal: offer by `steam_offer_id`; history by trade id, else by asset id. */
    private suspend fun observeTracked(
        tracking: List<TrackedDeal>,
        credential: SteamCredential,
        /** The dedup baseline for this pass, loaded once by the caller. */
        reportedBaseline: Map<DealId, ReportedStatus>,
        /** Filled with deals whose rollback attribution failed but **could** succeed on a later tick. */
        attributionRetriable: MutableSet<DealId>,
        /** Filled with history-watched deals whose transfer is due but correlated to no row. */
        uncorrelated: MutableSet<DealId>,
    ): Map<DealId, ObservedTrade> {
        // Bound the assetId cache to the currently-tracked deals so a long-lived worker never
        // accumulates entries for deals that have since terminated.
        val trackedIds = tracking.mapTo(HashSet()) { it.dealId }
        assetIdCache.keys.retainAll(trackedIds)
        assetIdRefetched.retainAll(trackedIds)
        initiatorReasserted.retainAll(trackedIds)
        settlementReasserted.retainAll(trackedIds)
        proofRejected.retainAll { it.dealId in trackedIds }
        failedProofRequests.retainAll { it.dealId in trackedIds }
        val needHistory = historyDue(tracking, reportedBaseline)
        val watchedOfferIds = tracking.mapNotNull { it.steamOfferId }.toSet()
        // The two Steam axes are independent reads; fetch them concurrently (both browser-side GETs).
        val (offerResult, historyResult) = coroutineScope {
            val offerJob = async { runCatching { steamReader.offerSnapshots(credential, watchedOfferIds) } }
            val historyJob = async {
                if (needHistory) {
                    runCatching {
                        steamReader.recentTransfers(credential, config.tunables.steamEndpoints.historyMaxTrades)
                    }
                } else {
                    null
                }
            }
            offerJob.await() to historyJob.await()
        }
        // A persistent (non-auth) read failure would otherwise be an invisible no-op tick — surface it.
        val offerSnapshots = offerResult.getOrElse {
            emitIfRateLimited(it)
            emit(LifecycleEvent.SteamReadFailed("offer", it.redactedSummary()))
            emptyMap()
        }
        // A create claim must not outlive its offer: once Steam has closed it, the next create for the deal is
        // a replacement, and replaying the dead id to it is what froze the deal on the backend.
        releaseDeadOfferClaims(offerSnapshots, DEAD_OFFER_TRIGGER_WATCH)
        val transfers = historyResult?.getOrElse {
            emitIfRateLimited(it)
            emit(LifecycleEvent.SteamReadFailed("history", it.redactedSummary()))
            emptyList()
        } ?: emptyList()
        // Stamp only a read that actually happened AND succeeded. A failure must not start the sparse
        // interval — that would turn one Steam blip into an hour of not watching for a rollback.
        if (historyResult?.isSuccess == true) runCatching { loopState.setRevertWatchAt(clock.now()) }
        // This cycle's remaining budget for targeted single-trade reads, shared across every deal below.
        // A bound rather than a rate: a client that has been away long enough for the window to move can
        // have several uncorrelated deals at once, and the ones this cycle does not reach are retried on the
        // next — which is where they already were.
        val targetedReads = TargetedReadBudget(config.tunables.steamEndpoints.targetedTradeReadsPerCycle)
        val result = mutableMapOf<DealId, ObservedTrade>()
        for (deal in tracking) {
            val offer = deal.steamOfferId?.let { offerSnapshots[it] }
            val offerState = offer?.state
            // Keep the matched transfer, not just its status int: reversal attribution needs the row's
            // `time_mod` and counterparty. Correlation is delegated to the pure selector because a
            // rollback puts TWO rows carrying this asset in the payload and only one of them is the deal's.
            // Gated on the read having been DUE, not on it having returned rows: a window that answered with
            // nothing at all is precisely when the targeted per-deal read has something to add, and keying
            // this on `transfers.isNotEmpty()` would skip the fallback exactly there.
            val matched = if (deal.watchesHistory && needHistory) {
                correlateTransfer(deal, transfers, offer, credential, uncorrelated, targetedReads)
            } else {
                null
            }
            val historyStatus = matched?.status
            // Who reversed it. Gated on the rollback code and on there being no actor on record yet — NOT on
            // the code being fresh. Gating on freshness is what deadlocked this: the same baseline field
            // dedups the report, so a `12` reported while attribution was unresolved silenced both the report
            // and the read that could still resolve it, and the actor rides only a report. So the deal parked
            // with escrow untouched and the client went quiet about it, permanently. A normal (non-rollback)
            // cycle still never touches the notification endpoint.
            //
            // Attribution is only *possible* when Steam gave us both correlation inputs. Recording that
            // separately matters: a rollback we could never attribute must not be retried forever (see
            // the withholding in watchAndReport) — it is reported once as undecided and deduped.
            val attributable = matched?.partnerSteamId != null && matched.modifiedAt != null
            val initiatorOnRecord = reportedBaseline[deal.dealId]?.historyInitiatorReported == true
            val needsAttribution = historyStatus == ROLLBACK_STATUS && !initiatorOnRecord && attributable
            // A code already in the baseline makes an actor a RE-ASSERT of something the backend already has,
            // and that **send** is bounded to one per deal per loop instance. It cannot be bounded by
            // acceptance: the backend may well refuse a duplicate terminal code (LWW admits forward
            // transitions), and since only an accepted report sets `historyInitiatorReported`, one refusal
            // would otherwise buy a `/trade-events` POST on every tick for as long as the deal is tracked.
            // In-memory, like [assetIdRefetched] — a respawned worker gets one more attempt, which is the
            // self-healing direction rather than a per-tick cost.
            val alreadyBaselined = reportedBaseline[deal.dealId]?.lastHistoryCode == ROLLBACK_STATUS
            val reversalInitiator = if (needsAttribution && !(alreadyBaselined && deal.dealId in initiatorReasserted)) {
                notifications.reversalInitiator(credential, matched.partnerSteamId, matched.modifiedAt)
                    ?.also {
                        attributionRetriable -= deal.dealId
                        // Spend the one-shot only on an actor we actually got: a *failed* read resolves nothing
                        // and must not cost the attempt, or an actor Steam publishes a tick later is lost.
                        if (alreadyBaselined) initiatorReasserted += deal.dealId
                    }
                    ?: run {
                        attributionRetriable += deal.dealId
                        null
                    }
            } else {
                null
            }
            // The Trade-Protection window, on exactly the same terms as attribution above. It needs no extra
            // read — it is already on the correlated row — but it is gated the same way, because it too can
            // re-assert a code the baseline already has: populating it unconditionally would re-report an
            // unchanged history code on every single tick for the life of the deal.
            //
            // Steam CLEARS `time_settlement` on the row it flips to 12, so a rollback carries none and there
            // is no later read that could recover it. That is the whole reason the window rides every history
            // report rather than only the decisive ones.
            val settlementOnRecord = reportedBaseline[deal.dealId]?.historySettlementReported == true
            val settlementBaselined = matched != null && reportedBaseline[deal.dealId]?.lastHistoryCode == matched.status
            val settlementAt = matched?.settlementAt
                ?.takeIf { !settlementOnRecord }
                ?.takeIf { !(settlementBaselined && deal.dealId in settlementReasserted) }
                ?.also { if (settlementBaselined) settlementReasserted += deal.dealId }
            if (offerState != null || historyStatus != null) {
                result[deal.dealId] = ObservedTrade(
                    offerState = offerState,
                    historyStatus = historyStatus,
                    reversalInitiator = reversalInitiator,
                    settlementAt = settlementAt,
                    // Carried for the proof binding only — the history axis proves `GetTradeStatus?tradeid=…`,
                    // and this is where that id is known. Prefer the correlated history row's own id and fall
                    // back to the offer's: they are the same value (the row is selected BY the offer's id), but
                    // the row is the axis being proven, so it is the more direct source.
                    tradeId = matched?.tradeId ?: offer?.tradeId,
                )
            }
        }
        return result
    }

    /**
     * The deal's own transfer row out of the account-wide history read.
     *
     * **A `tradeid` first.** It is the row's identity — the backend states it on the watch entry, and the
     * offer axis reads it off an accepted offer — so the join is exact and costs nothing.
     *
     * **When the id is known and the window carries no row, ask Steam for that one trade** (bounded by
     * [TargetedReadBudget]). That case used to end the axis for the deal: the row is simply older than
     * `max_trades`, or Steam no longer lists the offer at all, and neither resolves itself — so the deal
     * reported nothing on the history axis for as long as it lived, which is invisible from the backend's
     * side. Falling back to the asset ref instead would be actively wrong, because that key can match a
     * *different* trade of the same asset (an item
     * returns under its original id after a rollback and may be sold again).
     *
     * The asset ref is the fallback for a deal with **no** trade id: an offer Steam no longer lists, or one
     * this build never saw accepted. It is weaker, so it is only reached when a transfer can exist at all — an
     * offer known to be pre-acceptance ([TransferCorrelation.isTransferDue]) provably has no row.
     *
     * The backend names the ref on the watch entry ([TrackedDeal.assetId]), and that one costs nothing and is
     * never re-read here: the next heartbeat carries the backend's current ref. Only a backend that does not
     * send it costs a `/p2p/deals/{id}` read to learn the ref, which is why the gate above must hold before
     * it. A wrong or rotated ref used to silence the axis for the life of the worker with nothing to show for
     * it, so a looked-up ref is re-read once (bounded by [assetIdRefetched]) before the miss is reported.
     *
     * The re-read **replaces** the memoised key only on success. Discarding it first would mean a transient
     * `/p2p/deals/{id}` failure left the deal with no key at all, and since its one re-key attempt is already
     * spent, every later tick would re-issue that read — reinstating exactly the per-tick N+1 the cache
     * exists to remove.
     */
    private suspend fun correlateTransfer(
        deal: TrackedDeal,
        transfers: List<SteamTransfer>,
        offer: SteamOfferSnapshot?,
        credential: SteamCredential,
        uncorrelated: MutableSet<DealId>,
        targetedReads: TargetedReadBudget,
    ): SteamTransfer? {
        // The BACKEND's id first, then the locally observed one. Both name the same trade while the offer is
        // still listed; they part company after a rollback, and there the backend's is the trade it means.
        // It is also the only id left for a deal whose offer Steam no longer lists at all — which is the
        // second half of what the targeted read below can recover.
        (deal.steamTradeId ?: offer?.tradeId)?.let { tradeId ->
            TransferCorrelation.selectByTradeId(transfers, tradeId)?.let { return it }
            // The row is outside the window (or the window was empty), and this deal's trade is known by id —
            // so ask Steam for that one trade instead of giving up on the axis. Same shape as the offer
            // axis's bulk→targeted fallback, and the SAME pure selector runs over the answer: it may carry
            // the rollback partner alongside, and taking the wrong row reports a reversal as a completion.
            if (targetedReads.take()) {
                val targeted = runCatching { steamReader.transfersByTradeId(credential, tradeId) }.getOrElse {
                    emit(LifecycleEvent.SteamReadFailed("history-trade", it.redactedSummary()))
                    null
                }
                if (targeted != null) {
                    TransferCorrelation.selectByTradeId(targeted, tradeId)?.let { return it }
                }
                uncorrelated += deal.dealId
                emit(LifecycleEvent.HistoryCorrelationMiss(deal.dealId.value, transfers.size, refetched = false, targeted = true))
                return null
            }
            uncorrelated += deal.dealId
            emit(LifecycleEvent.HistoryCorrelationMiss(deal.dealId.value, transfers.size, refetched = false))
            return null
        }
        // No trade id. A transfer can only exist if Steam either accepted the offer or no longer tells us
        // about it at all — anything else is provably pre-transfer and must not cost a deal read.
        if (offer != null && !TransferCorrelation.isTransferDue(offer.state)) return null
        deal.assetId?.let { key ->
            TransferCorrelation.select(transfers, key)?.let { return it }
            uncorrelated += deal.dealId
            emit(LifecycleEvent.HistoryCorrelationMiss(deal.dealId.value, transfers.size, refetched = false))
            return null
        }
        val cached = assetIdCache[deal.dealId] ?: lookupAssetId(deal.dealId)
        cached?.let { key -> TransferCorrelation.select(transfers, key)?.let { return it } }
        // Only re-key a value we actually had: a lookup that just failed is already retried next tick.
        val refetched = cached != null && assetIdRefetched.add(deal.dealId)
        if (refetched) {
            lookupAssetId(deal.dealId, force = true)
                ?.takeIf { it != cached }
                ?.let { key -> TransferCorrelation.select(transfers, key)?.let { return it } }
        }
        uncorrelated += deal.dealId
        emit(LifecycleEvent.HistoryCorrelationMiss(deal.dealId.value, transfers.size, refetched))
        return null
    }

    /**
     * The deal's history join key, memoised for the loop instance. The failure branch is **named**: it used
     * to be swallowed whole (`runCatching { … }.getOrNull()`), and since this one read feeds every
     * history-watched deal, a renamed or absent field on the deal snapshot took the whole axis dark at once
     * with nothing anywhere to say so.
     *
     * [force] re-reads a key that is already memoised (the re-key path). The cache is only ever *written* on
     * success, so a failed re-read leaves the previous key in place rather than emptying the cache.
     */
    private suspend fun lookupAssetId(dealId: DealId, force: Boolean = false): AssetId? {
        if (!force) assetIdCache[dealId]?.let { return it }
        return runCatching { marketplace.getDeal(dealId).assetId }
            .onFailure { emit(LifecycleEvent.DealLookupFailed(dealId.value, it.redactedSummary())) }
            .getOrNull()
            ?.also { assetIdCache[dealId] = it }
    }

    private suspend fun persistReported(reports: List<TradeStatusReport>, base: Map<DealId, ReportedStatus>) {
        if (reports.isEmpty()) return
        val updates = mutableMapOf<DealId, ReportedStatus>()
        val offers = trackedDeals.associate { it.dealId to it.steamOfferId }
        for (report in reports) {
            val stored = updates[report.dealId] ?: base[report.dealId] ?: ReportedStatus()
            // Filled only when missing: an entry that names another offer is reset by [startOverForNewOffers], not here.
            val current = if (stored.offerId == null) stored.copy(offerId = offers[report.dealId]) else stored
            updates[report.dealId] = when (report.source) {
                TradeStatusSource.OFFER -> current.copy(lastOfferCode = report.steamStatusCode)
                TradeStatusSource.HISTORY -> current.copy(
                    lastHistoryCode = report.steamStatusCode,
                    // Sticky, and only ever set by an ACCEPTED report: this is what ends the attribution
                    // retry loop, so it must mean "the backend has the actor", not "we once found one".
                    historyInitiatorReported = current.historyInitiatorReported || report.reversalInitiatorSteamId != null,
                    // Same contract for the settlement window: sticky, and set only by an accepted report,
                    // because it is what stops the loop re-asserting a window the backend already holds.
                    historySettlementReported = current.historySettlementReported || report.settlementTime != null,
                )
            }
        }
        if (updates.isNotEmpty()) progress.recordReported(updates)
    }

    /**
     * The polling path's transfer-axis gate, now delegating to the domain's [watches] so the axis-to-`watch`
     * mapping is stated once. `TrackerTick` needs the same mapping for the proof gate, and two copies of it
     * is how the offer axis came to be polled for every deal while only the proof side knew about `watch`.
     */
    private val TrackedDeal.watchesHistory: Boolean
        get() = watches(TradeStatusSource.HISTORY)

    private fun Directive.outcome(status: DirectiveStatus, steamOfferId: String? = null, error: String? = null): DirectiveOutcome =
        DirectiveOutcome(
            directiveId = directiveId,
            action = action,
            status = status,
            dealId = dealId,
            steamOfferId = steamOfferId?.let { com.dmarket.p2p.tracker.model.OfferId(it) },
            error = error,
        )
}

/** [runCatching] that lets a cancellation through: a stopped cycle is no failure to report or to throttle on. */
private inline fun <T> runCatchingUnlessCancelled(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
