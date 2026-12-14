package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.adapter.host.CoroutineScheduler
import com.dmarket.p2p.tracker.adapter.host.NoOpEventObserver
import com.dmarket.p2p.tracker.adapter.host.PersistedDeviceIdStore
import com.dmarket.p2p.tracker.adapter.host.SystemClock
import com.dmarket.p2p.tracker.adapter.notary.NoOpNotaryProver
import com.dmarket.p2p.tracker.adapter.steam.NoOpSteamSessionRefresher
import com.dmarket.p2p.tracker.client.createMarketplaceHttpClient
import com.dmarket.p2p.tracker.client.createSteamHttpClient
import com.dmarket.p2p.tracker.client.marketplace.KtorMarketplaceClient
import com.dmarket.p2p.tracker.client.marketplace.RateLimitedException
import com.dmarket.p2p.tracker.client.marketplace.TradingApiAuthenticator
import com.dmarket.p2p.tracker.client.marketplace.TradingApiNotaryUpgradeSigner
import com.dmarket.p2p.tracker.client.marketplace.platformEd25519Signer
import com.dmarket.p2p.tracker.client.steam.HeaderSessionSteamOfferCanceller
import com.dmarket.p2p.tracker.client.steam.HeaderSessionSteamOfferCreator
import com.dmarket.p2p.tracker.client.steam.KtorSteamInventoryReader
import com.dmarket.p2p.tracker.client.steam.KtorSteamNotificationReader
import com.dmarket.p2p.tracker.client.steam.KtorSteamReadClient
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.marketplace.KeyChange
import com.dmarket.p2p.tracker.credential.marketplace.PushedTradingApiKey
import com.dmarket.p2p.tracker.credential.marketplace.TradingKeyPushResult
import com.dmarket.p2p.tracker.credential.steam.PushedSteamSession
import com.dmarket.p2p.tracker.credential.steam.SteamProxyRefusal
import com.dmarket.p2p.tracker.credential.steam.SteamProxyUpdate
import com.dmarket.p2p.tracker.credential.steam.SteamPushResult
import com.dmarket.p2p.tracker.game.Cs2GameAdapter
import com.dmarket.p2p.tracker.game.GameRegistry
import com.dmarket.p2p.tracker.loop.LoopConfig
import com.dmarket.p2p.tracker.loop.PersistedDealWriteClaimStore
import com.dmarket.p2p.tracker.loop.PersistedLoopStateStore
import com.dmarket.p2p.tracker.loop.PersistedNotaryProofThrottleStore
import com.dmarket.p2p.tracker.loop.PersistedOfferGuardStore
import com.dmarket.p2p.tracker.loop.PersistedSteamWriteThrottleStore
import com.dmarket.p2p.tracker.loop.PersistedTrackerProgressStore
import com.dmarket.p2p.tracker.loop.PersistedUnprovenClaimStore
import com.dmarket.p2p.tracker.loop.ProofScheduler
import com.dmarket.p2p.tracker.loop.TradeTrackerLoop
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.LifecycleEvent
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.TransactionId
import com.dmarket.p2p.tracker.model.marketplace.DirectiveOutcome
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatRequest
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.InventoryReport
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusReport
import com.dmarket.p2p.tracker.model.marketplace.TradingApiKey
import com.dmarket.p2p.tracker.model.marketplace.dealDeadlines
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.model.steam.TradeDraft
import com.dmarket.p2p.tracker.net.NetworkRedaction
import com.dmarket.p2p.tracker.net.STEAM_PROXY_MISSING_DETAIL
import com.dmarket.p2p.tracker.net.SteamProxy
import com.dmarket.p2p.tracker.notary.HostedNotaryProver
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import com.dmarket.p2p.tracker.port.host.EventObserver
import com.dmarket.p2p.tracker.port.marketplace.Ed25519Signer
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceClient
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceServerErrorException
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceUnauthorizedException
import com.dmarket.p2p.tracker.port.notary.NotaryProver
import com.dmarket.p2p.tracker.port.steam.CancelOfferResult
import com.dmarket.p2p.tracker.port.steam.CreateOfferResult
import com.dmarket.p2p.tracker.port.steam.SteamOfferCanceller
import com.dmarket.p2p.tracker.port.steam.SteamOfferCreator
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * What a headless host supplies from its platform. Nothing secret passes through it.
 *
 * @property storageFor where one Steam account's loop state persists — progress, claims, throttles, the device id —
 *   for the account DMarket links to the pushed key's ([AccountScopedStorage]): one location per account, so a
 *   process started with another account's key never reads the first one's state. Called with steamid64s only, and
 *   before anything is written. No secret is ever written to it.
 * @property eventObserver every lifecycle event the loop emits, after the tracker's own handling.
 * @property httpEngine the HTTP engine for both DMarket and Steam; `null` takes the platform's default.
 * @property signerFor builds the Ed25519 signer for a pushed key; throws when the key cannot sign. The platform's
 *   own by default.
 * @property proving how proofs are made; `null` makes none (the no-op prover), as before. Its host must take each
 *   proof's Steam leg through `HostedProofRequest.steamProxy` when one is set.
 * @property steamHttpEngine builds the engine of the tracker's Steam calls, given the tracker's [SteamRoute]: it must
 *   send every request through the proxy the route names when the request goes out (and directly while it names
 *   none), report each tunnel to the route, and fail a request it cannot tunnel with an error coded
 *   `STEAM_PROXY_UNREACHABLE` — never with a direct connection. `null`: Steam calls go out on [httpEngine], and a
 *   token pushed with a proxy is refused, since nothing here could honour it. DMarket calls never use it.
 */
