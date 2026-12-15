@file:OptIn(ExperimentalJsExport::class)

package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.AccountDirectories
import com.dmarket.p2p.headless.prover.NodeProofHost
import com.dmarket.p2p.headless.prover.NodeWasmProver
import com.dmarket.p2p.headless.prover.PoolEvent
import com.dmarket.p2p.headless.prover.PooledProofHost
import com.dmarket.p2p.headless.prover.ProofKind
import com.dmarket.p2p.headless.prover.ProofOutcomeJson
import com.dmarket.p2p.headless.prover.ProofRequest
import com.dmarket.p2p.headless.prover.ProofState
import com.dmarket.p2p.headless.prover.ProverLimits
import com.dmarket.p2p.headless.prover.ProverPoolHost
import com.dmarket.p2p.headless.prover.ProverSettings
import com.dmarket.p2p.headless.prover.UNKNOWN_PROVER_POOL
import com.dmarket.p2p.headless.prover.checkProverAssets
import com.dmarket.p2p.headless.prover.heardSteamPush
import com.dmarket.p2p.headless.prover.hearingSteamProxyRecovery
import com.dmarket.p2p.headless.prover.runProverChild
import com.dmarket.p2p.headless.proxy.SteamHttpTransport
import com.dmarket.p2p.headless.proxy.directHttpEngine
import com.dmarket.p2p.tracker.adapter.host.NoOpEventObserver
import com.dmarket.p2p.tracker.adapter.host.SystemClock
import com.dmarket.p2p.tracker.client.createMarketplaceHttpClient
import com.dmarket.p2p.tracker.config.NotaryConfig
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.marketplace.KeyChange
import com.dmarket.p2p.tracker.credential.marketplace.TradingKeyPushResult
import com.dmarket.p2p.tracker.credential.steam.SteamProxyRefusal
import com.dmarket.p2p.tracker.credential.steam.SteamProxyUpdate
import com.dmarket.p2p.tracker.credential.steam.SteamPushResult
import com.dmarket.p2p.tracker.loop.ProofOutcome
import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.loop.ProofScheduler
import com.dmarket.p2p.tracker.loop.ProofSession
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.net.SteamProxy
import com.dmarket.p2p.tracker.notary.IssuanceMode
import com.dmarket.p2p.tracker.notary.KillCause
import com.dmarket.p2p.tracker.notary.ProofFailure
import com.dmarket.p2p.tracker.notary.ProvenReadKind
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.runtime.HeadlessPlatform
import com.dmarket.p2p.tracker.runtime.HeadlessProving
import com.dmarket.p2p.tracker.runtime.HeadlessTracker
import com.dmarket.p2p.tracker.runtime.RateGuard
import com.dmarket.p2p.tracker.runtime.TradeTrackerCore
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.promise
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.Promise
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import com.dmarket.p2p.tracker.runtime.checkTradingApiKey as checkKeyWithDmarket

/**
 * The entry of a prover process: proves what the tracker that forked it sends, and exits when it closes the
 * channel. The package's `prover-child.mjs` is the script that calls it; a host never does.
 */
@JsExport
@JsName("runProverChild")
fun proverChildMain() = runProverChild(NodeWasmProver(SystemClock()))

/** The version of the library inside this package: the one the tracker reports on every heartbeat. */
@JsExport
fun headlessVersion(): String = TradeTrackerCore.VERSION

/**
 * Builds a tracker for one process and one Steam account, and returns its handle. Nothing runs until [start].
 *
 * `options` is a plain object:
 * - `dataDir` (required): where each Steam account's loop state is kept, one owner-only directory per account. The
 *   pushed secrets are never written there, or anywhere.
 * - `baseUrl`: the DMarket gateway; `defaultBaseUrl()` by default.
 * - `steamWrites`: `false` for an account that only buys: no Steam offer is created or cancelled. `true` by default.
 * - `notaryUrl`: the notary proofs go to; `defaultNotaryUrl()` by default.
 * - `onEvent(json)`: each of the loop's events, as a JSON string with no secret in it.
 * - `nowMs()`: the clock, in epoch milliseconds; the system clock by default.
 * - `proverPool`: the process's prover pool ([createProverPool]), the same handle for every tracker: with it the tracker
 *   proves, each proof in a prover process of the pool's; without it, it makes none. A closed or foreign handle is
 *   refused. `prover` and `onProverLine` moved to [createProverPool]: passing either throws.
 * - `accountLabel`: the host's name for this tracker, 1 to 64 of `A-Za-z0-9._-`; `"default"` when unset. Carried on every
 *   event and in the pool's requests; never sent to DMarket.
 * - `startDelayMs`: how long after [start] the first cycle waits; 0 by default.
 * - `rateGuard`: the process's edge rate guard ([createRateGuard]), the same handle for every tracker.
 * - `onProofOutcome({dealId, failure})`: how each proof ended, before the loop's event about it. `failure` is `null`
 *   for a proof made, else a plain object keyed by `type`, with every text in it, `summary` included, redacted.
 * - `requireSteamProxy`: `true` to fail closed without a Steam proxy from the start — for a host that knows this
 *   account uses one, as after a restart (the proxy is never stored; the host remembers the fact). No token is held
 *   without a proxy: a [pushSteamToken] that would leave none held (none named and none held, or `proxy: null`)
 *   rejects coded `steamProxyRequiredCode()` and changes nothing. With no token held there is no heartbeat, no Steam
 *   call and no proof, so nothing reaches Steam (the transport and the prover refuse to go direct too, as a backstop
 *   a host does not see in practice). The host hears `SteamProxyMissing` (ended by `SteamProxyRecovered`);
 *   `trackerState()` says `steamProxy: "none"`, `steamProxyRequired: true` meanwhile. Needs a prover pool in mode `mpc`.
 *   `false` by default; without it the tracker pins itself to a proxy the first time it holds one.
 *
 * Throws on an unknown option or a value of the wrong type, naming the option and never the value.
 *
 * The handle is an empty frozen object with no prototype: it identifies the tracker and carries nothing. The
 * tracker it stands for stays inside the library, in a `WeakMap` keyed by the handle. A Kotlin object handed out
 * instead would expose its fields, private ones included, as plain JS properties, and a host's `console.log` or
 * `util.inspect` would walk from it to the held key and token.
 */
