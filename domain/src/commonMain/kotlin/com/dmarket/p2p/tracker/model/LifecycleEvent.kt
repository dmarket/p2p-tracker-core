package com.dmarket.p2p.tracker.model

import com.dmarket.p2p.tracker.model.steam.SuspiciousOffer

/**
 * A coarse, secret-free signal emitted at the nodal points of one tracker cycle, surfaced to a
 * [com.dmarket.p2p.tracker.port.host.EventObserver].
 *
 * **Why this exists alongside [NetworkExchange]:** the network observer can only tap the two Ktor
 * clients (Steam reads + DMarket calls). The Steam **write/inventory/scrape** actions run on raw
 * `window.fetch` (the JS engine cannot force `credentials: "include"`), so they bypass the Ktor tap.
 * These lifecycle events make those actions — and the loop's high-level progress — visible in a session
 * log without ever widening the network tap onto the raw-fetch surfaces (which would risk capturing a
 * `sessionid`/JWT from a fetch body).
 *
 * **Secret-free, and how that is enforced.** Every field here is an already-public id, an enum name, a
 * count or a boolean — with one class of exception that used to make the blanket claim false: the free-text
 * `reason` carried by [SteamReadFailed], [DirectiveReportFailed], [TradeStatusReportFailed],
 * [DealLookupFailed], [ProgressStoreFailed], [ProofFailed] and [CycleFailed]. Each is derived either from a failure — via
 * [com.dmarket.p2p.tracker.net.redactedSummary], which scrubs and length-caps — or from a **backend-supplied**
 * rejection string, which is scrubbed and capped by the same [com.dmarket.p2p.tracker.net.NetworkRedaction]
 * rules at the emitting site. That sits on top of the exceptions themselves being sanitized at the source
 * (see [com.dmarket.p2p.tracker.client.HttpStatusException] and the `exceptionsWithDebugInfo = false` posture
 * in [com.dmarket.p2p.tracker.wire.trackerJson]).
 *
 * A host may forward this stream to a warehouse, so anything added here must hold to the same standard: no
 * raw `Throwable.message`, and no unbounded string from a remote party, may ever be assigned to a field.
 */
sealed interface LifecycleEvent {
    /** One [com.dmarket.p2p.tracker.loop] cycle began. */
    data object CycleStarted : LifecycleEvent

    /** A `/heartbeat` round-trip completed; carries the backend's TTL and what it returned. */
    data class HeartbeatSent(val ttlSeconds: Int, val trackingCount: Int, val directiveCount: Int) : LifecycleEvent

    /**
     * A leased directive finished executing. [kind] = `create_offer`/`cancel_offer`/`report_inventory`.
     * [steamOfferId] is the offer a create made, or the offer a `cancel_offer` names, whatever its status; the wire JSON
     * ([toWireJson]) writes it as `null` when there is none.
     * [dealId] is the deal it acted for, when it names one, and [error] the outcome's own error text — the
     * same redacted string the directive report carries to DMarket, so no more than DMarket already sees.
     */
    data class DirectiveExecuted(
        val kind: String,
        val status: String,
        val steamOfferId: String? = null,
        val dealId: String? = null,
        val error: String? = null,
    ) : LifecycleEvent

    /**
     * A directive-outcome report (`/trade-actions` or `/inventory`) was rejected by the backend or
     * failed outright (network error, undecodable ack). Without this the loop's `runCatching` around
     * the report swallows the failure and the session log shows a "successful" directive whose lease
     * was never released. [reason] is the backend's rejection reason or the failure message.
     */
    data class DirectiveReportFailed(val kind: String, val directiveId: String, val reason: String? = null) : LifecycleEvent

    /**
     * The backend re-served an already-handled directive (our earlier `/trade-actions` report never
     * landed, so its lease expired and it was re-leased) and the stored outcome was re-*sent* — the
     * Steam write is never re-executed. [status] is the stored [DirectiveOutcome]'s status name.
     */
    data class DirectiveOutcomeResent(val kind: String, val directiveId: String, val status: String, val accepted: Boolean) :
        LifecycleEvent

