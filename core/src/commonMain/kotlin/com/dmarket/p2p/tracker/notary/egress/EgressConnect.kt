package com.dmarket.p2p.tracker.notary.egress

import io.ktor.http.Url

/**
 * Checks a Worker frontend URL as steam-provenance's `connectEgressNotary` does (`client-wasm/ts/src/egress.ts`):
 * WSS only (WS on loopback alone), no userinfo, query or fragment. There is no fallback to a direct notary. The
 * error names the rule, never the URL.
 */
internal fun checkEgressUrl(url: String) {
    val parsed = runCatching { Url(url) }.getOrNull()
    val ok =
        parsed != null &&
            (parsed.protocol.name == "wss" || (parsed.protocol.name == "ws" && parsed.host in LOOPBACK_HOSTS)) &&
            parsed.user == null &&
            parsed.password == null &&
            // Raw characters, not the parsed parts: Ktor drops an empty `?` or `#`.
            !url.contains('?') &&
            !url.contains('#')
    require(ok) { "egress URL requires WSS without credentials, query or fragment (WS is loopback-only)" }
}

/**
 * The subprotocols to offer the Worker: the frontend's marker and the user's DMarket token as `bearer.<token>`
 * (the same token the direct notary takes). The Worker refuses an anonymous upgrade with 401; its own service
 * credential never reaches the client. The error never carries the token.
 */
internal fun egressSubprotocols(token: String): List<String> {
    require(token.isNotEmpty() && token.all { it in '!'..'~' && it != ',' }) { "invalid egress user token" }
    return listOf(Egress.SUBPROTOCOL, "bearer.$token")
}

private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "[::1]", "localhost")
