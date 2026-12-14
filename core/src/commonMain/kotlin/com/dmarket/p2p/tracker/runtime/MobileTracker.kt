package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.adapter.host.NoOpWakeAcknowledger
import com.dmarket.p2p.tracker.adapter.notary.MarketplaceNotaryTokenProvider
import com.dmarket.p2p.tracker.adapter.notary.NoOpNotaryProver
import com.dmarket.p2p.tracker.client.createMarketplaceHttpClient
import com.dmarket.p2p.tracker.client.createSteamHttpClient
import com.dmarket.p2p.tracker.client.marketplace.KtorMarketplaceClient
import com.dmarket.p2p.tracker.client.marketplace.MarketplaceAuthenticator
import com.dmarket.p2p.tracker.client.steam.CookieSteamSessionScraper
import com.dmarket.p2p.tracker.client.steam.HeaderSessionSteamOfferCanceller
import com.dmarket.p2p.tracker.client.steam.HeaderSessionSteamOfferCreator
import com.dmarket.p2p.tracker.client.steam.KtorSteamInventoryReader
import com.dmarket.p2p.tracker.client.steam.KtorSteamNotificationReader
import com.dmarket.p2p.tracker.client.steam.KtorSteamReadClient
import com.dmarket.p2p.tracker.client.steam.KtorSteamWebSessionGateway
import com.dmarket.p2p.tracker.client.steam.WebCookieJar
import com.dmarket.p2p.tracker.config.MarketplaceRetryConfig
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.steam.DefaultSteamSessionRefresher
import com.dmarket.p2p.tracker.game.Cs2GameAdapter
import com.dmarket.p2p.tracker.game.GameRegistry
import com.dmarket.p2p.tracker.loop.LoopConfig
import com.dmarket.p2p.tracker.loop.TradeTrackerLoop
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TrackerMode
import com.dmarket.p2p.tracker.model.steam.SteamCookie
import com.dmarket.p2p.tracker.notary.NativeNotaryProver
import com.dmarket.p2p.tracker.notary.NativeProverEngine
import com.dmarket.p2p.tracker.port.host.EventObserver
import com.dmarket.p2p.tracker.port.host.NetworkObserver
import com.dmarket.p2p.tracker.port.host.Scheduler
import com.dmarket.p2p.tracker.port.marketplace.DealRefreshClient
import com.dmarket.p2p.tracker.port.marketplace.DeviceRegistryClient
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceClient
import com.dmarket.p2p.tracker.port.marketplace.WakeAcknowledger
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Builds the DMarket client over the host's own HTTP stack (on Android, the app's `OkHttpClient`). The client must
 * authenticate through [authenticator]; the host's stack adds no auth of its own.
 */
fun interface MarketplaceClientFactory {
    fun create(
        baseUrl: String,
        authenticator: MarketplaceAuthenticator,
        requestTimeoutMs: Long,
        retry: MarketplaceRetryConfig,
    ): MarketplaceClient
}

/**
 * The mobile loop's scheduler: arms nothing. [P2pTracker] drives every cycle (on screen by polling, else on a push),
 * and a timer in the process scope would outlive [P2pTracker.stop] and [P2pTracker.onLogout].
 */
private object NoWakeScheduler : Scheduler {
    override val ticks: Flow<Unit> = emptyFlow()

    override fun schedule(delay: Duration) = Unit

    override fun cancel() = Unit
}

