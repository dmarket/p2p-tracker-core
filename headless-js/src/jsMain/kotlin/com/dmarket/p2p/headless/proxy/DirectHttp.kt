package com.dmarket.p2p.headless.proxy

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.js.Js
import io.ktor.client.fetch.RequestInit
import org.w3c.fetch.Response
import kotlin.js.Promise

/**
 * The library's direct requests: DMarket (the tracker's client and `checkTradingApiKey`) and Steam for an account that
 * holds no proxy. Each goes out on `undici`'s own `fetch` (the release [undiciModule] pins, the one the proxied Steam
 * path uses) with a plain `Agent` the library owns, never on Node's global `fetch`: under `NODE_USE_ENV_PROXY` Node
 * gives its global `fetch` a dispatcher that sends every request through `HTTP_PROXY`/`HTTPS_PROXY`/`ALL_PROXY`, and a
 * host may install a dispatcher of its own there. A plain `Agent` reads no proxy variable, so no process-wide proxy
 * setting carries a request of the library. The `Agent` is never handed to the global
 * `fetch`, whose bundled `undici` changes with the Node version.
 *
 * One `Agent` for the process, made on the first direct request; `undici`'s import leaves the host's global dispatcher
 * as it was ([undiciModule]). An import that failed is not kept: the request fails as Node's `fetch` fails one it could
 * not send, and the next one imports again.
 */
internal fun directFetch(input: String, init: RequestInit?): Promise<Response> {
    val hook = directFetchHook
    if (hook != null) return hook(input, init) { i, o -> send(i, o) }
    return send(input, init)
}

/**
 * The Ktor engine on [directFetch]: DMarket's, the platform's own. One for the process, shared by every client and never
 * closed, as the global `fetch` it replaces was: a client closes only an engine it made itself.
 */
internal val directHttpEngine: HttpClientEngine by lazy {
    Js.create { fetch = { input: String, init: RequestInit? -> directFetch(input, init) } }
}

/**
 * Test seam, absent from the public API: sees every direct request with the real sender, which it may call or not. A
 * test that must see a direct request and keep it off the network sets it; `null` (always, in production) sends.
 */
internal var directFetchHook: ((String, RequestInit?, (String, RequestInit?) -> Promise<Response>) -> Promise<Response>)? = null

private var directAgent: Promise<dynamic>? = null

private fun agent(): Promise<dynamic> = directAgent ?: undiciModule().then { undici: dynamic ->
    val pair: dynamic = js("({})")
    pair.undici = undici
    pair.agent = js("(function (undici) { return new undici.Agent(); })")(undici)
    pair
}.also { loading ->
    directAgent = loading
    loading.catch { _: Throwable -> if (directAgent === loading) directAgent = null }
}

private fun send(input: String, init: RequestInit?): Promise<Response> = agent().then(
    { owned: dynamic ->
        val options: dynamic = js("Object").assign(js("Object").create(null), init)
        options.dispatcher = owned.agent
        owned.undici.fetch(input, options).unsafeCast<Promise<Response>>()
    },
    { error: Throwable -> Promise.reject(notLoaded(error)) },
).unsafeCast<Promise<Response>>()

/** Shaped as Node's `fetch` shapes a request it could not send: `TypeError: fetch failed` with the reason as `cause`. */
private fun notLoaded(error: Throwable): Throwable = js(
    "(function (cause) { return new TypeError('fetch failed', { cause }); })",
)(error).unsafeCast<Throwable>()
