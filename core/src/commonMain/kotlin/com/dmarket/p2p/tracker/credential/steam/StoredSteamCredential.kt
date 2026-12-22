package com.dmarket.p2p.tracker.credential.steam

import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Serialization DTO for persisting a [SteamCredential] in flat key-value stores such as
 * `chrome.storage.session`.
 *
 * Uses flat primitives (epoch-millisecond `Long`, plain-string Steam ID) to avoid the
 * `@Serializable` requirement on [Instant] and [SteamId]. Round-trips cleanly through
 * `kotlinx.serialization.json.Json`.
 */
@Serializable
data class StoredSteamCredential(
    val token: String,
    @SerialName("steam_id") val steamId: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
) {
    fun toDomain(): SteamCredential = SteamCredential(
        token = token,
        subjectSteamId = SteamId(steamId),
        expiresAt = Instant.fromEpochMilliseconds(expiresAtMs),
    )

    /**
     * Redacted: the Steam JWT must never reach a log line or an exception message. Serialization is
     * unaffected — the persisted JSON is generated from the properties and still carries the token,
     * which is the point of this DTO.
     */
    override fun toString(): String = "StoredSteamCredential(token=<redacted>, steamId=$steamId, expiresAtMs=$expiresAtMs)"

    companion object {
        fun from(credential: SteamCredential): StoredSteamCredential = StoredSteamCredential(
            token = credential.token,
            steamId = credential.subjectSteamId.value,
            expiresAtMs = credential.expiresAt.toEpochMilliseconds(),
        )
    }
}

/**
 * String keys used by all platform [com.dmarket.p2p.tracker.port.host.CredentialVault] implementations
 * when reading from / writing to a key-value store.
 *
 * Shared here (in `:core` commonMain rather than each `jsMain`/`jvmMain` actual) so the on-disk
 * shape is testable on the JVM.
 */
object DeviceVaultKeys {
    /** Stores the JSON-encoded [StoredSteamCredential]. */
    const val STEAM_CREDENTIAL = "steam_credential"

    /**
     * Stores the JSON-encoded per-deal last-reported Steam codes (offer/history) so the watch loop only
     * re-POSTs `/trade-events` on a *change*, across MV3 service-worker respawns. See
     * `PersistedTrackerProgressStore`.
     */
    const val TRACKER_REPORTED = "tracker_reported"

    /**
     * Stores the JSON-encoded set of handled `directive_id`s so a leased directive is executed at most
     * once (single-flight), across respawns. See `PersistedTrackerProgressStore`.
     */
    const val TRACKER_HANDLED_DIRECTIVES = "tracker_handled_directives"

    /**
     * Stores the JSON-encoded map of handled-but-unacknowledged directive outcomes (keyed by
     * `directive_id`) so a failed `/trade-actions` report can be re-sent when the backend re-leases
     * the directive; pruned once accepted. See `PersistedTrackerProgressStore`.
     */
    const val TRACKER_DIRECTIVE_OUTCOMES = "tracker_directive_outcomes"

    /**
     * Stores the JSON-encoded list of transitions the backend has answered `verified = true` for, with when
     * — so a proof it already holds is not re-minted on every cycle while the report it corroborates keeps
     * being refused (`P2P_PROOF_REQUIRED`). A re-proof is a full MPC session, so this bounds *cost*, not
     * duplicate work, and it must survive respawns or the bound does not bind: a worker restarts between
     * most cycles. Pruned when the report is accepted, when a fresh proof is refused, and when the deal
     * leaves the tracked set. See `PersistedTrackerProgressStore` and `NotaryConfig.acceptedProofTtlMs`.
     */
    const val TRACKER_ACCEPTED_PROOFS = "tracker_accepted_proofs"

    /**
     * Stores when the backend last answered `verified = false` for each transition, so a process started after the
     * refusal does not spend another notary session on it (`LoopConfig.persistRefusedProofs`, mobile). Same shape and
     * prunes as [TRACKER_ACCEPTED_PROOFS], plus an expiry of `NotaryConfig.acceptedProofTtlMs`.
     */
    const val TRACKER_REFUSED_PROOFS = "tracker_refused_proofs"

    /**
     * Stores the JSON-encoded per-deal online-decryption budgets learned from a refused proof, so the MPC
     * session that bought each lesson is spent once rather than on every wake — a worker respawns between
     * most cycles, so an in-memory-only value would be re-learned almost every time. Pruned when the deal
     * leaves the tracked set. See `PersistedTrackerProgressStore` and `OnlineBudgetLesson`.
     */
    const val TRACKER_ONLINE_BUDGETS = "tracker_online_budgets"

    /**
     * Stores the JSON-encoded per-deal standing against the backend's `prove_after` freshness mark (DMA-280):
     * the greatest mark a verified proof has satisfied, plus the retry ladder for a refused one.
     *
     * Persisted because the *demand* is not — the tracking list that carries the mark is in-memory and
     * re-presented by every heartbeat and every watch-only wake, so an in-memory satisfaction would be
     * re-armed on nearly every respawn at one full MPC session each. Written only on the backend's
     * `verified = true`, and not cleared by a forced heartbeat. Pruned when the deal leaves the tracked set.
     * Delete a row to make the client re-answer the mark on its next cycle. See
     * `PersistedTrackerProgressStore` and `ProofFreshness`.
     */
    const val TRACKER_PROVE_AFTER = "tracker_prove_after"