/**
 * The mobile tracker's assembly, the same on Android and iOS: the HTTP clients, the loop per Steam account and the
 * [P2pTracker] over them. A platform gives only its adapters ([platform]); the app gives the rest of the host
 * contract.
 *
 * The Steam session lives in the core's cookie store ([MobileTrackerPlatform.steamCookieStore]): the sealed vault by
 * default, imported once after a Steam sign-in ([importSteamSession]), or the platform's WebView store when the host
 * chose it ([MobileTrackerPlatform.webCookies]). It is sent from there in an explicit `Cookie` header, refreshed from
 * `steamRefresh_steam` and written back. The loop runs the directives the backend leases; the offer writes
 * (`create_offer` / `cancel_offer`) go out on that session ([HeaderSessionSteamOfferCreator] /
 * [HeaderSessionSteamOfferCanceller] over the vault) only with [steamWrites] on.
 *
 * @param linkedAccount the Steam account the logged-in user links, or `null` when none; read on every start.
 * @param cellularProofs the user's "proofs on mobile data" option for a cycle on screen, read before every cycle; the
 *   app owns its default.
 * @param backgroundProofs the user's "background checks on mobile data" option: the opt-in for a wake or a background
 *   cycle, and the heartbeat's `backgroundProveAllowed`. Defaults to [cellularProofs].
 * @param clientVersion the app's version, for the heartbeat.
 * @param hostMarketplaceClient the DMarket client over the host's HTTP stack; `null` builds the core's own over
 *   [MobileTrackerPlatform.dmarketEngine].
 * @param steamWrites whether this device writes Steam offers ([LoopConfig.steamWrites]). Off by default: offer
 *   creation in production waits for DMarket's security sign-off, so the app turns it on per environment. Off, a
 *   leased `create_offer` / `cancel_offer` is dropped unreported and its lease lapses.
 * @param reportUnsentCreates [LoopConfig.reportUnsentCreates]: whether a `create_offer` that never reached Steam, or
 *   that Steam did not answer and whose offer is not among the sent offers [UNANSWERED_CREATE_GRACE] later, is
 *   reported `failed`.
 * @param proofEngine the native prover's platform part; `null` (the default) keeps the no-op prover, so decisive
 *   transitions are reported client-side. Given, [tracker] proves through a [NativeNotaryProver] over it ([prover]).
 */
