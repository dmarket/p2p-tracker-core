package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.adapter.host.PersistedDeviceIdStore
import com.dmarket.p2p.tracker.adapter.host.SealedSteamCookieVault
import com.dmarket.p2p.tracker.adapter.host.VaultSteamCookieStore
import com.dmarket.p2p.tracker.adapter.platformElapsedClock
import com.dmarket.p2p.tracker.client.marketplace.CredentialMarketplaceAuthenticator
import com.dmarket.p2p.tracker.client.marketplace.MarketplaceAuthenticator
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.marketplace.HostTokenMarketplaceCredentialProvider
import com.dmarket.p2p.tracker.credential.marketplace.MarketplaceTokenSupplier
import com.dmarket.p2p.tracker.credential.steam.DeviceVaultKeys
import com.dmarket.p2p.tracker.loop.DealWriteClaimStore
import com.dmarket.p2p.tracker.loop.LoopStateStore
import com.dmarket.p2p.tracker.loop.NoProofArchive
import com.dmarket.p2p.tracker.loop.NotaryProofThrottleStore
import com.dmarket.p2p.tracker.loop.OfferGuardStore
import com.dmarket.p2p.tracker.loop.PersistedDealWriteClaimStore
import com.dmarket.p2p.tracker.loop.PersistedLoopStateStore
import com.dmarket.p2p.tracker.loop.PersistedNotaryProofThrottleStore
import com.dmarket.p2p.tracker.loop.PersistedOfferGuardStore
import com.dmarket.p2p.tracker.loop.PersistedProofArchiveStore
import com.dmarket.p2p.tracker.loop.PersistedSteamWriteThrottleStore
import com.dmarket.p2p.tracker.loop.PersistedTrackerProgressStore
import com.dmarket.p2p.tracker.loop.PersistedUnprovenClaimStore
import com.dmarket.p2p.tracker.loop.ProofArchiveStore
import com.dmarket.p2p.tracker.loop.SteamWriteThrottleStore
import com.dmarket.p2p.tracker.loop.TrackerProgressStore
import com.dmarket.p2p.tracker.loop.UnprovenClaimStore
import com.dmarket.p2p.tracker.model.DeviceId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.steam.SteamCookie
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.CredentialVault
import com.dmarket.p2p.tracker.port.host.DeviceIdStore
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import com.dmarket.p2p.tracker.port.host.ElapsedClock
import com.dmarket.p2p.tracker.port.host.InstallMarker
import com.dmarket.p2p.tracker.port.host.NetworkConditions
import com.dmarket.p2p.tracker.port.host.SteamCookieStore
import com.dmarket.p2p.tracker.port.host.SteamCookieVault
import com.dmarket.p2p.tracker.port.marketplace.MarketplaceCredentialProvider
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the mobile tracker ([MobileTracker]) runs on. A platform (Android, iOS) gives only the adapters, the abstract
 * members; the install and account rules over them are the same on every platform and live here. Nothing secret
 * passes through the host.
 *
 * **Install scope.** The device id, the Steam credential and the sealed vault's Steam cookies belong to one install on one device ([installMarker]). On
 * another install (a fresh one, a reinstall, a restore or a transfer) the device id is made anew, the vault reads
 * empty, and the state that came along with them is erased before anything reads it. The install is settled once per
 * process, on the first call that needs it; a new process reads it from disk again. The platform's WebView store
 * ([webCookies]) is not the install's: a new install never erases it, so a Steam sign-in made before the core's first
 * call stays the session.
 *
 * **Account scope.** State belongs to one Steam account at a time. [storageFor] another account erases the previous
 * one's state first, and [clearAccountState] (logout) erases it with the Steam credential and cookies, so a new account always
 * starts from empty stores and nothing of the previous one is read or reported. The device id stays.
 *
 * Subclasses must not call into these members from their own initialisers: the rules read the adapters lazily.
 *
 * @param tokens the host's DMarket token layer; the core keeps no DMarket token and refreshes nothing itself.
 */
abstract class MobileTrackerPlatform(tokens: MarketplaceTokenSupplier) {
    /** The time the tracker runs on. */
    abstract val clock: Clock