    /**
     * Stores the JSON-encoded list of live **deal-keyed write claims** (`create_offer` / `cancel_offer`
     * already performed or in flight per deal) so the duplicate guard survives a process death — an MV3
     * service-worker respawn, an Android process kill, an iOS relaunch. See `PersistedDealWriteClaimStore`.
     */
    const val DEAL_WRITE_CLAIMS = "tracker_deal_write_claims"

    /**
     * Stores the JSON-encoded list of **decisive transitions already reported unproven** (deal + axis +
     * Steam code), so the claim is spent once rather than once per wake. Without it an MV3 respawn would
     * re-POST the same unprovable closure on every cycle for as long as the deal lives, and the backend
     * refuses each one — it needs the claim exactly once. Pruned when the deal leaves the tracked set or
     * its report is finally accepted. See `PersistedUnprovenClaimStore`.
     */
    const val UNPROVEN_CLAIMS = "tracker_unproven_claims"

    /**
     * Stores the JSON-encoded `create_offer` back-pressure state (per-partner cooldowns after a Steam
     * rate-limit refusal, plus the surface-wide breaker) so a cooldown outlives a process death. The
     * heartbeat TTL is shorter than the MV3 idle timeout, so a worker respawns between most cycles — an
     * in-memory-only cooldown would be forgotten on every wake. See `PersistedSteamWriteThrottleStore`.
     */
    const val STEAM_WRITE_THROTTLE = "tracker_steam_write_throttle"

    /**
     * Stores the JSON-encoded list of `create_offer` leases (deal, partner, assets, when), written before each
     * `tradeoffer/new/send` so the suspicious-offer check recognises an offer this device made even before the
     * backend reports its id. Kept 24 h. See `PersistedOfferGuardStore`.
     */
    const val CREATE_LEASES = "tracker_create_leases"

    /**
     * Stores the JSON-encoded list of partners (steamid64) the user marked as trusted, so a give-only offer to them
     * is not flagged. Written by the host (`trustPartner`), never expires. See `PersistedOfferGuardStore`.
     */
    const val GUARD_TRUSTED_PARTNERS = "guard_trusted_partners"

    /**
     * Stores the JSON-encoded map of flagged offer id to the level it was reported at, so one offer is reported
     * once per level across service-worker respawns, and a cleared warning can be named. Holds the offers flagged on
     * the last scan, plus earlier ones that scan's Steam read did not list. See `PersistedOfferGuardStore`.
     */
    const val GUARD_NOTIFIED = "tracker_guard_notified"

    /**
     * Stores the epoch-millis of the last sent-offers read made for the suspicious-offer check, so it runs at most
     * once per `CadenceConfig.activeOfferIntervalMs` across respawns. See `PersistedOfferGuardStore`.
     */
    const val GUARD_SCANNED_AT = "tracker_guard_scanned_at"

    /**
     * Stores the JSON-encoded map of received offer id to the epoch-millis DMarket first answered it is not one of its
     * own, by DMarket's server clock (the reply's HTTP `Date`), so the received-offer name check's grace is not
     * restarted by a service-worker respawn nor moved by the device clock. Holds only offers the last scan's Steam read listed. See `PersistedOfferGuardStore`.
     */
    const val GUARD_NOT_OURS_SINCE = "tracker_guard_not_ours_since"

    /**
     * Stores the JSON-encoded proof-generation back-pressure state (until when proving is parked after
     * repeated failures, plus the escalation ladder) so a cooldown outlives a process death.
     *
     * Persisted for the same reason as [STEAM_WRITE_THROTTLE], and the cost it bounds is larger: every attempt
     * is a full MPC session, measured at ~30 MB uploaded to the notary, and a worker respawns between most
     * cycles — so an in-memory-only cooldown would re-spend that on every wake. All three fields in one row
     * because they are written by the same fold; splitting them makes a half-updated ladder representable.
     * See `PersistedNotaryProofThrottleStore`.
     */
    const val NOTARY_PROOF_THROTTLE = "tracker_notary_proof_throttle"

    /**
     * Stores the install-scoped persistent `device_id` (the directive-lease key) so it survives token
     * refresh / re-login / restart. See `PersistedDeviceIdStore`.
     */
    const val DEVICE_ID = "device_id"

    /**
     * Mobile: `<steamid>:<exp>` of the `steamLoginSecure` access token whose re-mint Steam refused, or whose attempts ran out,
     * so that token is not offered again in another process. Install store; erased with the account state. See
     * `DefaultSteamSessionRefresher`.
     */
    const val STEAM_REMINT_REFUSED = "steam_remint_refused"