@JsExport
fun createHeadlessTracker(options: dynamic): Any = create(HeadlessOptions.parse(options), httpEngine = null, background = null)

/**
 * Builds the process's one prover pool and returns its handle: every tracker built with the handle proves through it,
 * so at most `size` prover processes exist at once, idle ones included, and a free slot goes to the request whose deal
 * is due first. Nothing is spawned until a proof is granted a slot.
 *
 * `options` is a plain object:
 * - `size`: proof slots, 1 to 16; 1 by default.
 * - `mode`: `mpc` (default) or `proxy`; `transport`: `direct` (default) or `egress` (needs `proxy`).
 * - `notaryUrl`: the notary proofs go to; `defaultNotaryUrl()` by default.
 * - `proofsPerChild` (1..5, 1), `threadCount` (1..16, 2), `assetsDir` (the prover's `pkg/` and `transport/`; this
 *   package's directory by default), `connectDeadlineMs` (30 000) and `sessionDeadlineMs` (240 000): from when a slot
 *   is granted, never from when the request was made.
 * - `onProverLine(stream, line)`: a prover process's output (`stdout`, `stderr`) and the pool's own lines (`host`, a
 *   JSON object with `msg` and `level`), each line redacted.
 * - `nowMs()`: the clock, in epoch milliseconds; the system clock by default.
 *
 * Throws on an unknown option or a value out of range, naming the option and never the value, and "prover files not
 * found" when the child script or the prover's files are missing. The handle is an empty frozen object, like a
 * tracker's.
 */
@JsExport
fun createProverPool(options: dynamic): Any = createPool(ProverOptions.parse(options), packageRoot = null)

/**
 * Kills every prover process at once, fails every queued request as cancelled (`ProofCancelled`), and refuses later
 * calls with the handle ("unknown prover pool").
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun closeProverPool(pool: Any): Promise<Unit> {
    val entry = openPool(pool) ?: return refused(IllegalArgumentException(UNKNOWN_PROVER_POOL))
    entry.closed = true
    entry.host.close()
    return Promise.resolve(Unit)
}

/** What the pool holds right now, as a plain object: never a credential or a proxy. */
@JsExport
fun proverPoolState(pool: Any): dynamic {
    val entry = openPool(pool) ?: throw IllegalArgumentException(UNKNOWN_PROVER_POOL)
    val requests = entry.host.requests()
    val o = plainObject()
    o.size = entry.host.size
    o.processes = entry.host.liveChildren
    o.running = requests.count { it.state == ProofState.Proving }
    o.queued = requests.count { it.state == ProofState.Queued }
    o.notaryBackoffUntilMs = entry.host.notaryBackoffUntilMs()?.toDouble()
    o.recentProofDurationMs = entry.host.recentProofDurationMs?.toDouble()
    o.requests = requests.map { it.toJs() }.toTypedArray()
    return o
}

/**
 * The process's edge rate guard: pass the same handle to every tracker as `rateGuard`. It counts the 429 answers of every
 * tracker's DMarket requests in a sliding 10 s window; above 20 it holds every tracker's requests until the longest
 * `Retry-After` seen, and it never lets the window exceed 40.
 */
@JsExport
fun createRateGuard(): Any {
    val handle: Any = js("Object.freeze(Object.create(null))")
    rateGuards.set(handle, RateGuard(SystemClock()))
    return handle
}