    /**
     * A re-served directive was already handled but no stored outcome exists to re-send (recorded by a
     * pre-outcome-persistence version, or already pruned after an accepted report) — skipped.
     */
    data class HandledDirectiveSkipped(val kind: String, val directiveId: String) : LifecycleEvent

    /**
     * A directive this client will not execute, whatever the cause: a payload malformed for its action,
     * an action no build of this client knows, a duplicate write for a deal already claimed in the
     * batch, or a loop built with directive execution switched off entirely. [reason] separates them,
     * and it is worth reading rather than counting: only some are answered on `/trade-actions`, and
     * an unanswered one is re-leased on every heartbeat while its deal stands still.
     *
     * [kind] is the action's wire name — for an unrecognised action, the string the **backend** sent,
     * not this client's `unknown` placeholder. [dealId] is the deal a dropped offer write was for, set where a host
     * reports by deal: a write refused because offer writes are off, or not run for want of a Steam session.
     */
    data class DirectiveDropped(
        val kind: String,
        val directiveId: String,
        val reason: String,
        val dealId: String? = null,
        /**
         * The Steam offer the directive names (a `cancel_offer`'s), on every path that drops one, which tells one attempt of
         * a reused deal id from another; `null` when the directive names none (a `create_offer`). The wire JSON
         * ([toWireJson]) leaves the key out when `null`, as it does [dealId], so a host reads it as absent, not `null`.
         */
        val steamOfferId: String? = null,
    ) : LifecycleEvent

    /**
     * A non-idempotent Steam write (`create_offer` / `cancel_offer`) was **suppressed before touching
     * Steam** because this device already holds a claim on that write for that deal — the deal-keyed
     * duplicate guard ([DealWriteClaim]) firing. [phase] is the standing claim's [ClaimPhase] name
     * (`COMPLETED` → the first result was replayed to the caller; `IN_FLIGHT` → the first write is still
     * running), and [steamOfferId] is the already-created offer when there is one.
     *
     * This is the signal that a *caller* asked twice — a repeated host request or a backend re-lease under
     * a fresh `directive_id`. Without it the suppression is invisible and the duplicate request looks
     * like a normal success in the session log.
     */
    data class DuplicateWriteSuppressed(
        val kind: String,
        val dealId: String,
        val directiveId: String,
        val phase: String,
        val steamOfferId: String? = null,
    ) : LifecycleEvent

    /**
     * A completed `create_offer` claim was **released because Steam closed its offer without a trade**
     * (`ETradeOfferState` [offerState]: expired, cancelled, declined, invalid items or cancelled by second
     * factor), so the next create for [dealId] makes a new offer instead of replaying [steamOfferId].
     *
     * [trigger] says who saw it: `watch` — the deal-watch read of the tracked offer; `duplicate` — the
     * check a suppressed create makes on the claimed offer before replaying it.
     */
    data class DeadOfferClaimReleased(val dealId: String, val steamOfferId: String, val offerState: Int, val trigger: String) :
        LifecycleEvent

    /**
     * A `cancel_offer` Steam refused, after a read of its offer [steamOfferId]: [kind] is what the read says
     * (`already_inactive`, `already_traded`, `still_open`, `unread` — [com.dmarket.p2p.tracker.engine.FailedCancelKind]),
     * [offerState] the raw `ETradeOfferState` read (`null`: none). Follows the cancel's [DirectiveExecuted].
     */
    data class FailedCancelChecked(val dealId: String?, val steamOfferId: String, val kind: String, val offerState: Int?) : LifecycleEvent

