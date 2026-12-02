package com.dmarket.p2p.tracker.port.steam

/**
 * What the Steam web session cookie says about the session behind it, judged from the **embedded**
 * access token's expiry rather than the cookie's presence or its browser `expirationDate` (Steam
 * persists the cookie months out while rotating the short-lived token inside it, so both of those read
 * "fine" for a session that is long dead).
 *
 * This is what lets the keep-alive run on the *session's* own clock: see
 * [SteamSessionRefresher.sessionState].
 */
enum class SteamWebSessionState {
    /** The session has comfortably more life than the refresher's headroom — nothing to do. */
    ALIVE,

    /**
     * The session is still usable but inside the refresher's headroom (or its token is unreadable), so
     * this is the window in which it must be renewed. Renewal is retried on every cycle in this window:
     * each attempt is a real chance, and the window itself bounds the retries. On mobile also an expired
     * token of the expected account with `steamRefresh_steam` that Steam has not refused: re-minted, after a
     * temporary failure on a backoff (30 s doubling to 10 min).
     */
    NEEDS_REFRESH,

    /**
     * The session is perfectly healthy — but it belongs to a **different Steam account** than the
     * credential the caller is asking about. On mobile also an expired session of another account, whatever its
     * cookies: it is not re-minted, and only this verdict is kept of it.
     *
     * Its own state rather than a flavour of [GONE] or [NEEDS_REFRESH] because neither of their remedies
     * applies: there is nothing to renew and nothing to mint (the session is fine), and telling the user to
     * sign in would be a lie. What is wrong is the *credential*, which must be discarded and re-acquired
     * from the session now in place. Only ever reported when the caller supplies an expected id — see
     * [SteamSessionRefresher.sessionState].
     */
    OTHER_ACCOUNT,

    /**
     * There is no usable session: the cookie is absent, or its embedded token has already expired and the
     * refresher will not re-mint it. On the web every expired token reads so: the loop asks Steam for one mint
     * per episode and otherwise waits for the host's sign-in. A mobile refresher re-mints an expired token from
     * `steamRefresh_steam` (an expired one with that cookie reads [NEEDS_REFRESH]), so there `GONE` means no
     * refresh cookie, or Steam refused that token's re-mint (`success:false`, 401/403); an expired session of
     * another account reads [OTHER_ACCOUNT] there either way. No request is worth
     * spending here: the host prompts for a sign-in.
     *
     * This KDoc once said Steam answers any expired session `InvalidParam` (`{"success":false,"error":8}`) even
     * with a valid refresh cookie. The request behind that measurement is not on record; it was either the
     * `ajaxrefresh` GET query string (answered exactly so, see `DefaultSteamSessionRefresher`) or a request
     * that carried no `login.steampowered.com` cookie. The form POST with `steamRefresh_steam` re-mints a
     * token that expired ≈3 and ≈5 days earlier (measured 2026-11-30 and 2026-12-02).
     */
    GONE,
}