/** What the guard holds right now, as a plain object. */
@JsExport
fun rateGuardState(guard: Any): dynamic {
    val state = (if (jsTypeOf(guard) == "object" && guard != null) rateGuards.get(guard) else null)
        ?.state() ?: throw IllegalArgumentException("unknown rate guard")
    val o = plainObject()
    o.answers = state.answers
    o.inFlight = state.inFlight
    o.holdUntilMs = state.holdUntil?.toEpochMilliseconds()?.toDouble()
    return o
}

/**
 * Switches Steam writes (creating and cancelling offers) of a running tracker on or off: the next directive takes the
 * new value, with no restart. Heartbeat, reads and proofs are unchanged. A stopped tracker is left as it is.
 */
@JsExport
fun setSteamWrites(handle: Any, enabled: Boolean) {
    val entry = lookup(handle) ?: throw IllegalArgumentException(UNKNOWN_HANDLE)
    require(jsTypeOf(enabled) == "boolean") { "enabled must be a boolean" }
    if (!entry.stopped) entry.tracker.setSteamWrites(enabled)
}

/**
 * Starts the driver: the first cycle after the start delay, then one per wake the loop asks for. No cycle runs before
 * this call, whatever is pushed. A second call does nothing.
 *
 * `options` (optional) is a plain object of `startDelayMs`, a non-negative whole number of milliseconds: it replaces
 * the create option and is counted from this call.
 */
@JsExport
fun start(handle: Any, options: dynamic = undefined) {
    val entry = entryOf(handle)
    val startDelay = startDelayOption(options)
    if (entry.started) return
    entry.started = true
    entry.tracker.start(startDelay)
}

/** The start delay [start]'s options give; `null` when they give none. Refuses an unknown option or a malformed delay by its name. */
private fun startDelayOption(options: dynamic): Duration? {
    if (options === undefined || options === null) return null
    require(jsTypeOf(options) == "object") { "options must be an object" }
    HeadlessOptions.refuseUnknown(options, setOf("startDelayMs"), prefix = "")
    val ms = HeadlessOptions.optional<Double>(options.startDelayMs, "startDelayMs", "number") ?: return null
    require(js("Number.isSafeInteger")(ms) as Boolean && ms >= 0) { "startDelayMs must be a non-negative whole number" }
    return ms.toLong().milliseconds
}