    /** The lease fence's clock (`TradeTrackerLoop`): one that runs through sleep, from the platform by default. */
    open val elapsedClock: ElapsedClock = platformElapsedClock()

    /** The surface the heartbeat names. */
    abstract val surface: RuntimeSurface

    /** What the device's network costs, read before every cycle by the proof gate. */
    abstract val network: NetworkConditions

    /** A new engine for the core's own DMarket client (unused when the host gives its client). */
    abstract fun dmarketEngine(): HttpClientEngine

    /** A new engine for the Steam client; it shares no cookie store with anything else. */
    abstract fun steamEngine(): HttpClientEngine

    /** Install-scoped, not secret: whose state [accountStore] holds. */
    protected abstract val installStore: DeviceKeyValueStore

    /** Install-scoped and secret (the device id): sealed or held by the OS's secure storage, never in the clear. */
    protected abstract val sealedStore: DeviceKeyValueStore

    /** The Steam credential in the OS's secure storage. */
    protected abstract val sealedVault: CredentialVault

    /** The current account's state, no secrets; emptied by [clearAccountStore]. */
    protected abstract val accountStore: DeviceKeyValueStore

    /** Whether the install-scoped state is this install's; see [InstallMarker]. */
    protected abstract val installMarker: InstallMarker

    /** Removes every key of [accountStore]. */
    protected abstract suspend fun clearAccountStore()

    /**
     * The platform's WebView cookie store when the host chose it for the Steam session (Android `CookieManager`), else
     * `null`: the session then lives in the core's sealed vault ([steamCookies]), the default. With a WebView store the
     * session is the one the app's WebViews hold: [importSteamSession] copies nothing, and the sealed vault's key is
     * removed once per process, unread (no migration).
     */
    open val webCookies: SteamCookieStore? = null

    private val mutex = Mutex()
    private val ids by lazy { PersistedDeviceIdStore(sealedStore) }
    private val sealedCookies by lazy { SealedSteamCookieVault(sealedStore) }

    /** The install's device id once settled in this process; under [mutex]. */
    private var installId: DeviceId? = null

    /** [sealedCookies] as last read or written in this process (`null` = not read yet); under [mutex], never logged. */
    private var cookies: List<SteamCookie>? = null

    /** The Steam credential. Each call settles the install first, like [deviceIds]. */
    val vault: CredentialVault = object : CredentialVault {
        override suspend fun readSteamCredential(): SteamCredential? = inInstall { sealedVault.readSteamCredential() }

        override suspend fun writeSteamCredential(credential: SteamCredential) = inInstall { sealedVault.writeSteamCredential(credential) }

        override suspend fun clearSteamCredential() = inInstall { sealedVault.clearSteamCredential() }
    }

    /**
     * The sealed vault's Steam cookies, in [sealedStore] next to the device id: the backing of [steamCookieStore] when
     * there is no [webCookies], and after the import that follows a Steam sign-in the only source of Steam cookies.
     * Read from the sealed store once per process and kept in memory, which every write, import and clear updates under
     * the same lock; each call settles the install first, like [vault].
     */
    val steamCookies: SteamCookieVault = object : SteamCookieVault {
        override suspend fun readSteamCookies(): List<SteamCookie> = inInstall {
            cookies ?: sealedCookies.readSteamCookies().also { cookies = it }
        }

        override suspend fun writeSteamCookies(cookies: List<SteamCookie>) = inInstall { writeCookiesLocked(cookies) }

        override suspend fun clearSteamCookies() = inInstall { writeCookiesLocked(emptyList()) }
    }

    /** Where the refresher keeps Steam's refusal to renew a token and the failed attempts ([installStore]; erased with the account state). */
    internal val remintRefusals: DeviceKeyValueStore get() = installStore

    /**
     * Where the core's Steam session lives: [webCookies] when the host chose it, else the sealed vault ([steamCookies])
     * matched by the core. Each call settles the install first.
     */
    val steamCookieStore: SteamCookieStore by lazy {
        webCookies?.let(::InstallSettledStore) ?: VaultSteamCookieStore(steamCookies, clock)
    }