    /**
     * A leased `create_offer` was **not attempted this cycle** — the create surface's own back-pressure
     * firing, not a Steam failure. [reason] names which limit deferred it (the surface or the partner is
     * cooling down after a Steam refusal, a per-partner / per-cycle cap, or the concurrent-chain limit), and
     * [retryAfterSeconds] is set when the reason is a cooldown with a known deadline. A `create_offer` or a
     * `cancel_offer` ([kind]) the account's Steam proxy kept from going out is deferred the same way.
     *
     * Nothing was written and (pending agreement with the backend) nothing was reported, so the directive is
     * simply re-leased later. Without this event that is indistinguishable from a client silently ignoring
     * its work: the observed session leased 26 creates and would have shown one write and no explanation.
     * See [com.dmarket.p2p.tracker.policy.CreateChainPlanner].
     */
    data class SteamWriteDeferred(
        val kind: String,
        val directiveId: String,
        val reason: String,
        val dealId: String? = null,
        val retryAfterSeconds: Int? = null,
        /**
         * The Steam offer the write names (a `cancel_offer`'s), which tells one attempt of a reused deal id from another;
         * `null` for a `create_offer`. The wire JSON ([toWireJson]) leaves the key out when `null`, so a create's event
         * keeps its 2.0.0-beta keys.
         */
        val steamOfferId: String? = null,
    ) : LifecycleEvent

    /**
     * A `create_offer` got no answer from Steam (a timeout, a refused connection, a failed lookup), so whether Steam
     * made the offer is unknown. Nothing is reported for it yet: the deal's claim is held, so no second create
     * starts, and later cycles look for the offer among the account's sent offers. The verdict comes as a
     * [DirectiveExecuted] — `needs_confirmation`/`success` with the offer found, or `failed` once a read shows
     * there is none. Only a loop with `LoopConfig.unansweredCreateGrace` set emits it. [error] is the redacted
     * transport failure.
     */
    data class CreateUnanswered(val dealId: String, val directiveId: String, val error: String? = null) : LifecycleEvent

    /**
     * A counterparty's `create_offer` chain **stopped early**: creates are grouped per partner and run one
     * at a time within a group, and the first failure ends that group for the cycle so the client learns a
     * refusal once instead of once per leased directive. [skipped] is how many of that chain's creates were
     * abandoned, [reason] why it stopped. Sibling chains are unaffected — that isolation is the point.
     *
     * [partnerSteamId] is a public steamid64 (the same identifier [LinkedSteamIdMismatch] already carries),
     * never a credential.
     */
    data class CreateChainStopped(val partnerSteamId: String, val directiveId: String, val reason: String, val skipped: Int) :
        LifecycleEvent

    /**
     * A Steam read axis threw and its result was substituted with an empty read for this cycle. Auth
     * failures self-heal via the refreshing read client / re-login signal; this surfaces a *persistent*
     * non-auth failure (5xx, parse error) that would otherwise produce silent no-op ticks. [axis] =
     * `offer`/`history`/`history-trade` (the single-trade fallback read), or `session` on mobile: the renewal of the
     * Steam session did not land. [reason] is the failure message; for `session` it starts with `Steam session ended: `
     * only when the session is lost and needs a Steam sign-in, and any other is tried again.
     */
    data class SteamReadFailed(val axis: String, val reason: String? = null) : LifecycleEvent

    /**
     * A deal whose `watch` includes the history axis produced **no** matching row while the account-wide
     * `GetTradeHistory` read did return rows — the asset-id join found nothing, so that deal's history axis
     * contributed no observation at all.
     *
     * This is the event whose absence made a real rollback undiagnosable: a deal whose transfer is due (the
     * offer axis says the trade was accepted) but which correlates to nothing is *anomalous*, and without a
     * signal it is indistinguishable from a deal that is merely still in flight, from a deduped code, and
     * from an aborted cycle. [rows] is how many rows the read returned; [refetched] says whether the deal's
     * cached asset id was discarded and re-read from the backend in response.
     *
     * [targeted] says the miss survived a **single-trade** read as well — the deal's trade was known by id,
     * Steam was asked about that one trade, and it still produced no row. That is a materially stronger
     * statement than a miss in the windowed read, which is satisfied by the row merely having aged out.
     */
    data class HistoryCorrelationMiss(val dealId: String, val rows: Int, val refetched: Boolean, val targeted: Boolean = false) :
        LifecycleEvent