/**
 * Runs one cycle for the host's explicit call; the SDK never calls it. Called before `start`, it runs one cycle now;
 * called after `start`, it waits for the first-cycle slot, then runs behind the cycle in flight.
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun cycle(handle: Any): Promise<Unit> = call(handle) { tracker.cycle() }

/**
 * Stops the tracker: its proofs in the pool are cancelled first (a running one's prover process is killed and its slot
 * freed for the next deal due, its queued requests are dropped, `ProofCancelled` each), then every cycle and wake it has
 * in flight is cancelled, and so is every tunnel through its Steam proxy. The journal on disk stays. Resolves when the
 * killed prover processes are gone, so the slot is free. Every later call with the handle is refused.
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun stop(handle: Any): Promise<Unit> {
    val entry = lookup(handle) ?: return refused(IllegalArgumentException(UNKNOWN_HANDLE))
    if (entry.stopped) return Promise.resolve(Unit)
    val killed = entry.pool?.let { pool -> pool.host.cancelAccountNow(entry.accountLabel).also { pool.release(entry) } }.orEmpty()
    entry.stopped = true
    entry.steamTransport?.close()
    entry.scope.cancel()
    if (killed.isEmpty()) return Promise.resolve(Unit)
    return CoroutineScope(Dispatchers.Default).promise { killed.forEach { it.exited.await() } }
}

/**
 * Checks a DMarket Trading API key pair (hex) with DMarket, signed with the key itself, and holds nothing. Resolves to
 * a plain object keyed by `type`: `ok` (with `dmarketAccountId` and `linkedSteamId`, `null` when no Steam account is
 * linked), `refused` (with DMarket's `reason`), `unreachable` (DMarket could not be reached or answered 5xx or 429) or
 * `clockSkew` (the signature was refused while this host's clock is off). Rejects only for a malformed key, naming the
 * rule and never the value; no result and no error carries the secret key.
 *
 * `options` (optional) is a plain object of `baseUrl` (the DMarket gateway; `defaultBaseUrl()` by default) and
 * `rateGuard` (a `createRateGuard()` handle: the check waits like every DMarket request under it).
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun checkTradingApiKey(publicKey: String, secretKey: String, options: dynamic = undefined): Promise<dynamic> {
    if (jsTypeOf(publicKey) != "string" || jsTypeOf(secretKey) != "string") {
        return refused(IllegalArgumentException("publicKey and secretKey must be strings"))
    }
    val baseUrl: String
    val guard: RateGuard?
    try {
        require(options === undefined || options === null || jsTypeOf(options) == "object") { "options must be an object" }
        val given = options !== undefined && options !== null
        if (given) HeadlessOptions.refuseUnknown(options, setOf("baseUrl", "rateGuard"), prefix = "")
        baseUrl = (if (given) HeadlessOptions.optional<String>(options.baseUrl, "baseUrl", "string") else null)
            ?: TrackerConfig.DEFAULT_DMARKET_BASE_URL
        require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) { "baseUrl must be an http:// or https:// URL" }
        val handle: dynamic = if (given) options.rateGuard else null
        guard =
            if (handle ==
                null
            ) {
                null
            } else {
                rateGuards.get(handle) ?: throw IllegalArgumentException("rateGuard must be a rate guard's handle")
            }
    } catch (e: IllegalArgumentException) {
        return refused(e)
    }
    return CoroutineScope(Dispatchers.Default).promise {
        // DMarket directly, on the library's own dispatcher: no process-wide proxy setting carries it.
        val client = createMarketplaceHttpClient(directHttpEngine, describeTransportCauses = true)
        try {
            checkKeyWithDmarket(publicKey, secretKey, client, baseUrl, SystemClock(), guard).toJs()
        } finally {
            client.close()
        }
    }
}

/**
 * Pushes the DMarket Trading API key pair (hex). Resolves to a plain object keyed by `type`: `held` (with `change`),
 * `invalid`, `accountChanged` or `unverified`. No result and no error carries the secret key.
 *
 * `options` (optional) is a plain object of `checked`, `{dmarketAccountId}`: the key was checked through
 * [checkTradingApiKey] already, so it is held without a second DMarket check. Without it, a key other than the held
 * one is checked with DMarket first.
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun pushTradingApiKey(handle: Any, publicKey: String, secretKey: String, options: dynamic = undefined): Promise<dynamic> {
    if (jsTypeOf(publicKey) != "string" || jsTypeOf(secretKey) != "string") {
        return refused(IllegalArgumentException("publicKey and secretKey must be strings"))
    }
    val checked = try {
        checkedOption(options)
    } catch (e: IllegalArgumentException) {
        return refused(e)
    }
    return call(handle) {
        val push = tracker.pushTradingApiKey(publicKey, secretKey, checked)
        // A new key may answer the notary's refusal of the old one: the next proof need not wait it out.
        if (push is TradingKeyPushResult.Held && push.change != KeyChange.SAME) proofHost?.keyChanged()
        push.toJs()
    }
}

/** Whether [pushTradingApiKey]'s options say the key was checked; refuses an unknown option or a malformed `checked`. */
private fun checkedOption(options: dynamic): Boolean {
    if (options === undefined || options === null) return false
    require(jsTypeOf(options) == "object") { "options must be an object" }
    HeadlessOptions.refuseUnknown(options, setOf("checked"), prefix = "")
    val checked: dynamic = options.checked
    if (checked === undefined || checked === null) return false
    require(jsTypeOf(checked) == "object") { "checked must be an object" }
    HeadlessOptions.refuseUnknown(checked, setOf("dmarketAccountId"), prefix = "checked.")
    require(jsTypeOf(checked.dmarketAccountId) == "string") { "checked.dmarketAccountId must be a string" }
    return true
}

/**
 * Pushes a Steam access token. Resolves to a plain object keyed by `type`: `held`, `wrongAccount` or `invalid`. No
 * result and no error carries the token.
 *
 * `options` (optional) is a plain object of `proxy`, the HTTP proxy this account's Steam traffic goes through,
 * `http://user:pass@host:port` (`CONNECT`; no SOCKS), held with the token:
 * - absent (or `undefined`): a renewal — the proxy held before stays, so a push that names none never moves the
 *   account back to this host's address;
 * - a URL: the proxy from now on;
 * - `null`: no proxy from now on, Steam reached directly — only while no proxy has ever been held.
 * A token that is not held changes neither. Every Steam call and every proof's Steam leg tunnels through the held
 * proxy; one that cannot fails with a cause of its own and is never sent directly. The proxy is write-only: no
 * result, state, event or error carries it. A `proxy` that is not such a URL is refused (the promise rejects with an
 * error coded [STEAM_PROXY_INVALID_CODE]), naming the rule broken and never the value.
 *
 * **Sticky once set.** From the first push held with a proxy the tracker is pinned to one: `proxy: null` rejects coded
 * `steamProxyLockedCode()` and changes nothing; another proxy may replace it. With `requireSteamProxy` a push that would
 * leave none held rejects coded `steamProxyRequiredCode()`. Both mean the caller asked for something refused: a 400.
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun pushSteamToken(handle: Any, accessToken: String, options: dynamic = undefined): Promise<dynamic> {
    if (jsTypeOf(accessToken) != "string") return refused(IllegalArgumentException("accessToken must be a string"))
    val proxy = try {
        steamProxyOption(options)
    } catch (e: IllegalArgumentException) {
        return refused(e)
    }
    return call(handle) {
        val push = tracker.pushSteamToken(accessToken, proxy)
        if (push is SteamPushResult.ProxyRefused) throw push.refusal.rejection()
        // Another proxy, or none, may answer where the old one did not: the next proof need not wait it out.
        proofHost?.heardSteamPush(push)
        push.toJs()
    }
}

/**
 * Replaces the Steam proxy of a tracker that holds a token, keeping the held token. [proxy] is a URL (replaces) or
 * `null` (drop); the rules and rejection codes are those of [pushSteamToken]'s `options.proxy`. With no token held it
 * resolves `invalid` and changes nothing.
 */
