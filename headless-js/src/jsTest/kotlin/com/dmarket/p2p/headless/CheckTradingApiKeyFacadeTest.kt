package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.LoopbackServer
import com.dmarket.p2p.headless.node.createServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `checkTradingApiKey` and `pushTradingApiKey(..., {checked})` as a host sees them (public-api.md 1b, 2), against a
 * DMarket stub on a real loopback server: the route is `GET /account/v1/user` (api-sync-report.md E, T29).
 */
class CheckTradingApiKeyFacadeTest {
    private val userPath = "/account/v1/user"
    private val dmarketId = "11111111-2222-3333-4444-555555555555"

    private fun json(value: dynamic): String = js("JSON.stringify")(value) as String

    private fun options(base: String): dynamic {
        val o: dynamic = js("({})")
        o.baseUrl = base
        return o
    }

    private suspend fun <T> Promise<T>.rejection(): Throwable {
        try {
            await()
        } catch (e: Throwable) {
            return e
        }
        fail("expected a rejection")
    }

    private suspend fun check(base: String, public: String = PUBLIC_KEY, secret: String = SECRET_SEED): dynamic =
        checkTradingApiKey(public, secret, options(base)).await()

    private suspend fun stub(status: Int, body: String, block: suspend (LoopbackServer) -> Unit) {
        val server = LoopbackServer.start { status to body }
        try {
            block(server)
        } finally {
            server.close()
        }
    }

    private fun assertNoSecret(vararg texts: String) {
        for (text in texts) assertTrue(SECRET_SEED !in text && OTHER_SECRET_SEED !in text, "a secret key leaked: $text")
    }

    @Test
    fun a_valid_key_is_ok_with_the_account_and_the_linked_steam_id() = runTest {
        stub(200, """{"id":"$dmarketId","publicKey":"x","steamAccount":{"steamId":"$STEAM_ID"}}""") { server ->
            val result = check(server.base)
            assertEquals(mapOf("dmarketAccountId" to "string", "linkedSteamId" to "string", "type" to "string"), shapeOf(result))
            assertEquals(listOf("ok", dmarketId, STEAM_ID), listOf(result.type, result.dmarketAccountId, result.linkedSteamId))
            val seen = server.seen.single()
            assertEquals(listOf("GET", userPath), listOf(seen.method, seen.url))
            assertEquals(PUBLIC_KEY, seen.headers["x-api-key"] as String?)
            assertNoSecret(json(result), seen.body, json(seen.headers))
        }
    }

    @Test
    fun a_key_with_no_steam_linked_is_ok_with_a_null_steam_id() = runTest {
        for (body in listOf(
            """{"id":"$dmarketId"}""",
            """{"id":"$dmarketId","steamAccount":null}""",
            """{"id":"$dmarketId","steamAccount":{"steamId":""}}""",
        )) {
            stub(200, body) { server ->
                val result = check(server.base)
                assertEquals("ok", result.type, body)
                assertEquals("null", kindOf(result.linkedSteamId), "null, not undefined: $body")
            }
        }
    }

    @Test
    fun a_401_is_refused_with_a_reason_that_never_holds_the_key() = runTest {
        stub(401, """{"code":"Unauthorized"}""") { server ->
            val result = check(server.base)
            assertEquals("refused", result.type)
            assertEquals("string", kindOf(result.reason))
            assertNoSecret(json(result))
        }
    }

    @Test
    fun a_401_with_a_date_far_off_the_local_clock_is_clock_skew() = runTest {
        val dateHeader = "Mon, 01 Jan 2001 00:00:00 GMT"
        val server = createServer { request, response ->
            request.on("data") { _: dynamic -> }
            request.on("end") {
                val headers: dynamic = js("({'content-type': 'application/json'})")
                headers["date"] = dateHeader
                response.writeHead(401, headers)
                response.end("""{"code":"Unauthorized"}""")
            }
        }
        suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
        try {
            val result = check("http://127.0.0.1:${server.address().port}")
            assertEquals(mapOf("type" to "string"), shapeOf(result))
            assertEquals("clockSkew", result.type)
        } finally {
            server.close()
        }
    }

    /** A 401 whose `Date` is [offsetSeconds] ahead of the local clock now. */
    private suspend fun checkWithDateOffset(offsetSeconds: Int): dynamic {
        val server = createServer { request, response ->
            request.on("data") { _: dynamic -> }
            request.on("end") {
                val headers: dynamic = js("({'content-type': 'application/json'})")
                headers["date"] = js("new Date(Date.now() + offsetSeconds * 1000).toUTCString()")
                response.writeHead(401, headers)
                response.end("""{"code":"Unauthorized"}""")
            }
        }
        suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
        try {
            return check("http://127.0.0.1:${server.address().port}")
        } finally {
            server.close()
        }
    }

    @Test
    fun a_401_with_a_date_90_seconds_off_is_refused_not_clock_skew() = runTest {
        assertEquals("refused", checkWithDateOffset(90).type)
        assertEquals("refused", checkWithDateOffset(-90).type)
    }

    @Test
    fun a_401_with_a_date_130_seconds_off_is_clock_skew() = runTest {
        assertEquals("clockSkew", checkWithDateOffset(130).type)
        assertEquals("clockSkew", checkWithDateOffset(-130).type)
    }