    /**
     * Mobile: `<steamid>:<exp>:<count>:<failures>:<epoch millis of the last>:<rejections>:<its reason>`, the failures of that
     * token (`count` = renewals Steam answered, `rejections` = reads Steam rejected with no refresh cookie, each with its own
     * limit; a value without `rejections` reads as 0), so the limits, the pause between attempts and the reason outlive the process.
     * Install store; erased with the account state. See `DefaultSteamSessionRefresher`.
     */
    internal const val STEAM_REMINT_ATTEMPTS = "steam_remint_attempts"

    /**
     * Stores the epoch-millis at which the next presence heartbeat is due, so its own (`ttl_seconds`)
     * cadence survives a service-worker respawn. See `PersistedLoopStateStore`.
     */
    const val LOOP_HEARTBEAT_AT = "loop_next_heartbeat_at_ms"

    /**
     * Stores the epoch-millis until which the expedited-poll window is open, so a just-created offer's
     * fast cadence survives a service-worker respawn. See `PersistedLoopStateStore`.
     */
    const val LOOP_EXPEDITED_UNTIL = "loop_expedited_until_ms"

    /** When the sparse revert watch (`GetTradeHistory`) last ran; gates it across service-worker respawns. */
    const val LOOP_REVERT_WATCH_AT = "loop_revert_watch_at_ms"

    /** The Steam session state the last mobile heartbeat sent; a different one makes the heartbeat due. */
    const val LOOP_LAST_SENT_STEAM_SESSION = "loop_last_sent_steam_session"

    /**
     * Stores the count of consecutive heartbeat server-error failures, so a persistent outage still
     * crosses the debounce threshold when the service worker dies between retries. See
     * `PersistedLoopStateStore`.
     */
    const val LOOP_SERVER_ERROR_COUNT = "loop_server_error_count"

    /**
     * Stores whether the last cycle found no Steam web session, so the host's blocking prompt survives
     * a service-worker respawn — an in-memory flag would read as "nothing is blocking" on the first
     * wake of every respawn. See `PersistedLoopStateStore`.
     */
    const val LOOP_STEAM_SESSION_MISSING = "loop_steam_session_missing"

    /**
     * Stores whether Steam has already been asked to mint a new session during the current
     * missing-session episode, so one attempt stays one attempt across service-worker respawns.
     * See `PersistedLoopStateStore`.
     */
    const val LOOP_STEAM_MINT_ATTEMPTED = "loop_steam_mint_attempted"

    /**
     * Stores the Steam id of the **token** the last heartbeat found bound to a different DMarket account
     * (a wrong-account session), or nothing when the accounts agree.
     *
     * Persisted for the same reason as [LOOP_STEAM_SESSION_MISSING] — it is a blocking state the host
     * renders, and an in-memory-only flag reads as "nothing is blocking" on the first wake of every
     * respawn. Stored as the *id* rather than a boolean because that is what makes the verdict
     * falsifiable: a credential whose subject differs from it is evidence the account changed, which is
     * the only thing that can clear the block without a heartbeat. See `PersistedLoopStateStore`.
     */
    const val LOOP_STEAM_MISMATCH_TOKEN_ID = "loop_steam_mismatch_token_id"

    /**
     * Stores whether the credential named by [LOOP_STEAM_MISMATCH_TOKEN_ID] has already been re-acquired
     * from Steam during the current wrong-account episode, so one re-acquisition stays one across
     * service-worker respawns. See `PersistedLoopStateStore`.
     */
    const val LOOP_STEAM_MISMATCH_RECHECKED = "loop_steam_mismatch_rechecked"

    /**
     * Stores the [com.dmarket.p2p.tracker.model.TokenFingerprint] of the DMarket refresh token the server most
     * recently **refused**, so a signed-out state costs zero network across service-worker respawns.
     *
     * A fingerprint, never the token: this store is contractually non-secret. Keyed on the token rather than
     * on a boolean so the latch falsifies itself — once the jar holds a different refresh token the
     * fingerprints differ and the next attempt proceeds, with nothing needing to "clear" it.
     */
    const val LOOP_MARKETPLACE_REFRESH_REJECTED = "loop_marketplace_refresh_rejected"

    /**
     * Stores the epoch-millis of this client's last completed DMarket token refresh, so the rotation rate
     * limit survives a respawn. Without it, a storm of worker spawns is a storm of rotations of a credential
     * shared with the user's browser session.
     */
    const val LOOP_MARKETPLACE_REFRESHED_AT = "loop_marketplace_refreshed_at_ms"

    /**
     * Stores the count of consecutive DMarket refresh failures that were **not** a refusal of the token (a
     * gateway 404, a WAF 403, a 502, a timeout), so a permanently broken endpoint stops being retried once
     * per wake forever and surfaces as a connection error instead.
     */
    const val LOOP_MARKETPLACE_REFRESH_FAILURES = "loop_marketplace_refresh_failures"

    /**
     * Stores `<fingerprint>|<epochMs>` of the DMarket access token the server last refused with a 401, so a
     * revoked session is not resent on every wake after a respawn. A fingerprint, never the token.
     */
    const val LOOP_MARKETPLACE_ACCESS_REFUSED = "loop_marketplace_access_refused"
}