@Suppress("NON_EXPORTABLE_TYPE")
@JsExport
fun pushSteamProxy(handle: Any, proxy: dynamic): Promise<dynamic> {
    val update = try {
        when {
            proxy === null -> SteamProxyUpdate.Clear
            jsTypeOf(proxy) == "string" -> try {
                SteamProxyUpdate.Use(SteamProxy.parse(proxy.unsafeCast<String>()))
            } catch (e: IllegalArgumentException) {
                throw e.proxyInvalid()
            }
            else -> throw IllegalArgumentException("proxy must be a string or null").proxyInvalid()
        }
    } catch (e: IllegalArgumentException) {
        return refused(e)
    }
    return call(handle) {
        val push = tracker.pushSteamProxy(update)
        if (push is SteamPushResult.ProxyRefused) throw push.refusal.rejection()
        proofHost?.heardSteamPush(push)
        push.toJs()
    }
}

/**
 * What [pushSteamToken]'s options do with the held proxy: keep it (no `proxy`, or `undefined`), drop it (`null`), or
 * replace it (a URL, parsed). Refusals name the rule, never the value; those of the proxy's value are coded
 * [STEAM_PROXY_INVALID_CODE], the options' own shape is the caller's to get right and is not.
 */
private fun steamProxyOption(options: dynamic): SteamProxyUpdate {
    if (options === undefined || options === null) return SteamProxyUpdate.Keep
    require(jsTypeOf(options) == "object") { "options must be an object" }
    HeadlessOptions.refuseUnknown(options, setOf("proxy"), prefix = "")
    val proxy: dynamic = options.proxy
    return when {
        proxy === undefined -> SteamProxyUpdate.Keep
        proxy === null -> SteamProxyUpdate.Clear
        jsTypeOf(proxy) == "string" -> try {
            SteamProxyUpdate.Use(SteamProxy.parse(proxy.unsafeCast<String>()))
        } catch (e: IllegalArgumentException) {
            throw e.proxyInvalid()
        }
        else -> throw IllegalArgumentException("proxy must be a string or null").proxyInvalid()
    }
}

/** The push's refusal as the error it rejects with: fixed words, coded [SteamProxyRefusal.code]. */
private fun SteamProxyRefusal.rejection(): IllegalStateException = IllegalStateException(message).also { it.asDynamic().code = code }

/** This refusal, coded [STEAM_PROXY_INVALID_CODE] as a JS error's `code`. */
private fun IllegalArgumentException.proxyInvalid(): IllegalArgumentException = also { it.asDynamic().code = STEAM_PROXY_INVALID_CODE }

/**
 * What the tracker holds right now, as a plain object without either secret: its `accountLabel`, where its cycle stands
 * (`cycleStartedAtMs`, `lastCycleEndedAtMs`, `nextCycleDueAtMs`) and its own requests in the pool (`proofs`).
 */
@JsExport
fun trackerState(handle: Any): dynamic {
    val entry = entryOf(handle)
    val o = entry.tracker.state().toJs(entry.tracker.trackedDeals())
    o.accountLabel = entry.accountLabel
    // The pool's own view of this tracker's requests, as `proverPoolState` shows them; another tracker's are never here.
    o.proofs = entry.pool?.host?.requests().orEmpty().filter { it.accountLabel == entry.accountLabel }.map { it.toJs() }.toTypedArray()
    return o
}

/**
 * A tracker on [httpEngine], for tests that answer DMarket and Steam from a mock. Not exported: a host gets only
 * the platform's engine. [background] runs the tracker's own work (the driver, the cycle a push triggers) in place
 * of the handle's scope, so a test can keep it from running at all and drive every cycle itself.
 */
internal fun createHeadlessTrackerForTest(
    options: dynamic,
    httpEngine: HttpClientEngine,
    background: CoroutineScope? = null,
    realSteam: Boolean = false,
): Any = create(HeadlessOptions.parse(options), httpEngine, background, realSteam)

/**
 * A prover pool for tests: [proverPackageRoot] stands in for this package's directory: the child script
 * `prover-child.mjs` is taken from there, and the prover's files too unless `assetsDir` says otherwise.
 */