    /**
     * The deal read that supplies the history axis's join key (`GET /p2p/deals/{id}`) failed, so the deal's
     * history axis is dark for this cycle. Previously swallowed whole — the failure and its cause were both
     * dropped, for every history-watched deal at once. [reason] is a redacted, length-capped summary.
     */
    data class DealLookupFailed(val dealId: String, val reason: String? = null) : LifecycleEvent

    /**
     * The per-deal dedup/progress store could not be read or written, so the watch pass was skipped rather
     * than run against a substituted-empty baseline (which would re-report every watched code).
     *
     * [operation] names the store call (e.g. `loadReported`). Deliberately an event and not a throw: the
     * unguarded read used to unwind the whole cycle **after** the Steam reads and before any report, leaving
     * no artifact anywhere.
     */
    data class ProgressStoreFailed(val operation: String, val reason: String? = null) : LifecycleEvent

    /**
     * The verdict of one watch pass, emitted **before** the early return an empty plan takes — so a cycle
     * that reports nothing still says *why* it reported nothing.
     *
     * [observed] is deals with at least one axis read, [historyObserved] those with a correlated transfer,
     * [uncorrelated] those whose history axis found no row, [planned] the reports about to be sent, and
     * [suppressed] the observed axes whose raw code equalled the stored baseline (i.e. ordinary dedup).
     * `planned == 0 && suppressed > 0` reads "nothing changed"; `planned == 0 && uncorrelated > 0` reads
     * "we could not see the axis at all" — the two failure modes this event exists to separate.
     *
     * [demanded] is the backend freshness marks this pass is answering
     * ([com.dmarket.p2p.tracker.engine.ProofFreshness]). Without it this event LIES on exactly the cycle
     * where it matters most: a demanded re-attestation plans no report and its unchanged code lands in
     * [suppressed], so `planned == 0 && suppressed > 0` — which the paragraph above defines as "nothing
     * changed" — would print while a money-critical MPC session ran. Required rather than defaulted, like
     * every other field here: a silent default is how a new counter goes unwired.
     */
    data class WatchSummary(
        val watched: Int,
        val observed: Int,
        val historyObserved: Int,
        val uncorrelated: Int,
        val planned: Int,
        val suppressed: Int,
        val demanded: Int,
    ) : LifecycleEvent

    /** A raw Steam status code was reported on `/trade-events`. */
    data class TradeStatusReported(val dealId: String, val source: String, val steamStatusCode: Int) : LifecycleEvent

    /**
     * A raw status report did **not** land: the batch call failed, the backend rejected this report
     * (`accepted=false`), or the response carried no result that can be matched to it.
     *
     * Its code is therefore NOT entered into the dedup baseline and will be re-detected next tick — which is
     * exactly why the failure has to be visible: a rejected or unmatched report is otherwise a silent
     * `reportsSent=0` cycle, indistinguishable from having nothing to say. [reason] is the backend's
     * rejection reason or a redacted, length-capped failure summary.
     */
    data class TradeStatusReportFailed(val dealId: String, val source: String, val steamStatusCode: Int, val reason: String? = null) :
        LifecycleEvent

