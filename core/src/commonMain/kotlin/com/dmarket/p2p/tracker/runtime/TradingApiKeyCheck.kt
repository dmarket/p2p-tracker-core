package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.client.HttpStatusException
import com.dmarket.p2p.tracker.client.marketplace.MarketplaceRequest
import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.client.marketplace.TradingApiAuthenticator
import com.dmarket.p2p.tracker.client.marketplace.platformEd25519Signer
import com.dmarket.p2p.tracker.model.marketplace.TradingApiKey
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.marketplace.Ed25519Signer
import com.dmarket.p2p.tracker.wire.TrackerJson
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.fromHttpToGmtDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** What DMarket says of a Trading API key. No case carries the secret key. */
sealed interface TradingApiKeyCheck {
    /** DMarket knows the key: [dmarketAccountId] is its account, [linkedSteamId] the Steam account linked to it (`null`: none). */
    data class Ok(val dmarketAccountId: String, val linkedSteamId: String?) : TradingApiKeyCheck

    /** DMarket refused the key; [reason] never quotes it. */
    data class Refused(val reason: String) : TradingApiKeyCheck

    /** DMarket could not be reached, answered 5xx or 429, or the edge in front of it answered a non-JSON error: nothing is known of the key. */
    data object Unreachable : TradingApiKeyCheck

    /** DMarket refused the signature while this host's clock is off DMarket's by more than [HeadlessTracker.MAX_CLOCK_SKEW]. */
    data object ClockSkew : TradingApiKeyCheck
}

/** Raised for a key pair that is not a key this library can sign with; names the rule, never the value. */
internal const val KEY_PAIR_RULE = "expected a hex Ed25519 key pair: a 32-byte public key and its secret"

private const val USER_PATH = "/account/v1/user"
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR = 500

/**
 * Checks a Trading API key with DMarket on its own, holding nothing: `GET /account/v1/user` signed with the key
 * itself, through [rateGuard] when one is given. Never throws for what DMarket answers (or fails to); throws
 * [IllegalArgumentException] for a pair that is not a key, naming the rule and never the value.
 *
 * A 401 is [TradingApiKeyCheck.ClockSkew] when the reply's `Date` is more than [HeadlessTracker.MAX_CLOCK_SKEW] off
 * [clock]: a refused signature says nothing about the key while the clock it was made with is off.
 */
suspend fun checkTradingApiKey(
    publicKey: String,
    secretKey: String,
    httpClient: HttpClient,
    baseUrl: String,
    clock: Clock,
    rateGuard: RateGuard? = null,
    signerFor: suspend (TradingApiKey) -> Ed25519Signer = ::platformEd25519Signer,
): TradingApiKeyCheck {
    val key = requireNotNull(TradingApiKey.parse(publicKey, secretKey)) { KEY_PAIR_RULE }
    try {
        signerFor(key)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        throw IllegalArgumentException("the secret key cannot sign")
    }
    val authenticator = TradingApiAuthenticator({ key }, clock, signerFor)
    val call: suspend () -> String = {
        val headers = authenticator.headersFor(MarketplaceRequest("GET", USER_PATH, ""))
        try {
            httpClient.get("$baseUrl$USER_PATH") {
                headers.forEach { (name, value) -> header(name, value) }
            }.bodyAsText()
        } catch (e: HttpStatusException) {
            if (e.statusCode == HTTP_TOO_MANY_REQUESTS) throw RateLimitedException(e.retryAfterSeconds)
            throw e
        }
    }
    val body = try {
        if (rateGuard != null) rateGuard.guarded(call) else call()
    } catch (e: CancellationException) {
        throw e
    } catch (_: RateLimitedException) {
        return TradingApiKeyCheck.Unreachable
    } catch (e: HttpStatusException) {
        return when {
            e.statusCode == HTTP_UNAUTHORIZED && clockOff(e.serverDate, clock) -> TradingApiKeyCheck.ClockSkew
            e.statusCode >= HTTP_SERVER_ERROR -> TradingApiKeyCheck.Unreachable
            e.statusCode == HTTP_UNAUTHORIZED -> TradingApiKeyCheck.Refused("DMarket refused the key")
            !isJson(e.contentType) -> TradingApiKeyCheck.Unreachable
            else -> TradingApiKeyCheck.Refused("DMarket refused the key: HTTP ${e.statusCode}")
        }
    } catch (_: Throwable) {
        return TradingApiKeyCheck.Unreachable
    }
    return profileOf(body)
}

/**
 * Whether a non-2xx reply is DMarket's own JSON error, told by its content type so the length of the body does not
 * matter. An HTML page or an empty reply comes from the edge in front of DMarket (Cloudflare, nginx), which answered
 * before the key was ever looked at: nothing is known of the key.
 */
private fun isJson(contentType: String?): Boolean {
    val type = contentType?.let { runCatching { ContentType.parse(it) }.getOrNull() } ?: return false
    return type.match(ContentType.Application.Json) || (type.contentType == "application" && type.contentSubtype.endsWith("+json"))
}

private fun clockOff(serverDate: String?, clock: Clock): Boolean {
    val millis = serverDate?.let { runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull() } ?: return false
    return (Instant.fromEpochMilliseconds(millis) - clock.now()).absoluteValue > HeadlessTracker.MAX_CLOCK_SKEW
}

/** The profile's account id and linked Steam id; an answer with no account id is not a key DMarket knows. */
private fun profileOf(body: String): TradingApiKeyCheck {
    val profile = runCatching { TrackerJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
    val id = (profile?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
        ?: return TradingApiKeyCheck.Unreachable
    val steamId = ((profile["steamAccount"] as? JsonObject)?.get("steamId") as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
    return TradingApiKeyCheck.Ok(id, steamId)
}