    @Test
    fun a_json_400_of_2_kib_is_refused_whatever_its_length() = runTest {
        val long = """{"code":"BadRequest","message":"${"x".repeat(2048)}"}"""
        stub(400, long) { server ->
            val result = check(server.base)
            assertEquals("refused", result.type)
            assertNoSecret(json(result))
        }
    }

    @Test
    fun a_5xx_or_429_is_unreachable_never_a_rejection() = runTest {
        for (status in listOf(500, 503, 522, 429)) {
            stub(status, """{"code":"X"}""") { server ->
                val result = check(server.base)
                assertEquals(mapOf("type" to "string"), shapeOf(result), "status $status")
                assertEquals("unreachable", result.type, "status $status")
            }
        }
    }

    @Test
    fun a_non_json_4xx_from_the_edge_is_unreachable_never_a_rejection() = runTest {
        val edgePage = "<html>\r\n<head><title>403 Forbidden</title></head>\r\n<body><center><h1>403 Forbidden</h1></center></body></html>"
        for (body in listOf(edgePage, "")) {
            val server = createServer { request, response ->
                request.on("data") { _: dynamic -> }
                request.on("end") {
                    // The edge says what it sends: an HTML page, or nothing declared at all.
                    val headers: dynamic = if (body.isEmpty()) js("({})") else js("({'content-type': 'text/html'})")
                    response.writeHead(403, headers)
                    response.end(body)
                }
            }
            suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
            try {
                val result = check("http://127.0.0.1:${server.address().port}")
                assertEquals(mapOf("type" to "string"), shapeOf(result), "body $body")
                assertEquals("unreachable", result.type, "body $body")
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun a_json_4xx_from_dmarket_is_refused() = runTest {
        stub(403, """{"code":"Forbidden","message":"Forbidden"}""") { server ->
            val result = check(server.base)
            assertEquals("refused", result.type)
            assertNoSecret(json(result))
        }
    }

    @Test
    fun a_refused_connection_is_unreachable() = runTest {
        val server = LoopbackServer.start { 200 to "{}" }
        val base = server.base
        server.close()
        assertEquals("unreachable", check(base).type)
    }

    @Test
    fun a_check_goes_through_the_given_rate_guard() = runTest {
        val gate = CompletableDeferred<Unit>()
        var arrived = false
        val server = createServer { request, response ->
            request.on("data") { _: dynamic -> }
            request.on("end") {
                arrived = true
                gate.invokeOnCompletion {
                    val headers: dynamic = js("({'content-type': 'application/json'})")
                    response.writeHead(200, headers)
                    response.end("""{"id":"$dmarketId","steamAccount":{"steamId":"$STEAM_ID"}}""")
                }
            }
        }
        suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
        try {
            val guard = createRateGuard()
            val o = options("http://127.0.0.1:${server.address().port}")
            o.rateGuard = guard
            val pending = checkTradingApiKey(PUBLIC_KEY, SECRET_SEED, o)
            withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (!arrived) delay(10.milliseconds) } }
            assertEquals(1, rateGuardState(guard).inFlight, "the check counts as in flight in the guard it was given")
            gate.complete(Unit)
            assertEquals("ok", pending.await().type)
            assertEquals(0, rateGuardState(guard).inFlight)
        } finally {
            gate.complete(Unit)
            server.close()
        }
    }

    @Test
    fun a_malformed_key_rejects_naming_the_rule_and_never_the_value() = runTest {
        val bad = "${SECRET_SEED}zz"
        val error = checkTradingApiKey(PUBLIC_KEY, bad, options("http://127.0.0.1:1")).rejection()
        assertEquals("expected a hex Ed25519 key pair: a 32-byte public key and its secret", error.message)
        assertTrue(bad !in error.message.orEmpty() && SECRET_SEED !in (error.asDynamic().stack as? String ?: ""))
    }

    @Test
    fun a_checked_push_holds_the_key_without_any_dmarket_request() = runTest {
        val host = TestHost()
        val handle = host.tracker()
        val checked: dynamic = js("({})")
        checked.dmarketAccountId = dmarketId
        val opts: dynamic = js("({})")
        opts.checked = checked

        val first = pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED, opts).await()
        assertEquals(listOf("held", PUBLIC_KEY, "REPLACED"), listOf(first.type, first.publicKey, first.change))
        assertEquals(true, trackerState(handle).hasTradingApiKey)
        assertEquals("held", pushSteamToken(handle, steamToken()).await().type)
        assertEquals("SAME", pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED, opts).await().change)

        // A token is held now: an unchecked rotation would ask DMarket whose account the new key is; a checked one must not.
        val before = host.backend.requested.toList()
        val rotated = pushTradingApiKey(handle, OTHER_PUBLIC_KEY, OTHER_SECRET_SEED, opts).await()
        assertEquals("held", rotated.type)
        assertTrue(rotated.change in listOf("REPLACED", "ROTATED"), "a different checked key replaces the held one: ${rotated.change}")
        assertEquals(before, host.backend.requested, "a checked key is not checked again")
        assertEquals(true, trackerState(handle).hasTradingApiKey)
    }

    @Test
    fun an_unknown_push_option_is_refused_by_name() = runTest {
        val handle = TestHost().tracker()
        val opts: dynamic = js("({})")
        opts.bogus = true
        val error = pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED, opts).rejection()
        assertEquals("unknown option: bogus", error.message)
    }
}