    /**
     * A decisive transition's TLSN proof was generated **and** delivered to `/notary`. [verified] carries the
     * backend's verdict, and `false` is terminal: the bytes landed, the backend rejected them, and
     * resubmitting the identical proof cannot change the answer — so nothing retries it. Without this event
     * the two outcomes are indistinguishable from outside, because only the accepted one moves
     * [CycleCompleted.proofsSubmitted].
     *
     * [reason] is the backend's own rejection string, scrubbed and length-capped like every other remote text
     * on this stream. It existed on the wire and in `ProofResult` all along and was dropped one expression
     * before this event, which is why a deal that died to `"empty proof_payload"` — the backend naming the
     * exact defect — read here as an unexplained `verified=false`.
     *
     * [prover] names which implementation produced the payload: `"noop"` submits an empty one BY DESIGN (the
     * host supplied no proving context — the notary URL is non-null by default and is not the gate),
     * `"tlsn"` ran a real MPC proof. Without it the two are indistinguishable, and they call for opposite
     * responses — fix how the client is built, versus investigate the proof.
     */
    data class ProofSubmitted(
        val dealId: String,
        val source: String,
        val verified: Boolean,
        val reason: String? = null,
        val prover: String? = null,
        /**
         * Whether this proof answered a backend freshness mark rather than a status change
         * ([FreshProofDemanded]). Two reasons it has to be on the frame: `proofsSubmitted` is only
         * incremented in the verified branch, so a demand refused on a ladder reports `0` in every
         * [CycleCompleted]; and a demanded proof arrives with no accompanying report, which is otherwise the
         * signature of nothing having happened at all.
         */
        val demanded: Boolean = false,
    ) : LifecycleEvent

    /**
     * A decisive transition's proof never reached the backend — MPC generation threw, the notary handshake
     * failed, or `/notary` itself did.
     *
     * The deal's raw code is deliberately withheld from the dedup baseline so the transition is re-detected
     * next tick, which is exactly why the failure needs a voice: without one it reads as an unchanging
     * `proofsSubmitted=0` plus a [TradeStatusReported] that repeats every cycle for no stated reason — the
     * same "silent no-op tick" shape [SteamReadFailed] and [TradeStatusReportFailed] exist to break.
     *
     * [reason] is a redacted, length-capped summary, and it is the most specific signal the client can offer:
     * a browser cannot observe *why* a notary socket refused (every rejection surfaces as close 1006), so the
     * prover deliberately reports the whole class rather than guessing at a cause.
     */
    data class ProofFailed(
        val dealId: String,
        val source: String,
        val reason: String? = null,
        /** Whether the attempt answered a freshness mark — see [ProofSubmitted.demanded]. */
        val demanded: Boolean = false,
        /**
         * The proof was made and only its delivery failed (a 5xx, a timeout, the network): the notary is not at
         * fault, and the same bytes are sent again within the hour instead of a new notary session.
         */
        val undelivered: Boolean = false,
    ) : LifecycleEvent

    /**
     * The backend demanded a freshly-attested proof of this deal's trade, and this pass intends to answer it
     * (DMA-280). Emitted for every due demand **before** the mint gate, so it is on record even when the gate
     * then refuses — the [ProofSuppressed] that follows carries no mark.
     *
     * **It is the only frame in this stream that carries either wire value**, which is the whole justification
     * for a distinct event rather than a flag: an exported session log otherwise cannot answer "did the mark
     * reach this device, for which trade, and which mark" — the one question a stranded payout is investigated
     * with, and the shape of blindness this event stream has repeatedly had to be extended to break.
     * [tradeId] doubles as evidence the binding resolved to the backend's own id rather than a local
     * correlation.
     *
     * No `source`: the axis is a constant of a demand (`steam_trade_id` addresses one Steam endpoint), and the
     * frames that follow name it anyway. Not a problem signal on its own — what happened is the next frame.
     */
    data class FreshProofDemanded(val dealId: String, val tradeId: String, val proveAfter: String) : LifecycleEvent