class HeadlessPlatform(
    val storageFor: (SteamId) -> DeviceKeyValueStore,
    val clock: Clock = SystemClock(),
    val eventObserver: EventObserver = NoOpEventObserver,
    val httpEngine: HttpClientEngine? = null,
    val signerFor: suspend (TradingApiKey) -> Ed25519Signer = ::platformEd25519Signer,
    val proving: HeadlessProving? = null,
    val steamHttpEngine: ((SteamRoute) -> HttpClientEngine)? = null,
)

/**
 * One tracked deal as the backend named it: its [dealId], the Steam offer bound to it ([steamOfferId], `null` before one
 * is), and its deal record ([transactionId], `null` from a backend that does not send it). A deal id is reused when a
 * buyer buys the same offer again; the record and the offer tell the attempts apart.
 */
data class TrackedDealRef(val dealId: DealId, val steamOfferId: OfferId?, val transactionId: TransactionId?)

/**
 * What a [HeadlessTracker] holds right now, without either secret.
 *
 * @property hasTradingApiKey whether a DMarket key is held.
 * @property steamTokenSteamId the Steam account of the held token; `null` before the first accepted push.
 * @property steamTokenExpiresAt when the held token expires; it stays held, expired, until a fresh one is pushed.
 * @property linkedSteamId the Steam account the last heartbeat named as linked to the DMarket account.
 * @property readySince since when, as of the last cycle, the tracker has owed heartbeats — a key held, and a live
 *   token or a bound account; `null` while it does not. A heartbeat is owed only from then.
 * @property trackedDeals the deals the last heartbeat asked this device to track, each with what tells one attempt of a
 *   deal from another: the Steam offer the backend bound to it and its deal record ([TrackedDealRef]). A deal id is
 *   reused when a buyer buys the same offer again.
 * @property clockOffset how far DMarket's clock (the `Date` of its last reply) is ahead of this host's; `null`
 *   before a reply. Past [HeadlessTracker.MAX_CLOCK_SKEW] the gateway refuses every signature.
 * @property steamNotLinked whether the last heartbeat was refused because the DMarket account links no Steam
 *   account (`403 P2P_STEAM_NOT_LINKED`); cleared by the next heartbeat that comes back.
 * @property updateRequired whether the last heartbeat said this version is below DMarket's minimum for the platform.
 * @property updateDueTime when, per the last heartbeat, a minimum this version is below comes into force.
 * @property dealDeadlines when each deal the last heartbeat named lapses: the earlier of its phase deadline and its
 *   `create_offer`'s create deadline. A deal the backend gave no deadline for is absent.
 * @property steamProxyUnreachable whether the last attempt through the Steam proxy pushed with the token failed: no
 *   Steam call goes out, and none falls back to a direct connection, until one gets through it or another proxy (or
 *   none) is pushed. The proxy itself is never in the state.
 * @property steamProxyUnreachableSince since when, while [steamProxyUnreachable].
 * @property steamProxyHeld whether a Steam proxy is held with the token: never which one.
 * @property steamProxyRequired whether no Steam traffic may go direct: the host's `requireSteamProxy`, or a proxy held
 *   once (the tracker pins itself to one; another may replace it, none may not).
 * @property cycleStartedAt when the cycle running now started; `null` between cycles. A cycle that never returns keeps
 *   it set: that is a stall.
 * @property lastCycleEndedAt when the last cycle ended, finished or threw; `null` before the first.
 * @property nextCycleDueAt when the driver's next cycle is due; `null` before [HeadlessTracker.start].
 */
data class HeadlessTrackerState(
    val hasTradingApiKey: Boolean,
    val steamTokenSteamId: SteamId?,
    val steamTokenExpiresAt: Instant?,
    val linkedSteamId: SteamId?,
    val readySince: Instant?,
    val trackedDeals: List<TrackedDealRef> = emptyList(),
    val clockOffset: Duration? = null,
    val steamNotLinked: Boolean = false,
    val updateRequired: Boolean = false,
    val updateDueTime: Instant? = null,
    val dealDeadlines: Map<DealId, Instant> = emptyMap(),
    val steamProxyUnreachable: Boolean = false,
    val steamProxyUnreachableSince: Instant? = null,
    val steamProxyHeld: Boolean = false,
    val steamProxyRequired: Boolean = false,
    val cycleStartedAt: Instant? = null,
    val lastCycleEndedAt: Instant? = null,
    val nextCycleDueAt: Instant? = null,
) {
    /** The ids of [trackedDeals], in their order: derived, so the two never disagree. */
    val trackedDealIds: List<DealId> get() = trackedDeals.map { it.dealId }

    /** Whether a proxy is required and none is held: nothing reaches Steam until a token is pushed with one. */
    val steamProxyMissing: Boolean get() = steamProxyRequired && !steamProxyHeld

    /** Whether [clockOffset] is past what the gateway's signature check allows. */
    val clockSkewed: Boolean get() = clockOffset?.let { it.absoluteValue > HeadlessTracker.MAX_CLOCK_SKEW } ?: false
}