internal fun createProverPoolForTest(options: dynamic, proverPackageRoot: String?): Any =
    createPool(ProverOptions.parse(options), proverPackageRoot)

private fun createPool(options: ProverOptions, packageRoot: String?): Any {
    val clock = options.nowMs?.let { now ->
        object : Clock {
            override fun now() = kotlin.time.Instant.fromEpochMilliseconds(now().toLong())
        }
    } ?: SystemClock()
    // Checked before anything else is built: a broken install fails here, not on the first proof.
    val files = ProverFiles.locate(packageRoot, options.assetsDir)
    checkProverAssets(files.assetsDir, options.mode, options.transport)
    val onLine = options.onProverLine
    val entry = PoolEntry()
    entry.notaryUrl = options.notaryUrl ?: NotaryConfig.PRODUCTION_NOTARY_URL
    entry.host = ProverPoolHost(
        script = files.script,
        args = emptyList(),
        settings = ProverSettings(
            notaryUrl = entry.notaryUrl,
            threadCount = options.threadCount,
            assetsDir = files.assetsDir,
            mode = options.mode,
            transport = options.transport,
        ),
        clock = clock,
        size = options.size,
        limits = ProverLimits(options.connectDeadline, options.sessionDeadline, options.proofsPerChild),
        onLine = { _, stream, line -> onLine?.let { runCatching { it(stream, line) } } },
        onNotice = { message, warning, fields ->
            onLine?.let { runCatching { it("host", ProofOutcomeJson.notice(message, warning, fields)) } }
        },
        onEvent = entry::route,
    )
    val handle: Any = js("Object.freeze(Object.create(null))")
    pools.set(handle, entry)
    return handle
}

/**
 * [realSteam]: the Steam calls go out on the production Steam transport ([SteamHttpTransport]) rather than [httpEngine], so a
 * test can watch them reach a proxy while DMarket stays on its mock. Always so without an [httpEngine].
 */