    /**
     * A decisive transition's proof was DUE but deliberately not spent. Four reasons, and [reason] names which:
     * an identical proof was already **refused** (nothing to gain, and the report is withheld with it), one was
     * already **accepted** and is still inside its reuse window (the backend holds corroboration, so the report
     * goes out and only the MPC session is skipped), the **prover is parked** after repeated generation
     * failures (then [retryAfterSeconds] carries the deadline), or this cycle's **proving budget** is spent
     * because the next heartbeat is due. See the proof latches in
     * [com.dmarket.p2p.tracker.loop.TradeTrackerLoop], `NotaryConfig.acceptedProofTtlMs` and
     * [com.dmarket.p2p.tracker.policy.NotaryProofThrottle].
     *
     * Every reason means the deal is not moving — a transition only stays live while its report keeps being
     * refused — so this event is a problem signal in every form, not merely informational.
     *
     * The event exists because the suppression is otherwise perfectly invisible, and it is invisible in the
     * one state that looks exactly like a broken client: the backend keeps refusing the report with
     * `P2P_PROOF_REQUIRED`, the deal never settles, `proofsSubmitted` stays 0, and — unlike every other reason
     * a proof does not happen — there is no [ProofSubmitted] and no [ProofFailed] either. A reader of the
     * session log could not distinguish "we already tried and were told no" from "the prover was never
     * invoked", which are opposite findings: one is a verdict to take to the backend, the other is a client
     * bug. Diagnosing it took a browser console and a mental replay of two earlier cycles.
     *
     * Emitted every cycle the transition stays live, on purpose: it costs no network and it is the only thing
     * that says the loop is deliberately idle rather than stuck. [reason] is a fixed client-side string, not
     * remote text.
     *
     * [retryAfterSeconds] is set only for the parked-prover reason, and is the typed counterpart of
     * [SteamWriteDeferred]'s field of the same name: a host rendering "retrying in N s" must not have to parse
     * [reason] to find the number. `null` for every reason that has no deadline to report.
     */
    data class ProofSuppressed(val dealId: String, val source: String, val reason: String, val retryAfterSeconds: Int? = null) :
        LifecycleEvent

    /**
     * A status report was NOT sent this cycle because the proof for that exact transition has not verified.
     *
     * Proofs run before the reports they corroborate, because a backend enforcing `proof_required` refuses
     * the report until the proof lands — so sending it first was one guaranteed-refused round trip per cycle
     * per deal. The report is withheld, never dropped: the dedup baseline is only persisted for accepted
     * codes, so the transition is re-detected and re-attempted on the next cycle.
     *
     * The event exists because the alternative to a refused-report event is *no* event: without it a deal
     * waiting on a proof looks identical to a cycle that observed nothing, which is the single failure shape
     * this event stream has repeatedly had to be extended to break. [reason] is a fixed client-side string.
     */
    data class TradeStatusReportDeferred(val dealId: String, val source: String, val steamStatusCode: Int, val reason: String) :
        LifecycleEvent

    /**
     * A decisive transition on a `proof_required` deal was reported **without** its proof, because no proof
     * could be produced at all — no prover on this host, the prover parked, the cycle's proving budget spent.
     *
     * Not a failure, and not the same thing as [TradeStatusReportDeferred]: that one is waiting for a verdict
     * that is coming, this one is the client saying what it saw when no verdict ever will. The backend refuses
     * such a report where the place is enforced, and refusing it is the point — a refused closure is one it
     * can act on, while a closure it never hears about drifts to the deal's deadline.
     *
     * Emitted **once** per transition: the report is claimed in a persisted ledger, because a refused report
     * never enters the dedup baseline and would otherwise be re-sent on every cycle for the life of the deal.
     * A proof arriving later still sends the report again, proven.
     */
    data class TradeStatusClaimedUnproven(val dealId: String, val source: String, val steamStatusCode: Int) : LifecycleEvent

    /**
     * A cycle ended in a throw rather than a verdict. The driver still re-arms its next wake — the point of
     * the event is that an aborted cycle used to be indistinguishable from a quiet one (on web it reached
     * only the console's final-resort handler, and it took the alarm re-arm down with it). [reason] is a
     * redacted, length-capped summary.
     */
    data class CycleFailed(val reason: String? = null) : LifecycleEvent