/**
 * The tracker loop composed for a host with no browser and no UI, and its driver. The host pushes the DMarket
 * Trading API key ([pushTradingApiKey]) and a Steam access token ([pushSteamToken]); both stay in memory.
 *
 * The loop is the browser extension's, with these differences:
 *  - DMarket calls are signed with the pushed key ([TradingApiAuthenticator]), not a session token.
 *  - The Steam session is the pushed token, held by [PushedSteamSession]: `steamLoginSecure` is built from it per
 *    request, and the `sessionid` double-submit value is generated once per tracker. Nothing refreshes it — the
 *    host pushes a fresh one.
 *  - The account binding fails closed (`requireLinkedSteamId`), and no create starts on a token with less than
 *    [MIN_WRITE_TOKEN_LIFETIME] left.
 *  - A `create_offer` that never reached Steam — refused by the account or buyer-role guard, or deferred — is never
 *    reported `FAILED`, which DMarket reads as the seller failing to deliver; its lease lapses instead.
 *  - A `create_offer` Steam did not answer (a timeout, a refused connection) is not reported `FAILED` either: its deal
 *    is held and later cycles look for the offer among the account's sent offers — reported with its id when found,
 *    `failed` when still missing [UNANSWERED_CREATE_GRACE] after the attempt (`LoopConfig.unansweredCreateGrace`).
 *  - `foreground` follows the token, not a mode: `true` while the token has [MIN_FOREGROUND_TOKEN_LIFETIME] left and no
 *    heartbeat has named another account as linked — from the first heartbeat on, since the gateway checks the
 *    account itself. DMarket counts the tracker present only then.
 *  - It does not heartbeat at all until a key and a live token are held. Once a heartbeat has bound the account, a
 *    token that expires or is missing does not stop the heartbeat: it goes on for the bound account with
 *    `foreground: false`, and nothing touches Steam until a fresh token is pushed. After a restart nothing is bound
 *    (nothing is kept across one), so it waits for both pushes again.
 *  - It serves one DMarket account: a pushed key for another one is refused ([pushTradingApiKey]).
 *
 * Proofs are made only when the platform supplies [HeadlessPlatform.proving]: its host runs each one, with the
 * notary upgrade signed by the pushed key. No proof starts on a token with less than [MIN_WRITE_TOKEN_LIFETIME] left.
 *
 * Build one per process and Steam account: the persisted stores' locks are what serialise the loop's writes.
 *
 * @param scope runs the driver ([start]) and the cycle a push triggers.
 * @param baseUrl the DMarket gateway.
 * @param steamWrites `false` for an account that only buys: no Steam offer is created or cancelled, whatever is
 *   leased — the writers are not even built, and the loop drops such a directive unreported, so its lease lapses to
 *   a device that writes. Reads, reports and the heartbeat are unchanged.
 * @param random the draws behind the 429 backoff's jitter and the loop's own.
 * @param requireSteamProxy fail closed without a Steam proxy from the start, for a host that knows this account uses
 *   one (it pinned it before a restart): no token is held without one ([pushSteamToken] refuses a push that would
 *   leave none, `Clear` included), so there is no heartbeat, no Steam call and no proof until one is; the host hears
 *   [LifecycleEvent.SteamProxyMissing]. The Steam transport and the prover refuse to go direct as well, a backstop
 *   behind that. Without it the tracker pins itself on the first proxy it holds, from when on the same holds. Needs
 *   [HeadlessPlatform.steamHttpEngine], which must honour [SteamRoute.proxyRequired].
 * @param startDelay how long after [start] the first cycle waits, so that many trackers started together do not heartbeat
 *   together; a push's cycle waits for it too. Nothing before [start] is delayed.
 * @param rateGuard the process's edge rate guard, shared by every tracker: every DMarket request goes through it.
 * @param proofScheduler where the loop's proofs are made: each is handed over and the cycle goes on, and a proof made is
 *   delivered by a coroutine of [proofScope]. `null` makes each proof inside the cycle.
 * @param proofScope runs the delivery of a finished proof; [scope] by default. A host whose proofs run in a scope of
 *   their own passes it, so a delivery never waits on the driver's.
 */
