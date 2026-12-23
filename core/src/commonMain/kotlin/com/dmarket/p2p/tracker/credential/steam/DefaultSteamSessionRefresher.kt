package com.dmarket.p2p.tracker.credential.steam

import com.dmarket.p2p.tracker.client.HttpStatusException
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.steam.SteamSessionCookie
import com.dmarket.p2p.tracker.net.SteamHosts
import com.dmarket.p2p.tracker.port.SessionRefreshOutcome
import com.dmarket.p2p.tracker.port.SteamSessionRefusedException
import com.dmarket.p2p.tracker.port.WebCookie
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import com.dmarket.p2p.tracker.port.steam.SteamSessionRefresher
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionGateway
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import com.dmarket.p2p.tracker.runtime.RateLimitBackoff
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The single, platform-agnostic Steam web-session keep-alive algorithm. Every platform shares this;
 * only the [SteamWebSessionGateway] differs (web: `chrome.cookies` + `window.fetch`; mobile: the core's
 * cookie store + Ktor). It never reads the value of the durable `steamRefresh_steam` token (the gateway
 * sends it to `login.steampowered.com` only); with [expiredRemint] (mobile) it asks the gateway whether
 * that cookie exists. It lets Steam re-mint `steamLoginSecure`, one **audience-scoped** cookie per Steam
 * web domain.
 *
 * Steps (mirrors the original web flow, now shared + unit-testable):
 * 1. **Self-gate** — if the current community `steamLoginSecure` still has more than [gateHeadroom] of
 *    life, report [SessionRefreshOutcome.NOT_NEEDED] (nothing else — no cookie writes).
 * 2. **Re-mint** — `POST …/jwt/ajaxrefresh` with `redir=<domain>` as a FORM FIELD, once per Steam web
 *    domain (the gateway attaches the live session, incl. the durable refresh cookie); each response is
 *    parsed by [SteamRefreshResponseParser]. The shape matters: Steam answers the same request sent as a
 *    GET query string with `{"success":false,"error":8}` (InvalidParam), measured back-to-back against
 *    the POST on one live session — the GET failed, the POST succeeded. Every reference client, and
 *    Steam's own login page, POSTs the form.
 * 3. **settoken** — POST `{steamID,nonce,auth}` to the endpoint Steam named for that domain (`login_url`,
 *    allow-listed); Steam re-`Set-Cookie`s a fresh, domain-scoped `steamLoginSecure`, which the gateway's
 *    store picks up, and answers `{"result":1}` when it accepted the transfer.
 * 4. **Verify** — re-read the community `steamLoginSecure`; report [SessionRefreshOutcome.REFRESHED]
 *    only if its embedded access-token now clears [gateHeadroom]; otherwise [SessionRefreshOutcome.FAILED].
 *
 * **This class never writes a Steam cookie on the web path.** Steam's `steamLoginSecure` is
 * audience-scoped per domain (community `aud=web:community`, store `aud=web:store` — which is *why*
 * `ajaxrefresh` returns a per-domain `transfer_info[]` and `settoken` is POSTed per domain), so copying
 * one domain's token onto another writes a wrong-audience cookie the page can't repair. Each domain's
 * cookie is populated *only* by that domain's own `settoken` `Set-Cookie` response, landing in the
 * gateway's store. `writeSessionCookie` remains solely for the native mint path (Android/iOS), where
 * the platform builds its own cookie.
 *
 * The `ajaxrefresh` URL is built here; the `settoken` URLs are read from its response (`login_url`, or
 * `transfer_info[]`) but are constrained to a fixed Steam-domain allowlist before the session-transfer
 * secrets are POSTed to them, so a poisoned response cannot redirect them off Steam.
 * Best-effort: any failure is caught and returned as [SessionRefreshOutcome.FAILED]; it never throws.
 *
 * **An expired access token (mobile, [expiredRemint]).** The re-mint above works from an access token that
 * expired days ago, as long as `steamRefresh_steam` is valid: measured 2026-11-30 and 2026-12-02 on one
 * session, ≈3 and ≈5 days after its `steamLoginSecure` expired, `ajaxrefresh` answered `success:true` and
 * both `settoken` `result:1`, from the same refresh token every time. So with [expiredRemint] an expired
 * session with a `steamRefresh_steam` reads [SteamWebSessionState.NEEDS_REFRESH] and is re-minted.
 * Steam's refusal of that token (`ajaxrefresh` `success:false` for community with no temporary `error`, see
 * [SteamRefreshResponseParser.refused], or 401/403) is kept in
 * [expiredRemint] as the token's `<steamid>:<exp>`, so that token reads [SteamWebSessionState.GONE] and is
 * never offered again, in this process or the next; a new session (an import) has another `exp`. Any other
 * failure (network, 5xx, a body that is not Steam's JSON, a `settoken` that did not land) is temporary: the
 * state stays `NEEDS_REFRESH` and the re-mint is tried again after 30 s, then after 1 min. The third one Steam answered for one
 * token is kept like a refusal (owner's decision 2026-12-22). The count and the pause are stored by token
 * ([DeviceVaultKeys.STEAM_REMINT_ATTEMPTS]), so a new process goes on from them and a new token starts from zero.
 * The community's half decides: a store `ajaxrefresh` that fails after it, 401/403 included, is neither a refusal nor an
 * attempt. When the community gave a transfer, its `settoken` still goes, and the store's reason is told by [takeFailure] even
 * when the session was renewed. When it gave none, its own answer is the reason and is judged as above.
 * A failure with no HTTP answer (no network, a timeout, a cut connection) or of the cookie store only starts the pause: it
 * is no attempt, resets none and never ends the session (owner's decision 2026-12-23). A call inside the pause and a
 * cancelled one are neither.
 * Renewing a token still live but inside [gateHeadroom] uses the same attempts and pauses, a refusal included; when they
 * run out it is only not asked about any more, and is given up on, with no request, once it expires or Steam rejects it.
 * Giving up is told by [takeFailure] with [SESSION_ENDED_PREFIX].
 * Without a `steamRefresh_steam` there is nothing to re-mint from: `GONE`, and no request. An expired
 * session of another account than the caller expects is [SteamWebSessionState.OTHER_ACCOUNT] whatever its
 * cookies (owner's decision 2026-12-02), and is not re-minted. [refreshSession] takes no expected id, so
 * that rests on the caller: the mobile loop's wrong-account guard keeps such a session off the credential
 * path and drops its cached token. Before any id is known (no linked account yet) it is re-minted like the
 * user's own. Off (`null`) on the
 * web and headless, where an expired session reads `GONE` and is left to the loop's one mint per episode.
 *
 * **A live access token Steam rejects (mobile, [remintRejected]).** A session revoked server-side keeps a future `exp`,
 * so by its expiry it reads `ALIVE`. When a Steam read is refused with 401/403, the same handshake runs for it.
 * `success:false` is kept as the refusal above, so the token reads `GONE`. Without a `steamRefresh_steam` there is
 * nothing to ask: the first rejection only fails the read, and the second, at least 30 s later, reads `GONE` (owner's
 * decision 2026-12-22). These rejections are counted apart from the renewals, in the same stored value and with the same pauses.
 * It landed only when the community cookie holds another token: the store's accepted `settoken` alone brings nothing back.
 * A 401/403 of the handshake itself is temporary here, unlike for an expired token: the token may be fine and the
 * network address blocked (a VPN). As an answer it counts towards the same three attempts, with the same pauses. A renewal that
 * landed is followed by a [RateLimitBackoff] pause, per process, so a Steam that rejects every new token is not asked
 * on every cycle.
 *
 * @param gateHeadroom skip the network refresh while the session cookie has at least this much life
 *   left (default 1h) — avoids hammering `ajaxrefresh` on rapid successive refreshes.
 * @param expiredRemint the store that keeps Steam's refusal across processes; non-`null` turns on the re-mint
 *   of an expired access token (the mobile tracker passes its install store).
 */
class DefaultSteamSessionRefresher(
    private val gateway: SteamWebSessionGateway,
    private val clock: Clock,
    private val gateHeadroom: Duration = 1.hours,
    private val loginBaseUrl: String = "https://login.steampowered.com",
    private val communityBaseUrl: String = "https://steamcommunity.com",
    private val storeBaseUrl: String = "https://store.steampowered.com",
    private val sessionCookieName: String = "steamLoginSecure",
    private val sessionIdCookieName: String = "sessionid",
    private val expiredRemint: DeviceKeyValueStore? = null,
) : SteamSessionRefresher {

    /** Host of [loginBaseUrl], where `steamRefresh_steam` lives. */
    private val loginDomain = loginBaseUrl.substringAfter("://").substringBefore('/')

    /** Mobile: the pause after a [remintRejected] that landed. Per process. */
    private val landedBackoff = RateLimitBackoff(Random.Default)
    private var landedPauseUntil: Instant? = null

    private var failure: String? = null

    /**
     * Whether Steam answered the handshake that ended in [failure]. The community's half decides, since its cookie is the
     * session; `false` for no network, a timeout, a cut connection and a cookie store that failed.
     */
    private var answered = false

    override fun takeFailure(): String? = failure.also { failure = null }

    /**
     * One settoken POST: the endpoint plus the exact form to send it (see [handshake]).
     *
     * `internal` rather than `private` only so the redaction below is directly testable.
     */
    internal data class SetTokenJob(val url: String, val form: Map<String, String>) {
        /**
         * Redacted: [form] is the settoken payload, so it carries `nonce`, `auth`, `sessionid` and — worst
         * of all — `prior`, the **live** `steamLoginSecure` access token. A generated `toString()` prints
         * every one of them. The field NAMES are kept: which fields Steam echoed back is the actual
         * diagnosis for a rejected transfer.
         */
        override fun toString(): String = "SetTokenJob(url=$url, form=<redacted ${form.size} fields: ${form.keys.sorted()}>)"
    }

    override suspend fun refreshSession(force: Boolean): SessionRefreshOutcome =
        runCatching { expiredRemint?.let { refreshOrRemint(force, it) } ?: doRefresh(force) }.getOrElse {
            failure = it.message
            SessionRefreshOutcome.FAILED
        }

    /**
     * One cookie-store lookup, no network: classify the community session by the **embedded** token's
     * expiry against the same [gateHeadroom] step 1 self-gates on, so a caller can both trust a cached
     * credential and know when to call [refreshSession] (see [SteamSessionRefresher.sessionState]).
     *
     * An unreadable value counts as [SteamWebSessionState.NEEDS_REFRESH] — the same "fall through to a
     * re-mint attempt" that step 1 does — while an already-expired one is [SteamWebSessionState.GONE]
     * (without [expiredRemint]; with it, see [expiredState]). Fails open to [SteamWebSessionState.ALIVE].
     *
     * With an [expectedSteamId] the same read also answers *whose* session it is: the cookie carries the
     * steamid in front of the token (the id this class already prefers for the settoken form, see
     * [requestSetTokenJobs]), so a live session belonging to another account is reported as
     * [SteamWebSessionState.OTHER_ACCOUNT] rather than a healthy `ALIVE`. Identity is judged **before** the
     * unreadable-value bail, since the steamid half survives a token half this cannot parse: the caller acts
     * on that identity, so an unrelated parse failure must not hide an account switch behind a verdict that
     * says "your cache is fine".
     */
    override suspend fun sessionState(expectedSteamId: SteamId?): SteamWebSessionState = runCatching {
        val value = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)?.value
            ?: return@runCatching SteamWebSessionState.GONE
        // The whole cookie, not just its expiry: the steamId in front of the token is the ONLY zero-network
        // evidence of *whose* session this is, and after a re-login as another account it is the only thing
        // that has changed — the cookie is freshly minted and reads perfectly healthy either way.
        val cookie = SteamSessionCookie.parse(value)
        if (cookie == null) {
            // Unparseable: no expiry to judge, so this falls through to a re-mint attempt exactly as step 1
            // does — but identity is judged FIRST when it is still legible. The two halves fail
            // independently: the steamid in front of the separator survives a token half this parse cannot
            // read (a Steam JWT shape change, a truncated value), and the caller acts on that identity, so an
            // unrelated parse failure must not answer "your cached credential is fine". Requires a real
            // steamid — the separator present and an all-digit prefix — so a wholly malformed value is still
            // never read as a switch (identity unknown is not a switch).
            val steamId = value.steamIdPrefixOrNull()
            return@runCatching if (expectedSteamId != null && steamId != null && steamId != expectedSteamId.value) {
                SteamWebSessionState.OTHER_ACCOUNT
            } else {
                SteamWebSessionState.NEEDS_REFRESH
            }
        }
        val secondsLeft = cookie.expiresAt.epochSeconds - clock.now().epochSeconds
        when {
            // Without expiredRemint an expired session is gone and belongs to nobody, so liveness is judged first;
            // with it, expiredState judges identity first.
            secondsLeft <= 0 -> expiredState(cookie, expectedSteamId)
            // Identity outranks the renewal window: renewing somebody else's session buys the caller
            // nothing, and the credential it is holding is wrong whichever side of the headroom we are on.
            // Only judged when the caller supplied an id, so we never claim a switch on an unknown identity.
            expectedSteamId != null && cookie.steamId != expectedSteamId -> SteamWebSessionState.OTHER_ACCOUNT
            // A live token Steam rejected and refused to renew ([remintRejected]).
            isRefused(cookie) -> SteamWebSessionState.GONE
            secondsLeft <= gateHeadroom.inWholeSeconds -> SteamWebSessionState.NEEDS_REFRESH
            else -> SteamWebSessionState.ALIVE
        }
    }.getOrDefault(SteamWebSessionState.ALIVE)

    override suspend fun sessionSteamId(): SteamId? = runCatching {
        val value = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)?.value ?: return@runCatching null
        SteamSessionCookie.parse(value)?.steamId ?: value.steamIdPrefixOrNull()?.let(::SteamId)
    }.getOrNull()

    // ---- private -----------------------------------------------------------------------------------

    /**
     * An expired session: [SteamWebSessionState.GONE] without [expiredRemint]. With it: another account's is
     * [SteamWebSessionState.OTHER_ACCOUNT] (no cookie or store read beyond this one), else `GONE` without a
     * `steamRefresh_steam` or once Steam refused this token, else [SteamWebSessionState.NEEDS_REFRESH].
     */
    private suspend fun expiredState(cookie: SteamSessionCookie, expectedSteamId: SteamId?): SteamWebSessionState {
        if (expiredRemint == null) return SteamWebSessionState.GONE
        return when {
            expectedSteamId != null && cookie.steamId != expectedSteamId -> SteamWebSessionState.OTHER_ACCOUNT
            !hasRefreshCookie() || isRefused(cookie) -> SteamWebSessionState.GONE
            else -> SteamWebSessionState.NEEDS_REFRESH
        }
    }

    /**
     * [doRefresh] on mobile ([expiredRemint]). An unreadable session and a missing one are renewed or minted as before (a
     * missing one only with a `steamRefresh_steam`). A live one inside [gateHeadroom] and an expired one share the token's
     * attempts and pauses; only an expired one is given up on ([keepRefusal]), a live one is just not asked about any more.
     */
    private suspend fun refreshOrRemint(force: Boolean, refusals: DeviceKeyValueStore): SessionRefreshOutcome {
        val value = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)?.value
        val cookie = value?.let { SteamSessionCookie.parse(it) }
        if (cookie != null && isRefused(cookie)) return SessionRefreshOutcome.NOT_LOGGED_IN
        if (value != null && cookie == null) return doRefresh(force)
        if (!force && clearsGate(value)) return SessionRefreshOutcome.NOT_NEEDED
        val live = cookie != null && cookie.expiresAt.epochSeconds > clock.now().epochSeconds
        // Not an attempt: counted, it would make the first rejection of this token by a read the second one.
        if (!hasRefreshCookie()) return if (live) SessionRefreshOutcome.FAILED else SessionRefreshOutcome.NOT_LOGGED_IN
        if (cookie == null) return doRefresh(force)
        spentAttempts(refusals, cookie)?.let {
            return if (live) SessionRefreshOutcome.FAILED else keepRefusal(refusals, cookie, it.reason)
        }
        if (inPause(refusals, cookie)) return SessionRefreshOutcome.FAILED
        var refusal: String? = null
        val outcome = try {
            doRefresh(force) { refusal = RENEWAL_REFUSED }
        } catch (e: SteamSessionRefusedException) {
            refusal = refusal ?: e.message ?: RENEWAL_REFUSED
            answered = true
            SessionRefreshOutcome.NOT_LOGGED_IN
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message
            if (e.isSteamsAnswer()) answered = true
            SessionRefreshOutcome.FAILED
        }
        if (outcome == SessionRefreshOutcome.REFRESHED || outcome == SessionRefreshOutcome.NOT_NEEDED) return outcome
        // Whatever the store's half did after it, the refusal is the reason.
        refusal?.let { failure = it }
        return when {
            live -> countFailure(refusals, cookie, limit = null)
            refusal != null -> keepRefusal(refusals, cookie, refusal)
            else -> countFailure(refusals, cookie, MAX_ATTEMPTS)
        }
    }

    override suspend fun remintRejected(rejectedToken: String): SessionRefreshOutcome = try {
        expiredRemint?.let { remintRejected(rejectedToken, it) } ?: SessionRefreshOutcome.NOT_NEEDED
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failure = e.message
        SessionRefreshOutcome.FAILED
    }

    private suspend fun remintRejected(rejectedToken: String, refusals: DeviceKeyValueStore): SessionRefreshOutcome {
        val cookie = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)?.value?.let { SteamSessionCookie.parse(it) }
        // The session has moved on since: the refusal is not about it.
        if (cookie == null || cookie.accessToken != rejectedToken) return SessionRefreshOutcome.NOT_NEEDED
        if (isRefused(cookie)) return SessionRefreshOutcome.NOT_LOGGED_IN
        spentAttempts(refusals, cookie)?.let { return keepRefusal(refusals, cookie, it.reason) }
        if (inPause(refusals, cookie)) return SessionRefreshOutcome.FAILED
        if (!hasRefreshCookie()) {
            failure = "Steam rejected the token and there is no refresh cookie"
            answered = true
            return countFailure(refusals, cookie, MAX_REJECTIONS_WITHOUT_REFRESH_COOKIE, rejection = true)
        }
        landedPauseUntil?.let { if (clock.now() < it) return SessionRefreshOutcome.FAILED }
        var refused = false
        val outcome = try {
            doRefresh(force = true, rejectedToken = rejectedToken) { refused = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The store's half failed after the community's refusal: the refusal stands.
            failure = e.message
            if (e.isSteamsAnswer()) answered = true
            SessionRefreshOutcome.FAILED
        }
        return when {
            outcome == SessionRefreshOutcome.REFRESHED -> {
                landedPauseUntil = clock.now() + landedBackoff.refused(retryAfterSeconds = null)
                outcome
            }
            refused -> keepRefusal(refusals, cookie, RENEWAL_REFUSED)
            else -> countFailure(refusals, cookie, MAX_ATTEMPTS)
        }
    }

    /** Gives this token up: it reads `GONE` from now on, and [failure] says so ([SESSION_ENDED_PREFIX]). */
    private suspend fun keepRefusal(refusals: DeviceKeyValueStore, cookie: SteamSessionCookie, reason: String?): SessionRefreshOutcome {
        refusals.set(DeviceVaultKeys.STEAM_REMINT_REFUSED, refusalKey(cookie))
        failure = SESSION_ENDED_PREFIX + (reason ?: "the renewals failed")
        return SessionRefreshOutcome.NOT_LOGGED_IN
    }

    /** Whether this very token is given up on: Steam refused to renew it, or the attempts ran out (mobile; always `false` without [expiredRemint]). */
    private suspend fun isRefused(cookie: SteamSessionCookie): Boolean =
        expiredRemint?.get(DeviceVaultKeys.STEAM_REMINT_REFUSED) == refusalKey(cookie)

    /**
     * One more failure for this token, for the reason in [failure]: an attempt only when Steam [answered], a pause either way.
     * The [limit]th attempt is kept as a refusal (`null`: only counted). A [rejection] of a read with no `steamRefresh_steam`
     * is no attempt: it has its own count and its own [limit].
     */
    private suspend fun countFailure(
        store: DeviceKeyValueStore,
        cookie: SteamSessionCookie,
        limit: Int?,
        rejection: Boolean = false,
    ): SessionRefreshOutcome {
        val last = attempts(store, cookie)
        val count = (last?.count ?: 0) + if (answered && !rejection) 1 else 0
        val rejections = (last?.rejections ?: 0) + if (rejection) 1 else 0
        if (answered && limit != null && (if (rejection) rejections else count) >= limit) return keepRefusal(store, cookie, failure)
        val attempts = "$count:${(last?.failures ?: 0) + 1}:${clock.now().toEpochMilliseconds()}:$rejections:${failure.orEmpty()}"
        store.set(DeviceVaultKeys.STEAM_REMINT_ATTEMPTS, "${refusalKey(cookie)}:$attempts")
        return SessionRefreshOutcome.FAILED
    }

    /** Whether the pause after this token's last failure still runs; a clock set back ends it. */
    private suspend fun inPause(store: DeviceKeyValueStore, cookie: SteamSessionCookie): Boolean {
        val last = attempts(store, cookie) ?: return false
        val pause = if (last.failures == 1) FIRST_PAUSE else MAX_PAUSE
        return clock.now().toEpochMilliseconds() - last.at in 0 until pause.inWholeMilliseconds
    }

    /** This token's attempts when none is left: renewals inside [gateHeadroom] used them up while it was still live. */
    private suspend fun spentAttempts(store: DeviceKeyValueStore, cookie: SteamSessionCookie): Attempts? =
        attempts(store, cookie)?.takeIf { it.count >= MAX_ATTEMPTS }

    /**
     * A token's attempts ([count]: renewals Steam answered), its [rejections] with no refresh cookie, all its [failures], and the
     * epoch millis and the reason of the last one.
     */
    private class Attempts(val count: Int, val failures: Int, val at: Long, val rejections: Int, val reason: String?)

    /** This token's failures; `null` when it has none. */
    private suspend fun attempts(store: DeviceKeyValueStore, cookie: SteamSessionCookie): Attempts? {
        val stored = store.get(DeviceVaultKeys.STEAM_REMINT_ATTEMPTS) ?: return null
        val token = refusalKey(cookie) + ":"
        if (!stored.startsWith(token)) return null
        val parts = stored.removePrefix(token).split(':', limit = 4)
        val count = parts[0].toIntOrNull() ?: return null
        val failures = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val at = parts.getOrNull(2)?.toLongOrNull() ?: return null
        val rest = parts.getOrNull(3).orEmpty()
        // A value stored before rejections had their own count has the reason right here.
        val rejections = rest.substringBefore(':').toIntOrNull()
        val reason = if (rejections == null) rest else rest.substringAfter(':')
        return Attempts(count, failures, at, rejections ?: 0, reason.ifEmpty { null })
    }

    /** Whether `steamRefresh_steam` is in the store; its value is never read here. */
    private suspend fun hasRefreshCookie(): Boolean = gateway.readCookie(loginDomain, REFRESH_COOKIE) != null

    /** The token, not the cookie value: `<steamid>:<exp>` names it without the access token in storage. */
    private fun refusalKey(cookie: SteamSessionCookie): String = "${cookie.steamId.value}:${cookie.expiresAt.epochSeconds}"

    /**
     * @param rejectedToken a token Steam rejects: a community cookie that still holds it is not refreshed.
     * @param onCommunityRefused called when the community `ajaxrefresh` refuses ([SteamRefreshResponseParser.refused]).
     */
    private suspend fun doRefresh(
        force: Boolean = false,
        rejectedToken: String? = null,
        onCommunityRefused: () -> Unit = {},
    ): SessionRefreshOutcome {
        // Before the first cookie read: one that throws is no answer of Steam's.
        answered = false

        // 1. Self-gate on the EMBEDDED access-token's expiry — the real ~24h session life — NOT the
        // cookie's browser `expirationDate`. Steam persists `steamLoginSecure` with a far-future
        // browser expiry (months out) while rotating the short-lived access token inside it, so
        // gating on the browser expiry would skip the re-mint forever and report NOT_NEEDED even for
        // a long-dead / logged-out session. An unparseable value falls through to a re-mint attempt.
        //
        // [force] skips the gate entirely: the caller has established there is no usable session and is
        // asking Steam to mint one from the durable credential. Everything below is identical — the
        // handshake carries whatever the platform's cookie jar holds, and with no session cookie there is
        // simply no `prior` token to echo and no cookie steamId to prefer.
        val current = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)
        if (!force && clearsGate(current?.value)) return SessionRefreshOutcome.NOT_NEEDED

        // An older, untold reason is not this handshake's.
        failure = null

        // 2 + 3. Let Steam re-mint, then push the per-domain settoken calls. Each settoken response's
        // Set-Cookie lands the fresh, domain-scoped cookie in the gateway's store directly.
        val jobs = requestSetTokenJobs(current, onCommunityRefused)
        if (jobs.isEmpty()) {
            failure = failure ?: "ajaxrefresh gave no transfer"
            return SessionRefreshOutcome.NOT_LOGGED_IN
        }
        // Steam answers each transfer with an EResult. If every one was rejected the session did not come
        // back, and saying so here is more truthful than inferring it from a cookie read that could race a
        // concurrent login in another tab.
        val rejections = jobs.map { postSetToken(it) }
        // Community's job comes first, and its cookie is the one verified below.
        val community = rejections.first()
        if (community?.answered == true) answered = true
        val rejection = community?.let { "settoken not accepted: ${it.reason}" }
        if (rejections.none { it == null }) {
            failure = rejection
            return SessionRefreshOutcome.FAILED
        }

        // 4. Verify the re-mint actually landed: only REFRESHED if the community cookie now clears the
        // gate. A silently-rejected settoken (e.g. an anti-CSRF Origin 403) leaves the cookie stale →
        // FAILED, so the caller surfaces re-login honestly instead of trusting a no-op "REFRESHED".
        val refreshed = gateway.readCookie(COMMUNITY_DOMAIN, sessionCookieName)
        val stillRejected = rejectedToken != null && refreshed?.let { SteamSessionCookie.parse(it.value) }?.accessToken == rejectedToken
        if (clearsGate(refreshed?.value) && !stillRejected) return SessionRefreshOutcome.REFRESHED
        if (rejection == null) answered = true
        failure = rejection ?: "settoken accepted but the session cookie did not move"
        return SessionRefreshOutcome.FAILED
    }

    /**
     * The `steamid64` half of a `steamLoginSecure` value, or `null` when this value carries no legible one.
     * Used only by [sessionState]'s unparseable-token branch, where [SteamSessionCookie.parse] has already
     * refused the value as a whole; "legible" is deliberately strict (separator present, digits only) so an
     * arbitrary malformed value can never be mistaken for somebody else's account.
     */
    private fun String.steamIdPrefixOrNull(): String? {
        val separator = listOf(SEPARATOR_ENCODED, SEPARATOR_RAW)
            .map { indexOf(it, ignoreCase = true) }
            .filter { it > 0 }
            .minOrNull()
            ?: return null
        return substring(0, separator).takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    /** True if [cookieValue] parses to a `steamLoginSecure` whose embedded token clears [gateHeadroom]. */
    private fun clearsGate(cookieValue: String?): Boolean {
        val tokenExpiry = cookieValue?.let { SteamSessionCookie.parse(it)?.expiresAt?.epochSeconds } ?: return false
        return tokenExpiry - clock.now().epochSeconds > gateHeadroom.inWholeSeconds
    }

    private suspend fun requestSetTokenJobs(currentCookie: WebCookie?, onCommunityRefused: () -> Unit): List<SetTokenJob> {
        // Prefer the steamId from the existing cookie (no JSON-number precision risk); else the response's.
        val parsedCookie = currentCookie?.let { SteamSessionCookie.parse(it.value) }
        val cookieSteamId = parsedCookie?.steamId?.value
        val priorToken = parsedCookie?.accessToken
        val sessionId = gateway.readCookie(COMMUNITY_DOMAIN, sessionIdCookieName)?.value
        // ONE handshake per Steam web domain. `ajaxrefresh` answers for the requested `redir` domain only,
        // and Steam's session cookies are audience-scoped per domain (`web:community` vs `web:store`), so a
        // transfer minted for community must never be POSTed at store — it would write a wrong-audience
        // cookie the page cannot repair. This is the same reason the response carries `login_url`.
        val community = handshake(communityBaseUrl, cookieSteamId, priorToken, sessionId, onCommunityRefused)
        if (community.isEmpty()) answered = true
        val store = try {
            handshake(storeBaseUrl, cookieSteamId, priorToken, sessionId, onCommunityRefused)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Mobile: the community's cookie is the session, so its answer decides. Without its transfer that answer is the reason.
            if (expiredRemint == null) throw e
            if (community.isNotEmpty()) failure = "store: ${e.message ?: e::class.simpleName}"
            emptyList()
        }
        return community + store
    }

    /** The refresh handshake for one `redir` domain: POST `ajaxrefresh`, turn the answer into settoken jobs. */
    private suspend fun handshake(
        redir: String,
        cookieSteamId: String?,
        priorToken: String?,
        sessionId: String?,
        onCommunityRefused: () -> Unit,
    ): List<SetTokenJob> {
        // POST with `redir` as a FORM FIELD — the shape Steam's own login page and every reference client
        // use. Sending it as a GET query string is answered `{"success":false,"error":8}` (InvalidParam),
        // measured back-to-back against this call on one live session: the GET failed, the POST succeeded.
        val body = gateway.postFormWithSession("$loginBaseUrl$REFRESH_PATH", mapOf(REDIR_FIELD to redir))
        if (redir == communityBaseUrl && SteamRefreshResponseParser.refused(body)) {
            failure = RENEWAL_REFUSED
            onCommunityRefused()
        }
        return when (val parsed = SteamRefreshResponseParser.parse(body)) {
            is SteamRefreshResponse.Transfers ->
                // The per-domain settoken URL is read from the (network-fetched) refresh response, so a
                // poisoned/MITM'd body could redirect the session-transfer secrets ({steamID,nonce,auth,
                // sessionid}) to an attacker host. Constrain each target to a fixed Steam-domain allowlist;
                // drop anything else rather than POST secrets to it.
                parsed.transfers
                    .filter { isAllowedSetTokenHost(it.url) }
                    .map { transfer ->
                        SetTokenJob(
                            transfer.url,
                            buildMap {
                                put("steamID", cookieSteamId ?: parsed.steamId)
                                put("nonce", transfer.nonce)
                                put("auth", transfer.auth)
                                sessionId?.let { put(sessionIdCookieName, it) }
                            },
                        )
                    }

            is SteamRefreshResponse.Flat -> {
                // Steam names the settoken endpoint this transfer is scoped to; honour it when it is a Steam
                // host, else fall back to the redir domain's own path.
                //
                // BOTH are allow-listed, for different reasons. The named URL arrives over the network, so a
                // poisoned body must not be able to redirect the transfer secrets ({steamID, nonce, auth,
                // sessionid}) to an attacker host. The fallback is built from the CONFIGURED redir, so a
                // non-Steam base — a bad remote config, or a direct construction that bypasses
                // SteamEndpointsConfig's guard — must not receive them either; that one was unchecked until
                // now. Keeping the fallback (rather than refusing outright on a disallowed name) is
                // deliberate: if Steam ever names a host we don't know yet, the re-mint still completes
                // against a domain we do trust instead of degrading into a spurious re-login prompt.
                val url = parsed.loginUrl?.takeIf { isAllowedSetTokenHost(it) }
                    ?: "$redir/login/settoken".takeIf { isAllowedSetTokenHost(it) }
                    ?: return emptyList()
                // Echo the WHOLE refresh response and add `prior` — the access token currently in the
                // session cookie — exactly as Steam's own page does
                // (`settoken(Object.assign(response, {prior: g_wapit}))`). Sending a hand-picked subset to
                // an endpoint this strict about shape is a guess; sending what Steam sent back is not.
                // `prior` is absent when there is no live session, which is precisely when there is no
                // prior token to name.
                val form = buildMap {
                    putAll(parsed.fields)
                    put("steamID", cookieSteamId ?: parsed.steamId)
                    priorToken?.let { put("prior", it) }
                }
                listOf(SetTokenJob(url, form))
            }

            SteamRefreshResponse.Unusable -> emptyList()
        }
    }

    /**
     * POSTs one transfer: `null` when Steam accepted it (`{"result":1}` = EResult.OK), else why not, secret-free. Steam's
     * `Set-Cookie` is the point of this call, so a rejected transfer is the difference between a session
     * that came back and one that only looks like it did — [doRefresh]'s verify catches it for the
     * community domain, but only this tells the difference between "store was rejected" and "store was
     * never asked".
     */
    private suspend fun postSetToken(job: SetTokenJob): Rejection? = try {
        val accepted = SetTokenResult.accepted(gateway.postFormWithSession(job.url, job.form))
        if (accepted) null else Rejection("Steam's answer was not result 1", answered = true)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // The mobile gateway's own messages name the failure's type and HTTP status, nothing of the request.
        Rejection(e.message ?: e::class.simpleName ?: "no answer", e.isSteamsAnswer())
    }

    private class Rejection(val reason: String, val answered: Boolean)

    /** Whether a gateway call failed on an HTTP status; the chain, since coroutines may wrap an exception in its copy. */
    private fun Throwable.isSteamsAnswer(): Boolean =
        generateSequence(this) { it.cause }.any { it is HttpStatusException || it is SteamSessionRefusedException }

    /**
     * True if [url] is an https Steam session domain the settoken secrets may be POSTed to. Exact-host
     * match (no subdomain wildcard) — deliberately strict, since this gates where the session-transfer
     * secrets are sent. One parser and one host set, shared with the config guard ([SteamHosts]), so a
     * URL cannot be judged differently in two places.
     */
    private fun isAllowedSetTokenHost(url: String): Boolean = SteamHosts.isAllowed(url, SteamHosts.WEB)

    internal companion object {
        /** The domain of the `steamLoginSecure` session cookie; also where [com.dmarket.p2p.tracker.client.steam.CookieSteamSessionScraper] reads it. */
        const val COMMUNITY_DOMAIN = "steamcommunity.com"

        /** The durable refresh cookie on the login host; only its presence is read ([expiredRemint]). */
        const val REFRESH_COOKIE = "steamRefresh_steam"

        /** The `ajaxrefresh` path and its form field for the refreshed domain; the mobile gateway takes `Origin` from it. */
        const val REFRESH_PATH = "/jwt/ajaxrefresh"
        const val REDIR_FIELD = "redir"

        /** Failed renewals of one token before it is given up on, and the pauses between them (owner, 2026-12-22). */
        private const val MAX_ATTEMPTS = 3
        private val FIRST_PAUSE = 30.seconds
        private val MAX_PAUSE = 1.minutes

        private const val MAX_REJECTIONS_WITHOUT_REFRESH_COOKIE = 2

        /**
         * How [takeFailure] starts when, and only when, the token was given up on: it reads [SteamWebSessionState.GONE] and
         * only a Steam sign-in helps. The reason follows. A failure that is tried again never starts with it. The mobile
         * apps match this text in `SteamReadFailed("session")` to report lost sessions, so it changes only with them.
         */
        const val SESSION_ENDED_PREFIX = "Steam session ended: "

        private const val RENEWAL_REFUSED = "Steam refused to renew the session"

        // The `steamid || access_token` separator, in both the forms a cookie store hands back — used only
        // to recover the steamid from a value whose token half [SteamSessionCookie.parse] could not read.
        const val SEPARATOR_ENCODED = "%7C%7C"
        const val SEPARATOR_RAW = "||"
    }
}