    /**
     * The import that follows a Steam sign-in in the app, whether or not a tracker is built or runs: the Steam credential
     * scraped from the previous session is dropped, and with the sealed vault the cookies of `steamcommunity.com`,
     * `store.steampowered.com` and `login.steampowered.com` ([SteamCookie.SESSION_DOMAINS]) replace whatever
     * [steamCookies] held, in the same step of the install. With [webCookies] [cookies] are not read: the sign-in already
     * left the session there. A host calls [MobileTracker.importSteamSession], which comes here.
     */
    suspend fun importSteamSession(cookies: List<SteamCookie>) = inInstall {
        if (webCookies == null) writeCookiesLocked(sessionCookies(cookies))
        sealedVault.clearSteamCredential()
    }

    /**
     * Deletes the Steam session the core uses ([SteamCookieStore.clearSession]: the sealed vault, or every Steam host's
     * cookies in [webCookies]) and the Steam credential scraped from it. The account's state and the device id stay. A
     * host calls [MobileTracker.clearSteamSession], which comes here. Throws when the store could not be cleared.
     */
    suspend fun clearSteamSession() = inInstall {
        sealedVault.clearSteamCredential()
        webCookies?.clearSession() ?: writeCookiesLocked(emptyList())
    }

    /** The install's device id; another install gets a new one. */
    val deviceIds: DeviceIdStore = object : DeviceIdStore {
        override suspend fun current(): DeviceId = mutex.withLock { currentInstallLocked() }
    }

    /** DMarket credentials straight from the host's token layer. */
    val marketplaceCredentials: MarketplaceCredentialProvider = HostTokenMarketplaceCredentialProvider(
        supplier = tokens,
        // A throw from the host is a transient failure, never a logout: "no session" is `null` (same on iOS).
        treatFailureAsLoggedOut = false,
    )

    /** Attaches the host's token raw in `Authorization` and asks it for one forced refresh on a 401. */
    val marketplaceAuthenticator: MarketplaceAuthenticator = CredentialMarketplaceAuthenticator(marketplaceCredentials)

    /**
     * The state storage of [account] (a steamid64). Another account's state, if any, is erased first, so the stores
     * built over this start empty for a new account and keep what they had for the same one. Stop the previous
     * account's loop first: its stores hold state in memory and would write it into the new account's storage.
     */
    suspend fun storageFor(account: SteamId): DeviceKeyValueStore = mutex.withLock {
        require(STEAM_ID_64.matches(account.value)) { "not a steamid64" }
        currentInstallLocked()
        if (installStore.get(ACTIVE_ACCOUNT) != account.value) {
            clearAccountStore()
            installStore.set(ACTIVE_ACCOUNT, account.value)
        }
        accountStore
    }

    /**
     * The loop's persisted stores for [account], over [storageFor]: the same set the headless tracker builds. Sent
     * proofs are not kept on the device ([NoProofArchive], owner's decision 2026-11-23); the archive key that 1.4.0
     * wrote into the account store is removed here, on every loop's build.
     */
    suspend fun stores(account: SteamId, tunables: TrackerConfig = TrackerConfig.defaults()): MobileTrackerStores {
        val storage = storageFor(account)
        if (storage.get(PersistedProofArchiveStore.KEY) != null) storage.remove(PersistedProofArchiveStore.KEY)
        return MobileTrackerStores(
            loopState = PersistedLoopStateStore(storage),
            progress = PersistedTrackerProgressStore(storage),
            claims = PersistedDealWriteClaimStore(storage),
            unprovenClaims = PersistedUnprovenClaimStore(storage),
            offerGuard = PersistedOfferGuardStore(storage),
            throttle = PersistedSteamWriteThrottleStore(limits = tunables.steamWrites, storage = storage),
            notaryThrottle = PersistedNotaryProofThrottleStore(limits = tunables.notary.breaker, storage = storage),
        )
    }

    /** Erases the end-of-deal proofs 1.4.0 kept for the current account (D2); the rest of its state stays. */
    suspend fun clearStoredProofs() = mutex.withLock { accountStore.remove(PersistedProofArchiveStore.KEY) }