class HeadlessTracker(
    private val platform: HeadlessPlatform,
    private val scope: CoroutineScope,
    private val baseUrl: String = TrackerConfig.DEFAULT_DMARKET_BASE_URL,
    private val tunables: TrackerConfig = TrackerConfig.defaults(),
    private val steamWrites: Boolean = true,
    private val random: Random = Random.Default,
    private val requireSteamProxy: Boolean = false,
    private val startDelay: Duration = Duration.ZERO,
    private val rateGuard: RateGuard? = null,
    private val proofScheduler: ProofScheduler? = null,
    private val proofScope: CoroutineScope = scope,
) {
    init {
        require(!startDelay.isNegative()) { "startDelay must not be negative" }
        require(!requireSteamProxy || platform.steamHttpEngine != null) {
            "requireSteamProxy needs a platform whose Steam engine goes through the proxy"
        }
    }

    private val clock = platform.clock

    // Read at each directive; written by [setSteamWrites]. No @Volatile: JS is single-threaded; JVM callers share one scope.
    private var writesSteam = steamWrites

    // Set by [start]: no cycle goes out before it. Written once.
    private var firstCycleNotBefore: Instant? = null

    // When the wake the driver armed last is due; read only once [start] has been called. No @Volatile, as below.
    private var nextCycleDueAt: Instant? = null
    private val key = PushedTradingApiKey(platform.signerFor)
    internal val steam = PushedSteamSession(clock, requireProxy = requireSteamProxy) { loop.linkedSteamId }
    private val scheduler = CoroutineScheduler(scope)
    private val cycleMutex = Mutex()
    private val storage = AccountScopedStorage(platform.storageFor) { steam.credential?.subjectSteamId }
    private val deviceIds = PersistedDeviceIdStore(storage)
    private val requestTimeoutMs = tunables.http.requestTimeoutMs.toLong()
    private val marketplaceHttp =
        platform.httpEngine?.let { createMarketplaceHttpClient(it, requestTimeoutMs, describeTransportCauses = true) }
            ?: createMarketplaceHttpClient(requestTimeoutMs = requestTimeoutMs, describeTransportCauses = true)

    // Written under cycleMutex only. No @Volatile: JS is single-threaded; JVM callers share one scope.
    private var readySince: Instant? = null

    // Written by the marketplace calls, the loop's and the key check's. No @Volatile, as above.
    private var clockOffset: Duration? = null
    private var steamNotLinked = false
    private var rateLimitedUntil: Instant? = null
    private var updateRequired = false
    private var updateDueTime: Instant? = null
    private var dealDeadlines: Map<DealId, Instant> = emptyMap()
    private val rateLimitBackoff = RateLimitBackoff(random)

    private val observer = EventObserver { event ->
        if (event is LifecycleEvent.HeartbeatSent) steam.heartbeatReturned()
        platform.eventObserver.onEvent(event)
    }

    /** Where the Steam traffic goes: the proxy pushed with the token, read by every Steam connection, and its health. */
    internal val steamRoute = SteamRoute(clock, required = { requireSteamProxy || steam.proxyPinned }) { steam.proxy }

    /** The proxy the last [reportSteamRoute] told the host was unreachable; `null` after none, or after its return. */
    private var reportedDownProxy: SteamProxy? = null

    /** Whether the host was last told the required proxy is missing ([reportProxyMissing]). */
    private var reportedProxyMissing = false

    private val steamSessionId = newSteamSessionId()
    private val authenticator = TradingApiAuthenticator({ key.key }, clock, platform.signerFor)

    /** What proves for the loop: the platform's host when it gave one, the no-op prover otherwise. */
    internal val prover: NotaryProver = platform.proving?.let { proving ->
        HostedNotaryProver(
            host = proving.host,
            upgrade = TradingApiNotaryUpgradeSigner(authenticator, tunables.notary.notaryUrl),
            clock = clock,
            steamSessionId = steamSessionId,
            maxConcurrency = proving.maxConcurrency,
            gated = proving.gated,
            minTokenLifetime = MIN_WRITE_TOKEN_LIFETIME,
            route = steamRoute,
        )
    } ?: NoOpNotaryProver

    internal val loop: TradeTrackerLoop = buildLoop()

    /**
     * Starts the driver: the first cycle after the start delay, then one per wake the loop asks for. Until now no cycle
     * ran, whatever was pushed: a push only marked the first cycle due.
     *
     * @param startDelay replaces the constructor's delay, counted from this call; `null` keeps the constructor's.
     */
    fun start(startDelay: Duration? = null) {
        require(startDelay == null || !startDelay.isNegative()) { "startDelay must not be negative" }
        if (firstCycleNotBefore == null) {
            firstCycleNotBefore = clock.now() + (startDelay ?: this.startDelay)
            nextCycleDueAt = firstCycleNotBefore
        }
        scope.launch { scheduler.ticks.collect { cycle() } }
        scope.launch { cycle() }
    }

    /**
     * Switches Steam writes (creating and cancelling offers) on or off on the running tracker: the next directive takes
     * the new value, with no restart. Off, a leased create or cancel is refused as with `steamWrites` off at build;
     * the heartbeat, reads, reports and proofs are unchanged.
     */
    fun setSteamWrites(enabled: Boolean) {
        writesSteam = enabled
    }

    /**
     * Runs one loop cycle when the tracker owes heartbeats, and arms the next wake either way. Without a key, or
     * with neither a live token nor a bound account, it neither heartbeats nor touches Steam; it re-checks every
     * [IDLE_RECHECK] and on every push.
     */
    suspend fun cycle() {
        awaitFirstCycleSlot()
        cycleMutex.withLock {
            try {
                runCycle()
            } finally {
                // Every Steam connection opens inside a cycle, so a change in the proxy's health is told at its end.
                reportSteamRoute()
            }
        }
    }

    /** Holds a cycle back until the delay after [start] has passed. */
    private suspend fun awaitFirstCycleSlot() {
        val notBefore = firstCycleNotBefore ?: return
        val wait = notBefore - clock.now()
        if (wait > Duration.ZERO) delay(wait)
    }

    private suspend fun runCycle() {
        if (!heartbeating()) {
            readySince = null
            arm(IDLE_RECHECK)
            return
        }
        if (readySince == null) readySince = clock.now()
        // DMarket asked for quiet: no call at all until then, a push's nudge included.
        rateLimitWait()?.let {
            arm(it)
            return
        }
        loop.runOnceReporting()
        arm(maxOf(loop.nextWakeDelay(), rateLimitWait() ?: Duration.ZERO))
    }

    /** Arms the next wake [delay] from now, and remembers when it is due ([HeadlessTrackerState.nextCycleDueAt]). */
    private fun arm(delay: Duration) {
        nextCycleDueAt = clock.now() + delay
        scheduler.schedule(delay)
    }

    /**
     * Tells the host when the Steam proxy became unreachable ([LifecycleEvent.SteamProxyUnreachable], with the deals
     * held back) and when that ended ([LifecycleEvent.SteamProxyRecovered]); once each per proxy, not every cycle. A
     * proxy pushed in place of an unreachable one that is unreachable too is told as its own outage, with its own
     * detail, and no recovery in between.
     */
    private suspend fun reportSteamRoute() {
        reportProxyMissing()
        val down = steamRoute.proxy?.takeIf { steamRoute.isUnreachable }
        if (down == reportedDownProxy) return
        reportedDownProxy = down
        val event = if (down != null) {
            LifecycleEvent.SteamProxyUnreachable(loop.trackedDealIds.map { it.value }, steamRoute.detail ?: "no detail")
        } else {
            LifecycleEvent.SteamProxyRecovered
        }
        runCatching { observer.onEvent(event) }
    }

    /**
     * Tells the host when a required proxy is missing ([LifecycleEvent.SteamProxyMissing]) and when a token was held
     * with one after it ([LifecycleEvent.SteamProxyRecovered]); once each, not every cycle or push.
     */
    private suspend fun reportProxyMissing() {
        val missing = steamRoute.isProxyMissing
        if (missing == reportedProxyMissing) return
        // Set before the event: a push and a cycle's end that both report it say it once.
        reportedProxyMissing = missing
        val event = if (missing) {
            LifecycleEvent.SteamProxyMissing(loop.trackedDealIds.map { it.value }, STEAM_PROXY_MISSING_DETAIL)
        } else {
            LifecycleEvent.SteamProxyRecovered
        }
        runCatching { observer.onEvent(event) }
    }

    private fun rateLimitWait(): Duration? = rateLimitedUntil?.let { it - clock.now() }?.takeIf { it > Duration.ZERO }

    /** DMarket answered 429: nothing more goes to it for the wait [RateLimitBackoff] gives. */
    private fun rateLimited(retryAfterSeconds: Long?) {
        rateLimitedUntil = clock.now() + rateLimitBackoff.refused(retryAfterSeconds)
    }

    private fun answered() {
        rateLimitBackoff.answered()
    }

    /**
     * Holds the DMarket Trading API key pair, once a signer has been built for it.
     *
     * One tracker serves one DMarket account, so a key other than the one held replaces it only after a heartbeat
     * signed with it ([checkKey]) names the Steam account the held key is bound to. A key for another account is
     * refused ([TradingKeyPushResult.AccountChanged]), and so is one DMarket refuses or that could not be checked:
     * the held key and the binding stay. The first key heartbeats at once; a rotated one does not, its check was
     * that heartbeat. A key that replaced one with no account bound yet unbinds until its own heartbeat comes back.
     *
     * With [checked] the host has already checked the key with DMarket ([checkTradingApiKey]): it is held without
     * that heartbeat, and reported as [KeyChange.REPLACED] (or [KeyChange.SAME]) whether or not a key was held: a key
     * the host vouched for was not taken on a first sight. Which account it belongs to is the host's to have compared.
     */
    suspend fun pushTradingApiKey(publicKey: String, secretKey: String, checked: Boolean = false): TradingKeyPushResult {
        val pushed = if (checked) key.push(publicKey, secretKey) else key.push(publicKey, secretKey, ::checkKey)
        val push = if (checked && pushed is TradingKeyPushResult.Held && pushed.change == KeyChange.FIRST) {
            pushed.copy(change = KeyChange.REPLACED)
        } else {
            pushed
        }
        if (push is TradingKeyPushResult.Held) {
            when (push.change) {
                KeyChange.FIRST -> nudge()
                KeyChange.REPLACED -> {
                    steam.forgetLinkedAccount()
                    nudge()
                }
                KeyChange.SAME, KeyChange.ROTATED -> Unit
            }
        }
        return push
    }

    /**
     * Answers for [candidate] replacing [held]: one heartbeat signed with it, for the held token's Steam account and
     * this device, sent beside the loop rather than through it, so the loop's schedule and state stay as they were.
     * The directives it leases are leased to this device, so the loop's next heartbeat is served them again.
     *
     * The candidate passes when its heartbeat names the account the held key is bound to ([KeyChange.ROTATED]),
     * or when none is bound yet ([KeyChange.REPLACED]).
     *
     * With no token ever held it is taken unchecked ([KeyChange.REPLACED]): a heartbeat names a Steam account, and
     * there is none to name — and none to protect either, since without a token nothing has heartbeat and nothing is
     * bound. The binding stays unverified until the first heartbeat after a token is pushed: that one is signed with
     * the key held then and takes the binding from its answer, and every key pushed after it is checked against it.
     */
    private suspend fun checkKey(candidate: TradingApiKey, held: TradingApiKey): TradingKeyPushResult {
        val replaced = TradingKeyPushResult.Held(candidate.publicKey, KeyChange.REPLACED)
        val steamId = steam.credential?.subjectSteamId ?: return replaced
        val request = HeartbeatRequest(
            clientVersion = TradeTrackerCore.VERSION,
            platform = RuntimeSurface.Headless.platformWireName,
            foreground = false,
            steamId = steamId,
            deviceId = deviceIds.current(),
        )
        val client = KtorMarketplaceClient(
            httpClient = marketplaceHttp,
            baseUrl = baseUrl,
            authenticator = TradingApiAuthenticator({ candidate }, clock, platform.signerFor),
            onServerDate = ::heardServerDate,
        )
        val unverified = { reason: String -> TradingKeyPushResult.Unverified(candidate.publicKey, reason) }
        val heartbeat = try {
            client.heartbeat(request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: MarketplaceUnauthorizedException) {
            // A refused signature says nothing about the key while the clock it was made with is off.
            if (state().clockSkewed) return unverified(CLOCK_SKEWED)
            return TradingKeyPushResult.Invalid(KEY_REFUSED)
        } catch (e: MarketplaceServerErrorException) {
            return when {
                // The key's account links no Steam account, so it is not the account the held key is bound to.
                e.errorCode == STEAM_NOT_LINKED_CODE -> steam.boundSteamId()
                    ?.let { TradingKeyPushResult.AccountChanged(candidate.publicKey, held.publicKey, it, null) }
                    ?: TradingKeyPushResult.Invalid(KEY_ACCOUNT_NOT_LINKED)
                e.statusCode == HTTP_FORBIDDEN -> TradingKeyPushResult.Invalid(KEY_REFUSED)
                else -> unverified("its heartbeat failed: HTTP ${e.statusCode}")
            }
        } catch (e: RateLimitedException) {
            rateLimited(e.retryAfterSeconds)
            return unverified("its heartbeat was rate-limited")
        } catch (_: Throwable) {
            return unverified("its heartbeat did not come back")
        }
        val bound = steam.boundSteamId() ?: return replaced
        if (heartbeat.linkedSteamId == bound) return TradingKeyPushResult.Held(candidate.publicKey, KeyChange.ROTATED)
        return TradingKeyPushResult.AccountChanged(candidate.publicKey, held.publicKey, bound, heartbeat.linkedSteamId)
    }

    /**
     * Checks and holds a Steam access token; [PushedSteamSession] says which one is held. A held one heartbeats at once.
     *
     * [proxy] says what becomes of the proxy the account's Steam traffic goes through, held with the token: a renewal
     * ([SteamProxyUpdate.Keep], the default) keeps it, so a push that names none never moves the account back to the
     * host's address; [SteamProxyUpdate.Use] replaces it, [SteamProxyUpdate.Clear] drops it. A refused token changes
     * neither. Every Steam call and every proof's Steam leg tunnels through the held proxy; one that cannot fails and
     * is never sent directly. [SteamProxyUpdate.Use] is refused ([SteamPushResult.Invalid]) on a platform with no
     * [HeadlessPlatform.steamHttpEngine], which could not honour it. Nothing returns or reports the proxy.
     *
     * The proxy is optional but sticky: once one has been held, [SteamProxyUpdate.Clear] is refused
     * ([SteamPushResult.ProxyRefused], [SteamProxyRefusal.LOCKED]) and changes nothing. With `requireSteamProxy` a push
     * that would leave no proxy held is refused too ([SteamProxyRefusal.REQUIRED]); while none is held that is told
     * once as [LifecycleEvent.SteamProxyMissing], and the push that holds one ends it
     * ([LifecycleEvent.SteamProxyRecovered]).
     */
    suspend fun pushSteamToken(accessToken: String, proxy: SteamProxyUpdate = SteamProxyUpdate.Keep): SteamPushResult =
        steamPushed(proxy) { steam.push(accessToken, proxy) }

    /**
     * Replaces the proxy of the held Steam token, keeping the token; the proxy rules of [pushSteamToken]. With no token
     * held it answers [SteamPushResult.Invalid] and changes nothing.
     */
    suspend fun pushSteamProxy(proxy: SteamProxyUpdate): SteamPushResult = steamPushed(proxy) { steam.pushProxy(proxy) }

    private suspend fun steamPushed(proxy: SteamProxyUpdate, push: suspend () -> SteamPushResult): SteamPushResult {
        if (proxy is SteamProxyUpdate.Use && platform.steamHttpEngine == null) return SteamPushResult.Invalid(PROXY_UNSUPPORTED)
        val push = push()
        // What went out on the old route stops now: a direct call in flight must not follow a redirect past a first proxy.
        if (push is SteamPushResult.Held && push.proxyChanged) steamRoute.proxyMoved()
        reportProxyMissing()
        if (push is SteamPushResult.Held) nudge()
        return push
    }

    fun state(): HeadlessTrackerState {
        val credential = steam.credential
        return HeadlessTrackerState(
            hasTradingApiKey = key.key != null,
            steamTokenSteamId = credential?.subjectSteamId,
            steamTokenExpiresAt = credential?.expiresAt,
            linkedSteamId = loop.linkedSteamId,
            readySince = readySince,
            trackedDeals = loop.trackedDeals.map { TrackedDealRef(it.dealId, it.steamOfferId, it.transactionId?.let(::TransactionId)) },
            clockOffset = clockOffset,
            steamNotLinked = steamNotLinked,
            updateRequired = updateRequired,
            updateDueTime = updateDueTime,
            dealDeadlines = dealDeadlines,
            steamProxyUnreachable = steamRoute.isUnreachable,
            steamProxyUnreachableSince = steamRoute.unreachableSince,
            steamProxyHeld = steamRoute.proxy != null,
            steamProxyRequired = steamRoute.proxyRequired,
            cycleStartedAt = loop.cycleInFlightSince,
            lastCycleEndedAt = loop.lastCycleEndedAt,
            // Before [start] there is no driver, so no cycle is due.
            nextCycleDueAt = nextCycleDueAt.takeIf { firstCycleNotBefore != null },
        )
    }

    private fun heartbeating(): Boolean = key.key != null && (steam.ready() || steam.boundSteamId() != null)

    private fun heardServerDate(serverNow: Instant) {
        clockOffset = serverNow - clock.now()
    }

    /**
     * The loop's marketplace client, watched for what only the heartbeat says about the account: the linked Steam
     * account its state is kept under ([AccountScopedStorage.confirm]), and the one refusal the account's owner has to
     * fix on DMarket — no Steam account linked, which the loop itself reads as any other refused heartbeat.
     */
    private inner class AccountWatch(private val client: MarketplaceClient) : MarketplaceClient {
        override suspend fun heartbeat(request: HeartbeatRequest): HeartbeatResponse = try {
            watched { client.heartbeat(request) }.also { response ->
                steamNotLinked = false
                // Taken from every heartbeat that comes back, like the loop's tracking list it sits beside.
                dealDeadlines = response.dealDeadlines()
                response.linkedSteamId?.let { storage.confirm(it) }
                // A heartbeat for another account's Steam id is answered without being forwarded, and carries
                // neither signal: it says nothing about this version.
                if (response.linkedSteamId == request.steamId) {
                    updateRequired = response.updateRequired
                    updateDueTime = response.updateDueTime
                }
            }
        } catch (e: MarketplaceServerErrorException) {
            steamNotLinked = e.errorCode == STEAM_NOT_LINKED_CODE
            throw e
        }

        override suspend fun reportTradeStatus(reports: List<TradeStatusReport>) = watched { client.reportTradeStatus(reports) }

        override suspend fun submitProof(proof: ProofSubmission) = watched { client.submitProof(proof) }

        override suspend fun reportDirectives(outcomes: List<DirectiveOutcome>) = watched { client.reportDirectives(outcomes) }

        override suspend fun reportInventory(report: InventoryReport) = watched { client.reportInventory(report) }

        override suspend fun acceptDeal(id: DealId) = watched { client.acceptDeal(id) }

        override suspend fun startDelivery(id: DealId) = watched { client.startDelivery(id) }

        override suspend fun getDeal(id: DealId) = watched { client.getDeal(id) }

        /** Every call, for the 429s that quiet the tracker ([rateLimited]) and the answers that end a streak. */
        private suspend fun <T> watched(call: suspend () -> T): T = try {
            (if (rateGuard != null) rateGuard.guarded(call) else call()).also { answered() }
        } catch (e: RateLimitedException) {
            rateLimited(e.retryAfterSeconds)
            throw e
        }
    }

    /** A push changed what the tracker can do: heartbeat now instead of at the next scheduled wake, once started and past the first-cycle slot. */
    private fun nudge() {
        scope.launch {
            loop.forceHeartbeatNow()
            // Before [start] the push only marks the first cycle due: [start] runs it at its slot, never during the push.
            if (firstCycleNotBefore != null) cycle()
        }
    }

    private fun buildLoop(): TradeTrackerLoop {
        val secretParams = NetworkRedaction.plusSecretParam(tunables.steamEndpoints.paramAccessToken)
        // Steam's own engine when the platform has one: it alone goes through the account's proxy.
        val steamHttp = (platform.steamHttpEngine?.invoke(steamRoute) ?: platform.httpEngine)
            ?.let { createSteamHttpClient(it, requestTimeoutMs, secretParamNames = secretParams, describeTransportCauses = true) }
            ?: createSteamHttpClient(requestTimeoutMs = requestTimeoutMs, secretParamNames = secretParams, describeTransportCauses = true)
        val community = tunables.steamEndpoints.communityBaseUrl
        val adapter = Cs2GameAdapter(tunables.game)
        val sessionId = steamSessionId
        val creator = SwitchedOfferCreator(HeaderSessionSteamOfferCreator(steamHttp, sessionId, community, adapter)) { writesSteam }
        val canceller = SwitchedOfferCanceller(HeaderSessionSteamOfferCanceller(steamHttp, sessionId, community)) { writesSteam }
        return TradeTrackerCore(GameRegistry.v1(tunables.game)).createLoop(
            config = LoopConfig(
                clientVersion = TradeTrackerCore.VERSION,
                surface = RuntimeSurface.Headless,
                mode = TrackerMode.Background,
                tunables = tunables,
                requireLinkedSteamId = true,
                minWriteTokenLifetime = MIN_WRITE_TOKEN_LIFETIME,
                foregroundMinTokenLifetime = MIN_FOREGROUND_TOKEN_LIFETIME,
                heartbeatWithoutCredential = true,
                steamWrites = steamWrites,
                steamWritesSwitch = { writesSteam },
                reportUnsentCreates = false,
                unansweredCreateGrace = UNANSWERED_CREATE_GRACE,
                checkFailedCancels = true,
                // Off until DMarket accepts `not_actionable`: until then a spent cancel reports `failed`, as before.
                reportNotActionable = false,
            ),
            marketplace = AccountWatch(
                KtorMarketplaceClient(
                    httpClient = marketplaceHttp,
                    baseUrl = baseUrl,
                    authenticator = authenticator,
                    retry = tunables.marketplaceRetry,
                    maxReportBodyBytes = tunables.http.maxReportBodyBytes ?: MAX_REPORT_BODY_BYTES,
                    onServerDate = ::heardServerDate,
                ),
            ),
            steamReader = KtorSteamReadClient(steamHttp, tunables.steamEndpoints),
            scraper = steam.scraper,
            scheduler = scheduler,
            deviceId = deviceIds,
            vault = steam.vault,
            clock = clock,
            notary = prover,
            offerCreator = creator,
            offerCanceller = canceller,
            inventoryReader = KtorSteamInventoryReader(
                httpClient = steamHttp,
                communityBaseUrl = community,
                adapter = adapter,
                pageCount = tunables.steamEndpoints.inventoryPageCount,
                maxPages = tunables.steamEndpoints.inventoryMaxPages,
            ),
            sessionRefresher = NoOpSteamSessionRefresher,
            progress = PersistedTrackerProgressStore(storage),
            claims = PersistedDealWriteClaimStore(storage),
            unprovenClaims = PersistedUnprovenClaimStore(storage),
            offerGuard = PersistedOfferGuardStore(storage),
            throttle = PersistedSteamWriteThrottleStore(limits = tunables.steamWrites, storage = storage),
            notaryThrottle = PersistedNotaryProofThrottleStore(limits = tunables.notary.breaker, storage = storage),
            loopState = PersistedLoopStateStore(storage),
            directivesEnabled = true,
            eventObserver = observer,
            notifications = KtorSteamNotificationReader(steamHttp, tunables.steamEndpoints),
            random = random,
            proofScheduler = proofScheduler,
            reportScope = proofScope,
        )
    }

    companion object {
        /** Under this much token life no create starts: the seller could not confirm it before the session ends. */
        val MIN_WRITE_TOKEN_LIFETIME: Duration = 30.minutes

        /**
         * Under this much token life the heartbeat stops claiming the device present. DMarket keeps a seller present
         * for a few heartbeat cadences after the last `foreground: true` (about 5 minutes), and a buyer can
         * accept a deal against that tail; the margin over [MIN_WRITE_TOKEN_LIFETIME] lets the create of such a deal
         * still start, instead of being deferred until the deal freezes with the buyer's funds held.
         */
        val MIN_FOREGROUND_TOKEN_LIFETIME: Duration = MIN_WRITE_TOKEN_LIFETIME + 10.minutes

        /**
         * Default report body cap ([com.dmarket.p2p.tracker.config.HttpConfig.maxReportBodyBytes]). Every request
         * here is signed, and a gateway that spools a body past its buffer checks the signature against an empty
         * body; the buffer is not known exactly but sits below 9.8 KB, so this stays clear of an 8 KiB one.
         */
        const val MAX_REPORT_BODY_BYTES: Int = 7 * 1024

        /** How often a tracker that may not act yet re-checks, besides every push. */
        val IDLE_RECHECK: Duration = 30.seconds

        /**
         * How far this host's clock may be off DMarket's before it is reported: the window inside which the gateway
         * accepts a signature, so a clock past it is the reason every signature is refused.
         */
        val MAX_CLOCK_SKEW: Duration = 120.seconds

        /**
         * How long after a create Steam did not answer its offer may still be missing from the sent offers before
         * the create counts as not made. Covers Steam finishing a request this host stopped waiting for (the 30 s
         * request timeout) and its offer list lagging the write. With the 60 s poll floor the first read lands about a
         * minute after the attempt and finds a slow offer; the second, two minutes in, may conclude it is absent —
         * well inside the 15-minute claim and any create deadline.
         */
        val UNANSWERED_CREATE_GRACE: Duration = 2.minutes

        /** [RateLimitBackoff.BASE]. */
        val RATE_LIMIT_BACKOFF_BASE: Duration = RateLimitBackoff.BASE

        /** [RateLimitBackoff.MAX]. */
        val RATE_LIMIT_BACKOFF_MAX: Duration = RateLimitBackoff.MAX

        /** The gateway's refusal of a heartbeat for an account that links no Steam account. */
        const val STEAM_NOT_LINKED_CODE: String = "P2P_STEAM_NOT_LINKED"

        private const val KEY_REFUSED = "DMarket refused the key"
        private const val KEY_ACCOUNT_NOT_LINKED = "the key's DMarket account has no Steam account linked"
        private const val CLOCK_SKEWED = "DMarket refused its signature, and this host's clock is off DMarket's by more than two minutes"
        private const val PROXY_UNSUPPORTED = "this host cannot send Steam traffic through a proxy"
        private const val HTTP_FORBIDDEN = 403
    }
}

/** The creator while Steam writes are on, the refusing one while they are off: read at each call. */
private class SwitchedOfferCreator(private val writer: SteamOfferCreator, private val on: () -> Boolean) : SteamOfferCreator {
    override suspend fun createOffer(credential: SteamCredential, draft: TradeDraft): CreateOfferResult =
        if (on()) writer.createOffer(credential, draft) else RefusedOfferWrites.createOffer(credential, draft)
}

/** The canceller while Steam writes are on, the refusing one while they are off: read at each call. */
private class SwitchedOfferCanceller(private val writer: SteamOfferCanceller, private val on: () -> Boolean) : SteamOfferCanceller {
    override suspend fun cancelOffer(credential: SteamCredential, offerId: OfferId): CancelOfferResult =
        if (on()) writer.cancelOffer(credential, offerId) else RefusedOfferWrites.cancelOffer(credential, offerId)
}

/** The offer writers while Steam writes are off: the loop never calls them; if it did, nothing is sent. */
private object RefusedOfferWrites : SteamOfferCreator, SteamOfferCanceller {
    private const val REFUSED = "offer writes are disabled on this client"

    override suspend fun createOffer(credential: SteamCredential, draft: TradeDraft): CreateOfferResult = CreateOfferResult.Failed(REFUSED)

    override suspend fun cancelOffer(credential: SteamCredential, offerId: OfferId): CancelOfferResult = CancelOfferResult.Refused(REFUSED)
}

/**
 * A fresh Steam `sessionid`: 12 random bytes, hex, the size Steam's own clients generate. Steam only checks that
 * the cookie and the form carry the same value; it is unpredictable all the same, like the ones Steam issues.
 *
 * A random UUID is drawn from the platform's CSPRNG on every target, so no platform hook is needed. Its bytes 6
 * and 8 carry the version and the variant and are skipped, which leaves 14 fully random bytes.
 */
@OptIn(ExperimentalUuidApi::class)
internal fun newSteamSessionId(): String {
    val bytes = Uuid.random().toByteArray()
    return bytes.filterIndexed { index, _ -> index != UUID_VERSION_BYTE && index != UUID_VARIANT_BYTE }
        .take(SESSION_ID_BYTES)
        .toByteArray()
        .toHexString()
}

private const val SESSION_ID_BYTES = 12
private const val UUID_VERSION_BYTE = 6
private const val UUID_VARIANT_BYTE = 8