    /** A background credential refresh resolved. [axis] = `steam`/`marketplace`. */
    data class CredentialRefreshed(val axis: String, val ok: Boolean) : LifecycleEvent

    /** A re-login is required because a session is no longer authenticated. [axis] = `steam`/`marketplace`. */
    data class ReLoginNeeded(val axis: String) : LifecycleEvent

    /**
     * A DMarket C1 call failed with a **non-401** HTTP status — the request reached the gateway but it
     * returned [statusCode] (a deterministic 4xx such as 404, or a persistent 5xx), so the cycle can't
     * complete. Distinct from [ReLoginNeeded]/missing-connection (a login problem): the token is fine,
     * DMarket itself is erroring. Surfaces a "can't reach DMarket" state instead of a silent no-op tick.
     * [endpoint] names the failing call (e.g. `heartbeat`); [statusCode] is the HTTP status — both public.
     */
    data class MarketplaceServerError(val endpoint: String, val statusCode: Int) : LifecycleEvent

    /**
     * The Steam id the backend has linked to this DMarket account ([linkedSteamId]) disagrees with the
     * Steam id of the token the client holds ([tokenSteamId]) — a wrong-account session. The loop blocks
     * all Steam activity until a later heartbeat sees them agree. Both fields are public Steam ids (the
     * host shows a "log into the correct Steam account" prompt); no credential is carried.
     */
    data class LinkedSteamIdMismatch(val linkedSteamId: String, val tokenSteamId: String) : LifecycleEvent

    /**
     * The heartbeat named no linked Steam id, and this loop requires one before it acts on Steam
     * (`LoopConfig.requireLinkedSteamId`): nothing is read from or written to Steam this cycle, while the
     * heartbeat keeps the device present. [tokenSteamId] is the public Steam id of the token held.
     */
    data class LinkedSteamIdUnknown(val tokenSteamId: String) : LifecycleEvent

    /**
     * A Steam **write** ([kind]: `create_offer` / `cancel_offer`) was refused before any request, because
     * the browser's Steam web session belongs to a different account than the token the client holds
     * ([tokenSteamId]).
     *
     * The other half of [LinkedSteamIdMismatch], on the axis that one cannot see: the write surfaces
     * authenticate with the ambient `steamLoginSecure` cookie, not with the token, so the two ids can
     * agree while the cookie is somebody else's. The signed-in account's own Steam id is deliberately
     * **not** carried — the block needs only that it is not ours, and whoever else is signed into the
     * browser is not this client's to report.
     */
    data class SteamSessionAccountMismatch(val kind: String, val tokenSteamId: String) : LifecycleEvent

    /**
     * Active Steam offers, sent or received, that give items away with no DMarket deal behind them, or whose partner
     * is a known scam account (see `com.dmarket.p2p.tracker.engine.SuspiciousOfferCheck`). The name predates received
     * offers; each offer carries its direction. Emitted once per offer and level: an offer already reported at the
     * same level is not reported again. [cleared] names offers reported earlier that a later Steam read listed and
     * the check no longer flags, so the host can take their warning down; an offer the read did not list is never
     * cleared. Only a warning for the host to show; the tracker never cancels or changes an offer. Ids only: offer
     * ids, the partner's public steamid64, asset ids.
     */
    data class SuspiciousOutgoingOffers(val offers: List<SuspiciousOffer>, val cleared: List<OfferId> = emptyList()) : LifecycleEvent