class MobileTracker(
    val platform: MobileTrackerPlatform,
    private val linkedAccount: suspend () -> SteamId?,
    private val cellularProofs: () -> Boolean,
    private val clientVersion: String = TradeTrackerCore.VERSION,
    private val hostMarketplaceClient: MarketplaceClientFactory? = null,
    private val steamWrites: Boolean = false,
    private val reportUnsentCreates: Boolean = true,
    private val backgroundProofs: () -> Boolean = cellularProofs,
    private val proofEngine: NativeProverEngine? = null,
) {
    /**
     * The native prover [tracker] built over [proofEngine], or `null` without one: its `progress` and `traffic` are what
     * a progress screen and a traffic counter read, its `cancel` what a Cancel button calls.
     */
    @Volatile var prover: NativeNotaryProver? = null
        private set

    /** The tracker [tracker] built last; the host's [importSteamSession] and [onLogout] go through it once there is one. */
    @Volatile private var built: P2pTracker? = null

    /**
     * The host's Steam import, the same on Android and iOS. **Contract:** the host calls it right after its user signs
     * in to Steam in the app (a Steam sign-in to DMarket included), whatever the tracker's state: not built yet, built
     * and stopped, or running. Never on start or on coming on screen: the web view keeps the `steamLoginSecure` the core
     * has since refreshed in the vault, and a second import would put the stale one back. Android reads [cookies] from
     * the WebView's `CookieManager` (`AndroidTracker.importSteamSession()`); iOS reads them from `WKHTTPCookieStore`
     * (DMA-715) and calls this same point.
     *
     * The vault is written in every case ([MobileTrackerPlatform.importSteamSession]). With a tracker built, it goes
     * through [P2pTracker.importSteamSession]: a running loop also heartbeats and publishes the session's state, which
     * is returned. Otherwise `null`; the first cycle after the start reads the vault and publishes
     * [TrackerState.steamSession].
     */
    suspend fun importSteamSession(cookies: List<SteamCookie>): SteamWebSessionState? {
        built?.let { return it.importSteamSession(cookies) }
        platform.importSteamSession(cookies)
        return null
    }

    /**
     * The host deletes the Steam session the core uses, the same on Android and iOS: before a Steam sign-in that must
     * replace it (the session is gone or another account's), never while it is the linked account's and alive. Deletes
     * every Steam host's cookies in the WebView store, or the sealed vault's, and the Steam credential scraped from them
     * ([MobileTrackerPlatform.clearSteamSession]); the account's state and the device id stay.
     *
     * With a tracker built it goes through [P2pTracker.clearSteamSession] (under a running loop's cycle) and returns the
     * session's state; otherwise `null`. Throws when the store could not be cleared.
     */
    suspend fun clearSteamSession(): SteamWebSessionState? {
        built?.let { return it.clearSteamSession() }
        platform.clearSteamSession()
        return null
    }

    /**
     * The host's logout, the same on Android and iOS. **Contract:** the host calls it when its user logs out of DMarket,
     * whatever the tracker's state: not built yet, built and stopped, or running. [importSteamSession] writes the vault
     * before any tracker exists, so only this point is sure to erase what it wrote.
     *
     * With a tracker built it is [P2pTracker.onLogout] (stops the loop, then erases). Otherwise
     * [MobileTrackerPlatform.clearAccountState]: the account's state, the Steam credential and the Steam session's
     * cookies. The device id stays.
     */
    suspend fun onLogout() {
        built?.let { return it.onLogout() }
        platform.clearAccountState()
    }

    /**
     * Erases the end-of-deal proofs 1.4.0 kept for the current account (D2), whatever the tracker's state. The device
     * keeps no new ones; building a loop, logout ([onLogout]), a Steam account switch and an unlink erase them too.
     */
    suspend fun clearStoredProofs() = platform.clearStoredProofs()

    /**
     * A new [P2pTracker] in [scope]. The loop is never scheduled: the tracker drives it, on screen by polling and in
     * the background only on a push. [P2pTracker.onLogout] erases the account state and the Steam credential.
     */
    fun tracker(
        scope: CoroutineScope,
        baseUrl: String,
        config: TrackerConfig,
        networkObserver: NetworkObserver,
        eventObserver: EventObserver,
    ): P2pTracker {
        val timeoutMs = config.http.requestTimeoutMs.toLong()
        // Cookies from the core's store only, in an explicit header; Set-Cookie goes back to it (DMA-662).
        val cookies = WebCookieJar(platform.steamCookieStore)
        val steamHttp = createSteamHttpClient(platform.steamEngine(), timeoutMs, networkObserver, cookies = cookies)
        // One refresher for the process: every loop's provider and the ON_START check run it under their locks.
        val sessionGateway = KtorSteamWebSessionGateway(steamHttp, cookies)
        val refresher = DefaultSteamSessionRefresher(
            gateway = sessionGateway,
            clock = platform.clock,
            loginBaseUrl = config.steamEndpoints.loginBaseUrl,
            communityBaseUrl = config.steamEndpoints.communityBaseUrl,
            storeBaseUrl = config.steamEndpoints.storeBaseUrl,
            // An expired access token is re-minted from steamRefresh_steam; Steam's refusal is kept across processes.
            expiredRemint = platform.remintRefusals,
        )
        val marketplace = hostMarketplaceClient?.create(baseUrl, platform.marketplaceAuthenticator, timeoutMs, config.marketplaceRetry)
            ?: KtorMarketplaceClient(
                httpClient = createMarketplaceHttpClient(platform.dmarketEngine(), timeoutMs, networkObserver),
                baseUrl = baseUrl,
                authenticator = platform.marketplaceAuthenticator,
                retry = config.marketplaceRetry,
            )
        val community = config.steamEndpoints.communityBaseUrl
        // The session is the vault's, through the client's jar: one `steamLoginSecure` and one `sessionid` per request.
        val offerCreator = HeaderSessionSteamOfferCreator(steamHttp, cookies, community, Cs2GameAdapter(config.game))
        val offerCanceller = HeaderSessionSteamOfferCanceller(steamHttp, cookies, community)
        // One prover for the process: its semaphore is the device's proof cap across accounts' loops.
        val notary = proofEngine?.let {
            NativeNotaryProver(
                config = config.notary,
                tokenProvider = MarketplaceNotaryTokenProvider(platform.marketplaceCredentials),
                engine = it,
                clock = platform.clock,
                minTokenLifetime = MIN_PROOF_TOKEN_LIFETIME,
            )
        }
        prover = notary
        val loopFor: suspend (SteamId, EventObserver) -> TradeTrackerLoop = { account, observer ->
            val stores = platform.stores(account, config)
            TradeTrackerCore(GameRegistry.v1(config.game)).createLoop(
                config = LoopConfig(
                    clientVersion = clientVersion,
                    surface = platform.surface,
                    mode = TrackerMode.Background,
                    tunables = config,
                    steamWrites = steamWrites,
                    reportUnsentCreates = reportUnsentCreates,
                    unansweredCreateGrace = UNANSWERED_CREATE_GRACE,
                    // A session gone or not renewed is sent to DMarket, which then stops counting this device reachable.
                    heartbeatWithoutCredential = true,
                    steamSessionInVault = true,
                    hostLinkedSteamId = account,
                    reportEachWrite = true,
                    persistRefusedProofs = true,
                ),
                marketplace = marketplace,
                steamReader = KtorSteamReadClient(steamHttp, config.steamEndpoints),
                notifications = KtorSteamNotificationReader(steamHttp, config.steamEndpoints),
                scraper = CookieSteamSessionScraper(sessionGateway),
                sessionRefresher = refresher,
                offerCreator = offerCreator,
                offerCanceller = offerCanceller,
                inventoryReader = KtorSteamInventoryReader(steamHttp, community),
                scheduler = NoWakeScheduler,
                deviceId = platform.deviceIds,
                vault = platform.vault,
                clock = platform.clock,
                marketplaceCredentials = platform.marketplaceCredentials,
                progress = stores.progress,
                claims = stores.claims,
                unprovenClaims = stores.unprovenClaims,
                offerGuard = stores.offerGuard,
                throttle = stores.throttle,
                notaryThrottle = stores.notaryThrottle,
                loopState = stores.loopState,
                eventObserver = observer,
                notary = notary ?: NoOpNotaryProver,
                directivesEnabled = true,
                leaseClock = platform.elapsedClock,
                proofArchive = stores.proofArchive,
            )
        }
        return P2pTracker(
            scope = scope,
            clock = platform.clock,
            deviceIds = platform.deviceIds,
            linkedAccount = linkedAccount,
            loopFor = loopFor,
            network = platform.network,
            cellularProofs = cellularProofs,
            backgroundProofs = backgroundProofs,
            eventObserver = eventObserver,
            clearAccountState = platform::clearAccountState,
            eraseProofs = platform::clearStoredProofs,
            importSteamCookies = platform::importSteamSession,
            clearSteamCookies = platform::clearSteamSession,
            // The core's DMarket client acks, registers and takes the update permit; a host client without those routes gets none.
            acknowledger = marketplace as? WakeAcknowledger ?: NoOpWakeAcknowledger,
            deviceRegistry = (marketplace as? DeviceRegistryClient)?.let {
                DeviceRegistry(it, platform.surface.platformWireName, clientVersion, steamWrites, backgroundProve = proofEngine != null)
            },
            dealRefresh = marketplace as? DealRefreshClient,
        ).also { built = it }
    }

    private companion object {
        /** The bar the headless tracker's proofs and every create meet: no proof starts on a token closer to its expiry. */
        val MIN_PROOF_TOKEN_LIFETIME: Duration = 30.minutes

        /**
         * How long a create Steam did not answer is held before its offer's absence decides it
         * ([LoopConfig.unansweredCreateGrace]); well under the claim's 15 min, as on the headless tracker.
         */
        val UNANSWERED_CREATE_GRACE: Duration = 2.minutes
    }
}