    /**
     * Logout: erases every key of the current account's state (stores, and whatever else a later part keeps there,
     * proofs included), the Steam credential and the Steam session's cookies (the sealed vault's, and every Steam host's
     * in [webCookies]). The device id stays: it belongs to the install. The WebView store is cleared last, so its
     * failure leaves nothing else behind; it is then thrown.
     */
    suspend fun clearAccountState() = mutex.withLock {
        clearAccountStore()
        installStore.remove(ACTIVE_ACCOUNT)
        installStore.remove(DeviceVaultKeys.STEAM_REMINT_REFUSED)
        installStore.remove(DeviceVaultKeys.STEAM_REMINT_ATTEMPTS)
        sealedVault.clearSteamCredential()
        writeCookiesLocked(emptyList())
        webCookies?.clearSession()
    }

    /**
     * The device id, made on first use; what another install left is erased before anything reads it. Settled once per
     * process: the install does not change while the process runs. [webCookies] is never erased here (see the class);
     * with it, the sealed vault's cookie key is removed instead, once per process.
     */
    private suspend fun currentInstallLocked(): DeviceId = installId ?: run {
        if (!installMarker.isSameInstall()) {
            clearAccountStore()
            installStore.remove(ACTIVE_ACCOUNT)
            installStore.remove(DeviceVaultKeys.STEAM_REMINT_REFUSED)
            installStore.remove(DeviceVaultKeys.STEAM_REMINT_ATTEMPTS)
            sealedVault.clearSteamCredential()
            writeCookiesLocked(emptyList())
            sealedStore.remove(DeviceVaultKeys.DEVICE_ID)
            installMarker.markInstall()
        }
        if (webCookies != null) writeCookiesLocked(emptyList())
        ids.current().also { installId = it }
    }

    /** Seals [value] (none erases the key), then keeps it in memory: a failed write leaves the cache as it was. */
    private suspend fun writeCookiesLocked(value: List<SteamCookie>) {
        sealedCookies.writeSteamCookies(value)
        cookies = value
    }

    private suspend fun <T> inInstall(block: suspend () -> T): T = mutex.withLock {
        currentInstallLocked()
        block()
    }

    /** [webCookies] with the install settled before every call, like [vault]. */
    private inner class InstallSettledStore(private val delegate: SteamCookieStore) : SteamCookieStore {
        override suspend fun cookieHeader(url: String): String? = inInstall { delegate.cookieHeader(url) }

        override suspend fun value(url: String, name: String): String? = inInstall { delegate.value(url, name) }

        override suspend fun store(url: String, setCookieLines: List<String>) = inInstall { delegate.store(url, setCookieLines) }

        override suspend fun set(url: String, name: String, value: String, expiresAtEpochSeconds: Long?, httpOnly: Boolean) =
            inInstall { delegate.set(url, name, value, expiresAtEpochSeconds, httpOnly) }

        override suspend fun clearSession() = inInstall { delegate.clearSession() }
    }

    private companion object {
        const val ACTIVE_ACCOUNT = "active_account"
        val STEAM_ID_64 = Regex("^[0-9]{1,20}$")

        /** The session hosts' cookies, each on its bare host (no leading dot, lower case), a blank path read as `/`. */
        fun sessionCookies(cookies: List<SteamCookie>): List<SteamCookie> = cookies.mapNotNull { cookie ->
            val domain = cookie.domain.trim().trimStart('.').lowercase()
            cookie.copy(domain = domain, path = cookie.path.ifBlank { "/" })
                .takeIf { domain in SteamCookie.SESSION_DOMAINS && cookie.name.isNotBlank() && cookie.value.isNotEmpty() }
        }
    }
}

/** The loop's persisted stores for one account, as [MobileTrackerPlatform.stores] builds them. */
class MobileTrackerStores(
    val loopState: LoopStateStore,
    val progress: TrackerProgressStore,
    val claims: DealWriteClaimStore,
    val unprovenClaims: UnprovenClaimStore,
    val offerGuard: OfferGuardStore,
    val throttle: SteamWriteThrottleStore,
    val notaryThrottle: NotaryProofThrottleStore,
    /** Where the end-of-deal proofs this device sent go; [MobileTrackerPlatform.stores] keeps none. */
    val proofArchive: ProofArchiveStore = NoProofArchive,
)