private fun create(options: HeadlessOptions, httpEngine: HttpClientEngine?, background: CoroutineScope?, realSteam: Boolean = false): Any {
    val clock = options.clock() ?: SystemClock()
    val pool = options.proverPool?.let { openPool(it) ?: throw IllegalArgumentException("proverPool must be an open prover pool's handle") }
    // The pool's children connect to the pool's notary, while the tracker signs its upgrade for its own: they must be one.
    require(pool == null || options.notaryUrl == pool.notaryUrl) {
        "notaryUrl must be the prover pool's (${pool?.notaryUrl}): the pool's notary is the one the upgrade is signed for"
    }
    // The label is the tracker's identity in the pool: events, waiters and children are keyed by it.
    require(pool == null || !pool.holds(options.accountLabel)) {
        "accountLabel \"${options.accountLabel}\" is held by an open tracker of this prover pool: give each tracker its own"
    }
    // In proxy issuance the notary dials Steam itself, never through the account's proxy: no proof could run.
    require(!options.requireSteamProxy || pool == null || pool.host.mode != IssuanceMode.PROXY) {
        "requireSteamProxy needs a prover pool in mode mpc: in proxy mode Steam is not reached through the Steam proxy"
    }
    val rateGuard = options.rateGuard?.let {
        rateGuards.get(it) ?: throw IllegalArgumentException("rateGuard must be a rate guard's handle")
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val accounts = AccountDirectories(options.dataDir)
    // Built by the tracker below, once, for its Steam calls alone; kept to be closed with the tracker.
    var steamTransport: SteamHttpTransport? = null
    var built: HeadlessTracker? = null
    val onOutcome = options.onProofOutcome
    val entry = TrackerEntry(options.accountLabel, scope, pool, options.onEvent) { dealId, failure ->
        onOutcome?.let { runCatching { it(proofOutcome(dealId, failure)) } }
    }
    val proofHost = pool?.let {
        PooledProofHost(
            it.host,
            options.accountLabel,
            onOutcome = { dealId, failure -> if (!entry.stopped) entry.outcome(dealId, failure) },
        )
    }
    // Off the tracker's cycle, in the entry's own scope: a proof's wait for a slot is not the driver's to run.
    val poolScheduler = pool?.let {
        PoolProofScheduler(scope, queued = { queuedIn(it) }, drop = { dealId -> it.host.dropDeal(options.accountLabel, dealId) })
    }
    val label = options.accountLabel
    // Request signing and the HTTP engine stay the platform's own: a host supplies neither.
    val platform = HeadlessPlatform(
        storageFor = { accounts.storeFor(it.value) },
        clock = clock,
        eventObserver = (options.eventObserver(label) ?: NoOpEventObserver).let { observer ->
            proofHost?.hearingSteamProxyRecovery(observer) ?: observer
        },
        // DMarket directly, on the library's own dispatcher, never Node's global `fetch`.
        httpEngine = httpEngine ?: directHttpEngine,
        proving = proofHost?.let { HeadlessProving(it, maxConcurrency = 1, gated = false) },
        // Steam's calls alone: DMarket's stay on the platform's engine, and never go through the account's proxy.
        steamHttpEngine = if (httpEngine == null || realSteam) {
            { route -> SteamHttpTransport(route).also { steamTransport = it }.engine }
        } else {
            null
        },
    )
    val tracker = HeadlessTracker(
        platform = platform,
        scope = background ?: scope,
        baseUrl = options.baseUrl,
        tunables = TrackerConfig.defaults().let { it.copy(notary = it.notary.copy(notaryUrl = options.notaryUrl)) },
        steamWrites = options.steamWrites,
        requireSteamProxy = options.requireSteamProxy,
        startDelay = options.startDelayMs.milliseconds,
        rateGuard = rateGuard,
        proofScheduler = poolScheduler,
        proofScope = scope,
    )
    built = tracker
    entry.tracker = tracker
    entry.proofHost = proofHost
    entry.steamTransport = steamTransport
    pool?.register(entry)
    val handle: Any = js("Object.freeze(Object.create(null))")
    trackers.set(handle, entry)
    return handle
}

/**
 * The loop's proof port over the process's prover pool: a request returns at once, and its proof is made in a coroutine
 * of [scope] by the session, which queues it in the pool (earliest deadline first) and waits there for a slot, off the
 * tracker's cycle.
 *
 * @param queued how many requests wait for a slot in the pool now.
 * @param drop drops the deal's requests still waiting in the pool ([ProverPoolHost.dropDeal]).
 */
internal class PoolProofScheduler(
    private val scope: CoroutineScope,
    private val queued: () -> Int,
    private val drop: (dealId: String) -> Unit = {},
) : ProofScheduler {
    private val jobs = mutableMapOf<DealId, MutableList<Job>>()
    private val jobOf = mutableMapOf<ProofSession, Job>()

    /** The place the request takes behind those queued now; the pool orders by deadline, so it is an estimate. */
    override fun request(dealId: DealId, kind: ProofRequestKind, deadlineMs: Long?, session: ProofSession): Int {
        val position = queued() + 1
        val context = ProofRequestContext.refusingAtGrant(
            kind,
            deadlineMs,
            refuseAtGrant = session::refuseAtGrant,
            onStarted = session::onStarted,
            onFailing = { session.onOutcome(ProofOutcome.Failing) },
            onAttemptFailed = session::onAttemptFailed,
        )
        val job = scope.launch(context) {
            val outcome = try {
                ProofOutcome.Proved(session.prove())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A retryable failure never comes back (the pool holds the request and says `Failing` through the
                // context): this one ended the request, so the deal's next cycle asks again.
                ProofOutcome.Failed
            }
            session.onOutcome(outcome)
        }
        jobs.getOrPut(dealId) { mutableListOf() } += job
        jobOf[session] = job
        job.invokeOnCompletion {
            jobs[dealId]?.let { list ->
                list.remove(job)
                if (list.isEmpty()) jobs.remove(dealId)
            }
            if (jobOf[session] === job) jobOf.remove(session)
        }
        return position
    }

    /** The deal left tracking: its running proofs are stopped (their sessions never hear of them) and its queued requests dropped. */
    override fun cancel(dealId: DealId) {
        jobs[dealId]?.toList()?.forEach { it.cancel() }
        drop(dealId.value)
    }

    /** One request is no longer wanted: its coroutine is cancelled, which takes it out of the pool, queued or running. */
    override fun withdraw(dealId: DealId, session: ProofSession): Boolean {
        jobOf[session]?.cancel()
        return false
    }
}

/** How many requests of [pool] wait for a slot now. */
private fun queuedIn(pool: PoolEntry): Int = pool.host.requests().count { it.state == ProofState.Queued }

/** `{dealId, failure}`: `null` for a proof made, else the failure as a plain object, its texts redacted. */
private fun proofOutcome(dealId: String, failure: ProofFailure?): dynamic {
    val o = plainObject()
    o.dealId = dealId
    o.failure = failure?.let { js("JSON.parse")(ProofOutcomeJson.failure(it)) }
    return o
}

/**
 * What a tracker's handle stands for. Reachable only through [trackers], never from the handle.
 *
 * @property onEvent the host's event callback, if any: pool events (`ProofQueued`, `ProofStarted`, `ProofCancelled`) reach it
 *   with the tracker's `accountLabel`, as the loop's do.
 * @property outcome how a proof ended, to the host's `onProofOutcome`.
 */
private class TrackerEntry(
    val accountLabel: String,
    val scope: CoroutineScope,
    val pool: PoolEntry?,
    val onEvent: ((String) -> Unit)?,
    val outcome: (dealId: String, failure: ProofFailure?) -> Unit,
) {
    lateinit var tracker: HeadlessTracker
    var proofHost: NodeProofHost? = null
    var steamTransport: SteamHttpTransport? = null
    var started = false
    var stopped = false
}

/** What a pool's handle stands for: the host, and the trackers on it by their `accountLabel`. */
private class PoolEntry {
    lateinit var host: ProverPoolHost
    lateinit var notaryUrl: String
    var closed = false
    private val trackersByLabel = mutableMapOf<String, TrackerEntry>()

    fun holds(accountLabel: String): Boolean = accountLabel in trackersByLabel

    fun register(entry: TrackerEntry) {
        trackersByLabel[entry.accountLabel] = entry
    }

    fun release(entry: TrackerEntry) {
        if (trackersByLabel[entry.accountLabel] === entry) trackersByLabel.remove(entry.accountLabel)
    }

    /** A request's event to the host of the tracker it is for: a callback that throws is ignored. */
    fun route(event: PoolEvent) {
        val tracker = trackersByLabel[event.accountLabel] ?: return
        if (event is PoolEvent.Cancelled && event.running) {
            // The running proof's prover process was killed on purpose: its tracker's host is told how it ended.
            runCatching { tracker.outcome(event.dealId, ProofFailure.ProverKilled(KillCause.CANCELLED)) }
        }
        val emit = tracker.onEvent ?: return
        runCatching { emit(event.toJson()) }
    }
}

/** The event as the wire JSON the host reads, `accountLabel` included. */
internal fun PoolEvent.toJson(): String {
    val o = plainObject()
    when (this) {
        is PoolEvent.Queued -> {
            o.event = "ProofQueued"
            o.dealId = dealId
            o.kind = kind.wire()
            o.read = read?.wire()
            o.deadlineMs = deadlineMs?.toDouble()
            o.position = position
        }
        is PoolEvent.Started -> {
            o.event = "ProofStarted"
            o.dealId = dealId
            o.waitedMs = waitedMs.toDouble()
        }
        is PoolEvent.Cancelled -> {
            o.event = "ProofCancelled"
            o.dealId = dealId
            o.read = read?.wire()
        }
    }
    o.accountLabel = accountLabel
    return js("JSON.stringify")(o).unsafeCast<String>()
}

private fun ProofKind.wire(): String = when (this) {
    ProofKind.Status -> "status"
    ProofKind.HoldExpiry -> "hold_expiry"
}

/** A request of the pool as a plain object, as `ProofRequestState` declares it. */
private fun ProofRequest.toJs(): dynamic {
    val o = plainObject()
    o.accountLabel = accountLabel
    o.dealId = dealId
    o.kind = kind.wire()
    o.read = read?.wire()
    o.state = when (state) {
        ProofState.Queued -> "queued"
        ProofState.Proving -> "proving"
        ProofState.Failing -> "failing"
    }
    o.deadlineMs = deadlineMs?.toDouble()
    o.position = position
    o.predictedFinishMs = predictedFinishMs?.toDouble()
    o.atRisk = atRisk
    o.sinceMs = sinceMs.toDouble()
    return o
}

/** The JS `WeakMap`: a frozen handle can key it, unlike a Kotlin map, which hashes by writing into the key. */
private external class WeakMap<K : Any, V : Any> {
    fun get(key: K): V?

    fun set(key: K, value: V): WeakMap<K, V>
}

private val trackers = WeakMap<Any, TrackerEntry>()
private val pools = WeakMap<Any, PoolEntry>()
private val rateGuards = WeakMap<Any, RateGuard>()

/** The pool a handle stands for while it is open; `null` for a closed pool and for anything that is not a pool handle. */
private fun openPool(handle: Any?): PoolEntry? =
    if (jsTypeOf(handle) == "object" && handle != null) pools.get(handle)?.takeIf { !it.closed } else null

private const val UNKNOWN_HANDLE = "unknown tracker handle"
private const val STOPPED = "tracker stopped"

private fun lookup(handle: Any?): TrackerEntry? = if (jsTypeOf(handle) == "object" && handle != null) trackers.get(handle) else null

private fun entryOf(handle: Any): TrackerEntry {
    val entry = lookup(handle) ?: throw IllegalArgumentException(UNKNOWN_HANDLE)
    check(!entry.stopped) { STOPPED }
    return entry
}

private fun <T> refused(error: Throwable): Promise<T> = Promise.reject(error).unsafeCast<Promise<T>>()

/** Runs [block] on the handle's scope; refuses an unknown or stopped handle. */
private fun <T> call(handle: Any, block: suspend TrackerEntry.() -> T): Promise<T> {
    val entry = try {
        entryOf(handle)
    } catch (e: Throwable) {
        return refused(e)
    }
    return entry.scope.promise { entry.block() }
}

/** A Steam read's wire name in the host's views: `trade_offer`, `trade_status`, … */
private fun ProvenReadKind.wire(): String = name.lowercase()