    /**
     * The mobile tracker took a wake push (contract d455888 §2.2): [type] is `wake_all` or `wake_deal`, [dealId] the
     * deal an extension's `wake_deal` names, [proveAfter] the envelope's, re-formatted (ISO-8601). [acknowledged] is
     * whether the receipt ack (`done`) went out; it is sent before the sync, and a failed one does not stop it.
     * [transactionId] is the mobile `wake_deal`'s hint, logged only; [expired] a wake past its `deadline`, dropped
     * without a sync (its one ack is then the final [WakeFinished]).
     */
    data class WakeReceived(
        val type: String,
        val dealId: String?,
        val proveAfter: String?,
        val acknowledged: Boolean,
        val wakeId: String? = null,
        val transactionId: String? = null,
        val reason: String? = null,
        val expired: Boolean = false,
    ) : LifecycleEvent

    /**
     * A wake's work ended: [outcome] (`done` | `deferred` | `failed`) and [cause] as the final ack sends them
     * ([WakeOutcomeKind.wireName], [WakeCause.wireName]); [acknowledged] whether that ack went out.
     */
    data class WakeFinished(val wakeId: String?, val outcome: String, val cause: String?, val acknowledged: Boolean) : LifecycleEvent

    /**
     * A decisive transition's proof was put off by the mobile proof gate: the device is on a metered network
     * without the user's cellular opt-in. Its report waits, unsent, until a proof runs; nothing is claimed
     * unproven. Emitted on every cycle the gate holds it. The host acks the wake's result as deferred with it once
     * that ack exists (DMA-659); [source] is the axis (`offer`, `history`).
     */
    data class ProofDeferred(val dealId: String, val source: String) : LifecycleEvent

    /**
     * A deal's proof keeps failing and its request is still held: retries go on until [deadlineMs], the deal's
     * `TrackedDeal.deadline` in epoch milliseconds (`null` when it has none). The cycle does not ask again while the
     * deal is tracked. The account's health shows the proof failing.
     */
    data class ProofFailing(val dealId: String, val deadlineMs: Long?) : LifecycleEvent

    /**
     * A 429: [surface] `marketplace` (DMarket) or `steam`, [retryAfterSeconds] its `Retry-After` when sent. The
     * cycle carries on without the refused call, as before.
     */
    data class RateLimited(val surface: String, val retryAfterSeconds: Long?) : LifecycleEvent

    /**
     * The Steam proxy this account's traffic goes through could not be reached (no connection, no answer, or a
     * `CONNECT` it refused), so nothing reaches Steam: nothing falls back to a direct connection, no create is sent
     * and none is reported failed. Emitted once when the problem starts, and once more for another proxy pushed in
     * its place that cannot be reached either; [SteamProxyRecovered] ends it.
     *
     * [dealIds] are the deals the tracker was tracking then, every one of them held back; [detail] says what failed
     * in fixed words and an error code (`ECONNREFUSED`, `HTTP 407`), never the proxy's address or credentials.
     */
    data class SteamProxyUnreachable(val dealIds: List<String>, val detail: String) : LifecycleEvent

    /**
     * A tracker that requires a Steam proxy (headless `requireSteamProxy`) holds none: nothing reaches Steam, nothing
     * goes out directly, no create is sent and none is reported failed, and a token push without a proxy is refused.
     * Emitted once when the problem starts — the first cycle or push that finds it, so right after a start — and
     * [SteamProxyRecovered] ends it, once a token is held with a proxy.
     *
     * [dealIds] are the deals the tracker was tracking then (none, before a heartbeat); [detail] is fixed words.
     */
    data class SteamProxyMissing(val dealIds: List<String>, val detail: String) : LifecycleEvent

    /**
     * The [SteamProxyUnreachable] or [SteamProxyMissing] problem is over: a connection went through the proxy, or the
     * host pushed another proxy (or, where none is required, none).
     */
    data object SteamProxyRecovered : LifecycleEvent

    /** One cycle finished; mirrors `loop.TickOutcome`. */
    data class CycleCompleted(val directivesExecuted: Int, val reportsSent: Int, val proofsSubmitted: Int, val watching: Int) :
        LifecycleEvent
}
