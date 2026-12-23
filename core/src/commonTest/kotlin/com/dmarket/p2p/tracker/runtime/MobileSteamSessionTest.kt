package com.dmarket.p2p.tracker.runtime

import com.dmarket.p2p.tracker.adapter.MonotonicElapsedClock
import com.dmarket.p2p.tracker.adapter.host.InMemoryCredentialVault
import com.dmarket.p2p.tracker.adapter.host.InMemoryDeviceKeyValueStore
import com.dmarket.p2p.tracker.adapter.host.NoOpNetworkObserver
import com.dmarket.p2p.tracker.config.SteamEndpointsConfig
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.credential.marketplace.MarketplaceTokenSupplier
import com.dmarket.p2p.tracker.credential.steam.DeviceVaultKeys
import com.dmarket.p2p.tracker.engine.TrackerBlock
import com.dmarket.p2p.tracker.model.AssetId
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DirectiveId
import com.dmarket.p2p.tracker.model.LifecycleEvent
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.RuntimeSurface
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.WakeCause
import com.dmarket.p2p.tracker.model.WakeOutcome
import com.dmarket.p2p.tracker.model.marketplace.Directive
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAction
import com.dmarket.p2p.tracker.model.marketplace.DirectiveStatus
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.WatchTarget
import com.dmarket.p2p.tracker.model.steam.SteamCookie
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.CredentialVault
import com.dmarket.p2p.tracker.port.host.DeviceKeyValueStore
import com.dmarket.p2p.tracker.port.host.ElapsedClock
import com.dmarket.p2p.tracker.port.host.InstallMarker
import com.dmarket.p2p.tracker.port.host.NetworkConditions
import com.dmarket.p2p.tracker.port.host.SteamCookieStore
import com.dmarket.p2p.tracker.port.steam.CreateOfferResult
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import com.dmarket.p2p.tracker.support.FakeBrowserCookieStore
import com.dmarket.p2p.tracker.support.FakeClock
import com.dmarket.p2p.tracker.support.FakeMarketplaceClient
import com.dmarket.p2p.tracker.support.fakeMarketplaceCredential
import com.dmarket.p2p.tracker.support.steamAccessToken
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class MobileSteamSessionTest {
    private val clock = FakeClock()
    private val alice = SteamId("76561198000000001")
    private val bob = SteamId("76561198000000002")

    /** Every request the Steam client sent; Steam answers as whoever the session cookie names. */
    private val steamRequests = mutableListOf<HttpRequestData>()

    private inner class Platform : MobileTrackerPlatform(MarketplaceTokenSupplier { fakeMarketplaceCredential("dm-token") }) {
        private val account = mutableMapOf<String, String>()
        override val clock: Clock = this@MobileSteamSessionTest.clock

        /** The WebView store when a test sets it (before the tracker is built); `null` = the sealed vault. */
        var web: SteamCookieStore? = null
        override val webCookies: SteamCookieStore? get() = web

        // The Android actual reads android.os.SystemClock, which the host tests do not stub.
        override val elapsedClock: ElapsedClock = MonotonicElapsedClock()
        override val surface: RuntimeSurface = RuntimeSurface.AndroidNative
        override val network: NetworkConditions = NetworkConditions.Unmetered
        override val installStore: DeviceKeyValueStore = InMemoryDeviceKeyValueStore()
        override val sealedStore: DeviceKeyValueStore = InMemoryDeviceKeyValueStore()
        override val sealedVault: CredentialVault = InMemoryCredentialVault()
        override val accountStore: DeviceKeyValueStore = object : DeviceKeyValueStore {
            override suspend fun get(key: String): String? = account[key]

            override suspend fun set(key: String, value: String) {
                account[key] = value
            }

            override suspend fun remove(key: String) {
                account.remove(key)
            }
        }
        override val installMarker: InstallMarker = object : InstallMarker {
            override suspend fun isSameInstall() = true

            override suspend fun markInstall() = Unit
        }

        override fun dmarketEngine(): HttpClientEngine = MockEngine { respond("", HttpStatusCode.InternalServerError) }

        /** On the test's scheduler: a real-thread engine would let the cycle deadline's virtual clock run out under it. */
        var dispatcher: CoroutineDispatcher? = null

        override fun steamEngine(): HttpClientEngine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = checkNotNull(this@Platform.dispatcher)
                addHandler { request -> steam(request) }
            },
        )

        private fun MockRequestHandleScope.steam(request: HttpRequestData): HttpResponseData {
            steamRequests += request
            val owner = request.headers["Cookie"].orEmpty().substringAfter("steamLoginSecure=", "").substringBefore("%7C%7C")
            val community = request.url.host == "steamcommunity.com" && owner.isNotEmpty()
            if (request.url.host == "login.steampowered.com" && request.url.encodedPath == "/jwt/ajaxrefresh") return remint(request)
            if (request.url.encodedPath == "/login/settoken" && request.url.host in setTokenOffline) error("no route to host")
            if (request.url.encodedPath == "/login/settoken" && request.url.host in setTokenFailures) {
                return respond("", setTokenFailures.getValue(request.url.host))
            }
            if (request.url.encodedPath == "/login/settoken" && remintAnswer in setTokenAccepted) {
                // Steam re-mints the session of the account the transfer names.
                val owner = SteamId(checkNotNull((request.body as FormDataContent).formData["steamID"]))
                val fresh = loginSecure(owner, 24.hours)
                return respond(
                    """{"result":1}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.SetCookie, "steamLoginSecure=$fresh; Path=/; Secure"),
                )
            }
            if (request.url.host == "api.steampowered.com" && rejectedTokens.any { it in request.url.toString() }) {
                return respond("", HttpStatusCode.Forbidden)
            }
            if (request.url.encodedPath == SteamEndpointsConfig().getTradeOfferPath) {
                return respond(
                    """{"response":{"offer":{"tradeofferid":"9","accountid_other":1,"trade_offer_state":2,"time_created":1,"time_updated":1}}}""",
                )
            }
            return if (request.url.encodedPath == SteamEndpointsConfig().getTradeOffersPath) {
                respond("""{"response":{}}""") // no sent offer to bind a create to
            } else if (community && request.url.encodedPath == "/tradeoffer/new/send") {
                respond("""{"tradeofferid":"8001","needs_mobile_confirmation":true}""")
            } else if (community && request.url.encodedPath.endsWith("/cancel")) {
                respond("""{"success":1}""")
            } else {
                respond("", HttpStatusCode.InternalServerError)
            }
        }

        /** Steam's answer to `ajaxrefresh`: [Remint.ACCEPT] also accepts the settoken that follows. */
        private fun MockRequestHandleScope.remint(request: HttpRequestData): HttpResponseData {
            val redir = (request.body as FormDataContent).formData["redir"]
            val store = redir == "https://store.steampowered.com"
            val accepted =
                """{"success":true,"steamID":"${alice.value}","nonce":"n","auth":"a","redir":"$redir","login_url":"$redir/login/settoken"}"""
            val refused = """{"success":false,"error":8}"""
            storeRefreshFailure?.let { if (store) return respond("", it) }
            return when (remintAnswer) {
                Remint.ACCEPT -> respond(accepted)
                Remint.REFUSE -> respond(refused)
                Remint.STORE_ONLY -> respond(if (store) accepted else refused)
                Remint.REFUSE_THEN_UNREACHABLE -> if (store) respond("", HttpStatusCode.ServiceUnavailable) else respond(refused)
                Remint.RATE_LIMITED -> respond("""{"success":false,"error":84}""")
                Remint.FORBIDDEN -> respond("", HttpStatusCode.Forbidden)
                Remint.UNREACHABLE -> respond("", HttpStatusCode.ServiceUnavailable)
                Remint.OFFLINE -> error("no route to host")
                Remint.NOT_JSON -> respond("<html></html>")
                Remint.STORE_FORBIDDEN -> if (store) respond("", HttpStatusCode.Forbidden) else respond(accepted)
                Remint.STORE_UNREACHABLE -> if (store) respond("", HttpStatusCode.ServiceUnavailable) else respond(accepted)
            }
        }

        override suspend fun clearAccountStore() = account.clear()
    }

    private enum class Remint {
        ACCEPT,
        REFUSE,

        /** Community refuses, the store renews its own cookie. */
        STORE_ONLY,

        /** Community refuses, the store's request then fails. */
        REFUSE_THEN_UNREACHABLE,

        /** A `success:false` whose error is temporary (EResult 84). */
        RATE_LIMITED,
        FORBIDDEN,

        /** Steam answers 503. */
        UNREACHABLE,

        /** No answer at all: no network, a connection cut. */
        OFFLINE,
        NOT_JSON,

        /** Community renews, the store's `ajaxrefresh` answers 403. */
        STORE_FORBIDDEN,

        /** Community renews, the store's `ajaxrefresh` answers 503. */
        STORE_UNREACHABLE,
    }

    private val setTokenAccepted = setOf(Remint.ACCEPT, Remint.STORE_ONLY, Remint.STORE_FORBIDDEN, Remint.STORE_UNREACHABLE)

    private var remintAnswer = Remint.UNREACHABLE

    /** What the store's `ajaxrefresh` answers whatever [remintAnswer] is; `null` = as [remintAnswer] says. */
    private var storeRefreshFailure: HttpStatusCode? = null

    /** Hosts whose `settoken` fails, with the status they answer. */
    private val setTokenFailures = mutableMapOf<String, HttpStatusCode>()

    /** Hosts whose `settoken` gets no answer. */
    private val setTokenOffline = mutableSetOf<String>()

    /** Access tokens Steam's Web API answers with a 403 although they have not expired. */
    private val rejectedTokens = mutableListOf<String>()
    private val events = mutableListOf<LifecycleEvent>()

    /** What the host's observer does on the `session` event; `null` = nothing. */
    private var onSessionFailure: (suspend () -> Unit)? = null

    private val platform = Platform()
    private val marketplace = FakeMarketplaceClient(HeartbeatResponse(ttlSeconds = 60, linkedSteamId = alice))

    /** The Steam account the app says its user links. */
    private var linked = alice

    private fun TestScope.mobile(steamWrites: Boolean = false): MobileTracker = MobileTracker(
        platform.also { it.dispatcher = StandardTestDispatcher(testScheduler) },
        linkedAccount = { linked },
        cellularProofs = { false },
        hostMarketplaceClient = MarketplaceClientFactory { _, _, _, _ -> marketplace },
        steamWrites = steamWrites,
    )

    private fun TestScope.tracker(steamWrites: Boolean = false, mobile: MobileTracker = mobile(steamWrites)): P2pTracker =
        mobile.tracker(backgroundScope, "https://api.test", TrackerConfig.defaults(), NoOpNetworkObserver, {
            events += it
            if (it is LifecycleEvent.SteamReadFailed && it.axis == "session") onSessionFailure?.invoke()
        })

    private fun loginSecure(owner: SteamId, left: Duration) = "${owner.value}%7C%7C${steamAccessToken(owner.value, clock.now() + left)}"

    private fun session(owner: SteamId, left: Duration = 20.hours) = listOf(
        SteamCookie("steamLoginSecure", loginSecure(owner, left), "steamcommunity.com"),
        SteamCookie("steamLoginSecure", loginSecure(owner, left), "store.steampowered.com"),
        SteamCookie("sessionid", "sid", "steamcommunity.com"),
        SteamCookie("steamRefresh_steam", "refresh", "login.steampowered.com"),
    )

    private val push = """{"type":"wake_all","reason":"new_deal"}"""

    @Test
    fun eachOfTheFourStatesComesFromTheVaultAndShowsInTrackerState() = runTest {
        val tracker = tracker()

        assertEquals(SteamWebSessionState.GONE, tracker.checkSteamSession())
        assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession)

        platform.steamCookies.writeSteamCookies(session(alice, left = 20.hours))
        assertEquals(SteamWebSessionState.ALIVE, tracker.checkSteamSession())
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertTrue(steamRequests.isEmpty(), "a live session costs no request")

        // Due for renewal, and Steam refuses the renewal here, so it stays due.
        platform.steamCookies.writeSteamCookies(session(alice, left = 30.minutes))
        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.checkSteamSession())
        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.state.value.steamSession)
        assertTrue(steamRequests.all { it.url.host == "login.steampowered.com" && it.url.encodedPath == "/jwt/ajaxrefresh" })

        platform.steamCookies.writeSteamCookies(session(alice))
        tracker.onPush(push) // the heartbeat names alice as linked
        tracker.importSteamSession(session(bob))
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.checkSteamSession())
    }

    @Test
    fun aSessionWhoseAccessTokenExpiredDaysAgoIsReMintedFromTheRefreshCookieOnTheOnStartCheck() = runTest {
        // Six days idle: the access token in steamLoginSecure expired five days ago, steamRefresh_steam still works.
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        remintAnswer = Remint.ACCEPT
        val tracker = tracker()

        assertEquals(SteamWebSessionState.ALIVE, tracker.checkSteamSession())
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        val paths = steamRequests.map { "${it.url.host}${it.url.encodedPath}" }
        assertEquals(2, paths.count { it == "login.steampowered.com/jwt/ajaxrefresh" }, "$paths")
        assertEquals(2, paths.count { it.endsWith("/login/settoken") }, "$paths")

        tracker.onPush(push)
        assertEquals(alice, platform.vault.readSteamCredential()?.subjectSteamId)
        assertTrue(tracker.state.value.block != TrackerBlock.STEAM_SESSION_MISSING, "${tracker.state.value.block}")
        assertTrue(marketplace.heartbeatsSent.none { it.steamSession == SteamWebSessionState.GONE })
    }

    private fun requestPaths() = steamRequests.map { "${it.url.host}${it.url.encodedPath}" }

    @Test
    fun aSessionFoundToBeAnotherAccountsOnlyAtTheHeartbeatKeepsNoTokenOfIt() = runTest {
        // The app names bob, the backend links alice: bob's expired session is re-minted, then the heartbeat says whose.
        linked = bob
        platform.steamCookies.writeSteamCookies(session(bob, left = (-120).hours))
        remintAnswer = Remint.ACCEPT
        val tracker = tracker()

        tracker.onPush(push)

        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertNull(platform.vault.readSteamCredential(), "only the verdict is kept of bob")
    }

    @Test
    fun aReMintSteamRefusesReadsGoneAndIsNeverAskedAgainForThatToken() = runTest {
        for (answer in listOf(Remint.REFUSE, Remint.FORBIDDEN)) {
            steamRequests.clear()
            platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
            remintAnswer = answer
            val tracker = tracker()

            assertEquals(SteamWebSessionState.GONE, tracker.checkSteamSession(), "$answer")
            val asked = requestPaths()
            assertTrue(asked.isNotEmpty() && asked.all { it == "login.steampowered.com/jwt/ajaxrefresh" }, "$answer: $asked")

            tracker.onPush(push)
            tracker.checkSteamSession()
            // Another process over the same storage: the refusal is kept.
            val next = tracker(mobile = mobile())
            next.checkSteamSession()
            next.onPush(push)

            assertEquals(asked, requestPaths(), "$answer: one attempt for that token")
            assertEquals(SteamWebSessionState.GONE, next.state.value.steamSession, "$answer")
            assertEquals(TrackerBlock.STEAM_SESSION_MISSING, next.state.value.block, "$answer")
            platform.clearAccountState()
        }
    }

    /** A session Steam ended early: its token still has 20 h by its own `exp`, and Steam answers it with a 403. */
    private suspend fun revokedSession(refreshCookie: Boolean = true) {
        val cookies = session(alice).filter { refreshCookie || it.name != "steamRefresh_steam" }
        platform.steamCookies.writeSteamCookies(cookies)
        rejectedTokens += cookies.first().value.substringAfter("%7C%7C")
        marketplace.heartbeatResponse = HeartbeatResponse(
            activeTracking = listOf(TrackedDeal(DealId("deal-1"), OfferId("9"), watch = setOf(WatchTarget.GET_TRADE_OFFER))),
            ttlSeconds = 86_400,
            linkedSteamId = alice,
        )
    }

    private fun remints() = requestPaths().count { it == "login.steampowered.com/jwt/ajaxrefresh" }

    private fun sessionFailures() = events.filterIsInstance<LifecycleEvent.SteamReadFailed>().filter {
        it.axis == "session"
    }.map { it.reason }

    @Test
    fun aLiveTokenSteamRejectsAndWillNotRenewAsksForASteamSignInOnThatVeryUpdate() = runTest {
        revokedSession()
        remintAnswer = Remint.REFUSE
        val tracker = tracker()

        assertEquals(UpdateFailure.STEAM_SESSION, tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession)
        assertEquals(1, sessionFailures().size, "${sessionFailures()}")
        val asked = remints()

        tracker.onPush(push)
        assertEquals(asked, remints(), "a refused token is not asked about again")
        assertEquals(TrackerBlock.STEAM_SESSION_MISSING, tracker.state.value.block)

        // Signing in again brings another token.
        clock.advance(1.hours)
        tracker.importSteamSession(session(alice))
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
    }

    @Test
    fun aHostObserverThatThrowsOnTheLostSessionNeitherHidesItNorStopsThePolling() = runTest {
        val failures = mapOf<String, suspend () -> Unit>(
            "an error" to { error("host observer") },
            "its own timeout" to { withTimeout(1.seconds) { awaitCancellation() } },
        )
        for ((case, failure) in failures) {
            events.clear()
            clock.advance(1.hours)
            revokedSession()
            remintAnswer = Remint.REFUSE
            onSessionFailure = failure
            val tracker = tracker(mobile = mobile())

            tracker.start()
            tracker.setForeground(true)
            advanceTimeBy(1.minutes)
            assertEquals(1, sessionFailures().size, "$case: ${sessionFailures()}")
            assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession, case)

            val synced = marketplace.heartbeatsSent.size
            marketplace.heartbeatResponse = marketplace.heartbeatResponse.copy(ttlSeconds = 60)
            clock.advance(48.hours)
            advanceTimeBy(1.hours)
            assertTrue(marketplace.heartbeatsSent.size > synced, "$case: the polling goes on")
            tracker.setForeground(false)
            tracker.stop()
            platform.clearAccountState()
        }
    }

    @Test
    fun aHostObserverThatTimesOutDoesNotFailTheSessionCheck() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        remintAnswer = Remint.REFUSE
        onSessionFailure = { withTimeout(1.seconds) { awaitCancellation() } }
        val tracker = tracker()

        val checked = runCatching { tracker.checkSteamSession() }

        assertEquals(SteamWebSessionState.GONE, checked.getOrNull(), "$checked")
        assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession)
    }

    @Test
    fun withoutARefreshCookieTheSecondRejectionOfTheTokenAsksForASteamSignIn() = runTest {
        revokedSession(refreshCookie = false)
        val response = marketplace.heartbeatResponse
        val watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY)
        marketplace.heartbeatResponse = response.copy(activeTracking = response.activeTracking.map { it.copy(watch = watch) })
        val tracker = tracker()

        assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure)
        val rejected = requestPaths().filter { it.startsWith("api.steampowered.com") }.toSet()
        assertTrue(rejected.size > 1, "one cycle, several reads rejected: $rejected")
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(listOf<String?>("Steam rejected the token and there is no refresh cookie"), sessionFailures())

        // Rejections within 30 s of it are the same one.
        clock.advance(29.seconds)
        tracker.onPush(push)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(1, sessionFailures().size, "${sessionFailures()}")

        // Another process: the first rejection is kept.
        clock.advance(1.seconds)
        val next = tracker(mobile = mobile())
        assertEquals(UpdateFailure.STEAM_SESSION, next.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.GONE, next.state.value.steamSession)
        assertEquals("Steam session ended: Steam rejected the token and there is no refresh cookie", sessionFailures().last())
        assertEquals(0, remints(), "there is nothing to renew from")

        // Another token starts from zero.
        clock.advance(1.hours)
        revokedSession(refreshCookie = false)
        val signedIn = tracker(mobile = mobile())
        assertEquals(UpdateFailure.STEAM, signedIn.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.ALIVE, signedIn.state.value.steamSession)
    }

    @Test
    fun theThirdFailedRenewalOfATokenAsksForASteamSignInOnThatVeryUpdate() = runTest {
        for (expired in listOf(false, true)) {
            steamRequests.clear()
            clock.advance(1.hours)
            revokedSession()
            if (expired) platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
            remintAnswer = Remint.UNREACHABLE

            // Each attempt in a process of its own: the count and the pause are kept.
            assertEquals(UpdateFailure.STEAM, tracker(mobile = mobile()).updateStatus(DealId("deal-1")).failure, "expired: $expired")
            clock.advance(29.seconds)
            tracker(mobile = mobile()).updateStatus(DealId("deal-1"))
            assertEquals(1, remints(), "expired: $expired, the first pause is 30 s")
            clock.advance(1.seconds)
            assertEquals(UpdateFailure.STEAM, tracker(mobile = mobile()).updateStatus(DealId("deal-1")).failure, "expired: $expired")
            assertEquals(2, remints(), "expired: $expired")
            clock.advance(59.seconds)
            tracker(mobile = mobile()).updateStatus(DealId("deal-1"))
            assertEquals(2, remints(), "expired: $expired, the second pause is 1 min")
            clock.advance(1.seconds)
            val last = tracker(mobile = mobile())
            assertEquals(UpdateFailure.STEAM_SESSION, last.updateStatus(DealId("deal-1")).failure, "expired: $expired")
            assertEquals(SteamWebSessionState.GONE, last.state.value.steamSession, "expired: $expired")
            assertEquals(3, remints(), "expired: $expired")
            val reasons = sessionFailures().takeLast(3)
            assertEquals("Steam session ended: ${reasons.first()}", reasons.last(), "expired: $expired")
            assertTrue(reasons.dropLast(1).all { it.orEmpty().startsWith("Steam session request failed") }, "$reasons")

            clock.advance(10.minutes)
            last.onPush(push)
            last.checkSteamSession()
            assertEquals(3, remints(), "expired: $expired, no fourth attempt")
            platform.clearAccountState()
        }
    }

    @Test
    fun inItsLastHourALiveTokenGetsThreeRenewalsAndIsLostOnlyOnceItExpires() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = 30.minutes))
        remintAnswer = Remint.UNREACHABLE

        for ((wait, asked) in listOf(0 to 1, 29 to 1, 1 to 2, 59 to 2, 1 to 3, 600 to 3)) {
            clock.advance(wait.seconds)
            assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker(mobile = mobile()).checkSteamSession())
            assertEquals(asked, remints(), "after $wait s")
        }
        assertTrue(sessionFailures().size == 3 && sessionFailures().none { it.orEmpty().startsWith("Steam session ended") })
        val last = sessionFailures().last()

        // Expired in another process: the spent attempts and the last reason are kept.
        clock.advance(30.minutes)
        val next = tracker(mobile = mobile())
        assertEquals(SteamWebSessionState.GONE, next.checkSteamSession())
        assertEquals(3, remints(), "no fourth attempt")
        assertEquals("Steam session ended: $last", sessionFailures().last())
    }

    @Test
    fun aTokenSteamRejectsAfterItsLastHourAttemptsAsksForASteamSignInWithNoRequest() = runTest {
        revokedSession()
        platform.steamCookies.writeSteamCookies(session(alice, left = 30.minutes))
        rejectedTokens += loginSecure(alice, 30.minutes).substringAfter("%7C%7C")
        val tracker = tracker()
        repeat(3) {
            tracker.checkSteamSession()
            clock.advance(1.minutes)
        }
        assertEquals(3, remints())

        assertEquals(UpdateFailure.STEAM_SESSION, tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(3, remints())
    }

    @Test
    fun withoutARefreshCookieALastHourTokenIsNotAskedAboutAndItsFirstRejectionIsStillTheFirst() = runTest {
        revokedSession()
        platform.steamCookies.writeSteamCookies(session(alice, left = 30.minutes).filterNot { it.name == "steamRefresh_steam" })
        rejectedTokens += loginSecure(alice, 30.minutes).substringAfter("%7C%7C")
        val tracker = tracker()

        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.checkSteamSession())
        assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(0, remints())
        clock.advance(30.seconds)
        assertEquals(UpdateFailure.STEAM_SESSION, tracker.updateStatus(DealId("deal-1")).failure)
    }

    /** The same session with its `steamRefresh_steam` gone or back; the token does not change. */
    private suspend fun setRefreshCookie(present: Boolean) {
        val others = platform.steamCookies.readSteamCookies().filterNot { it.name == "steamRefresh_steam" }
        val refresh = SteamCookie("steamRefresh_steam", "refresh", "login.steampowered.com")
        platform.steamCookies.writeSteamCookies(if (present) others + refresh else others)
    }

    @Test
    fun aRejectionWithoutARefreshCookieIsCountedApartFromTheRenewals() = runTest {
        revokedSession()
        remintAnswer = Remint.UNREACHABLE
        // Each in a process of its own: both counts are kept.
        suspend fun update() = tracker(mobile = mobile()).updateStatus(DealId("deal-1")).failure

        assertEquals(UpdateFailure.STEAM, update())
        setRefreshCookie(present = false)
        clock.advance(1.minutes)
        assertEquals(UpdateFailure.STEAM, update(), "one renewal Steam answered, then the first rejection")

        // The rejection cost no renewal, and a renewal keeps the rejection.
        setRefreshCookie(present = true)
        clock.advance(1.minutes)
        assertEquals(UpdateFailure.STEAM, update())
        assertEquals(2, remints())
        assertEquals("2", attemptsStored())

        setRefreshCookie(present = false)
        clock.advance(1.minutes)
        assertEquals(UpdateFailure.STEAM_SESSION, update(), "the second rejection")
        assertEquals("Steam session ended: Steam rejected the token and there is no refresh cookie", sessionFailures().last())
        assertEquals(2, remints())
    }

    @Test
    fun attemptsStoredBeforeRejectionsWereCountedAreStillRead() = runTest {
        val left = 30.minutes
        platform.steamCookies.writeSteamCookies(session(alice, left))
        val token = "${alice.value}:${(clock.now() + left).epochSeconds}"
        val reason = "Steam session request failed: HttpStatusException HTTP 503"
        val at = clock.now().toEpochMilliseconds()
        platform.remintRefusals.set(DeviceVaultKeys.STEAM_REMINT_ATTEMPTS, "$token:3:3:$at:$reason")

        clock.advance(left)
        assertEquals(SteamWebSessionState.GONE, tracker().checkSteamSession())
        assertEquals(0, remints())
        assertEquals(listOf<String?>("Steam session ended: $reason"), sessionFailures())
    }

    @Test
    fun anExpiredTokensRefusalKeepsItsReasonWhateverTheStoreAnswers() = runTest {
        val refused = "Steam refused to renew the session"
        val reasons = mapOf(
            Remint.REFUSE to refused,
            Remint.STORE_ONLY to refused,
            Remint.REFUSE_THEN_UNREACHABLE to refused,
            Remint.FORBIDDEN to "Steam refused the session request: HTTP 403",
        )
        for ((answer, reason) in reasons) {
            events.clear()
            platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
            remintAnswer = answer

            assertEquals(SteamWebSessionState.GONE, tracker(mobile = mobile()).checkSteamSession(), "$answer")
            assertEquals(listOf<String?>("Steam session ended: $reason"), sessionFailures(), "$answer")
            platform.clearAccountState()
        }
    }

    private suspend fun attemptsStored() = platform.remintRefusals.get("steam_remint_attempts").orEmpty().split(':').getOrNull(2)

    @Test
    fun renewalsSteamNeverAnsweredCostNoAttemptAndTheFirstOneThatGetsThroughRenews() = runTest {
        for (atSetToken in listOf(false, true)) {
            for (left in listOf((-120).hours, 50.minutes)) {
                val case = "settoken: $atSetToken, left: $left"
                events.clear()
                clock.advance(1.hours)
                platform.steamCookies.writeSteamCookies(session(alice, left))
                remintAnswer = if (atSetToken) Remint.ACCEPT else Remint.OFFLINE
                if (atSetToken) setTokenOffline += listOf("steamcommunity.com", "store.steampowered.com")

                val asked = remints()
                val perAttempt = if (atSetToken) 2 else 1
                // Each in a process of its own: the pause is kept, 30 s and then never over 1 min.
                val steps = listOf(0 to 1, 29 to 1, 1 to 2, 59 to 2, 1 to 3) + (4..10).map { 60 to it }
                for ((wait, attempts) in steps) {
                    clock.advance(wait.seconds)
                    assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker(mobile = mobile()).checkSteamSession(), case)
                    assertEquals(asked + attempts * perAttempt, remints(), "$case, after $wait s")
                }
                assertEquals("0", attemptsStored(), case)
                assertTrue(sessionFailures().none { it.orEmpty().startsWith("Steam session ended") }, case)

                clock.advance(1.minutes)
                remintAnswer = Remint.ACCEPT
                setTokenOffline.clear()
                assertEquals(SteamWebSessionState.ALIVE, tracker(mobile = mobile()).checkSteamSession(), case)
                platform.clearAccountState()
            }
        }
    }

    @Test
    fun aRejectedLiveTokenIsNotLostWhileSteamCannotBeReached() = runTest {
        revokedSession()
        remintAnswer = Remint.OFFLINE
        val tracker = tracker()
        repeat(6) {
            assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure)
            assertEquals(it + 1, remints())
            clock.advance(1.minutes)
        }
        remintAnswer = Remint.ACCEPT
        assertNull(tracker.updateStatus(DealId("deal-1")).failure)
    }

    @Test
    fun aRenewalWithNoAnswerBetweenAnsweredOnesKeepsTheirCount() = runTest {
        for (answer in listOf(Remint.UNREACHABLE, Remint.NOT_JSON, Remint.RATE_LIMITED)) {
            platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
            val tracker = tracker(mobile = mobile())
            for ((next, counted) in listOf(answer to "1", Remint.OFFLINE to "1", answer to "2", Remint.OFFLINE to "2")) {
                remintAnswer = next
                assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.checkSteamSession(), "$answer")
                assertEquals(counted, attemptsStored(), "$answer")
                clock.advance(1.minutes)
            }
            remintAnswer = answer
            assertEquals(SteamWebSessionState.GONE, tracker.checkSteamSession(), "$answer")
            platform.clearAccountState()
        }
    }

    @Test
    fun theCommunitysSetTokenSaysWhetherSteamAnswered() = runTest {
        remintAnswer = Remint.ACCEPT
        for ((offline, counted) in listOf("steamcommunity.com" to "0", "store.steampowered.com" to "1")) {
            platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
            setTokenOffline += offline
            setTokenFailures += listOf("steamcommunity.com", "store.steampowered.com").associateWith { HttpStatusCode.ServiceUnavailable }

            assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker(mobile = mobile()).checkSteamSession())
            assertEquals(counted, attemptsStored(), offline)
            setTokenOffline.clear()
            setTokenFailures.clear()
            platform.clearAccountState()
        }
    }

    @Test
    fun aCookieStoreThatCannotKeepTheRenewedSessionCostsNoAttempt() = runTest {
        val web = FakeBrowserCookieStore(clock)
        web.signIn("steamcommunity.com", "steamLoginSecure", loginSecure(alice, (-120).hours))
        web.signIn("login.steampowered.com", "steamRefresh_steam", "refresh")
        web.failWrites = true
        platform.web = web
        remintAnswer = Remint.ACCEPT
        val tracker = tracker()

        repeat(4) {
            assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.checkSteamSession())
            clock.advance(1.minutes)
        }
        assertEquals("0", attemptsStored())
        web.failWrites = false
        assertEquals(SteamWebSessionState.ALIVE, tracker.checkSteamSession())
    }

    @Test
    fun aRenewalThatLandsStartsTheAttemptsOver() = runTest {
        revokedSession()
        remintAnswer = Remint.UNREACHABLE
        val tracker = tracker()
        tracker.updateStatus(DealId("deal-1"))
        clock.advance(30.seconds)
        tracker.updateStatus(DealId("deal-1"))
        clock.advance(1.minutes)
        remintAnswer = Remint.ACCEPT
        assertNull(tracker.updateStatus(DealId("deal-1")).failure)

        rejectedTokens += platform.steamCookies.readSteamCookies()
            .first { it.name == "steamLoginSecure" && it.domain == "steamcommunity.com" }.value.substringAfter("%7C%7C")
        remintAnswer = Remint.UNREACHABLE
        clock.advance(1.minutes)
        val asked = remints()
        assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(asked + 1, remints())
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
    }

    @Test
    fun aLiveTokenSteamRejectsIsRenewedAndTheReadGoesAgain() = runTest {
        revokedSession()
        remintAnswer = Remint.ACCEPT
        val tracker = tracker()

        assertNull(tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(emptyList(), sessionFailures())
    }

    @Test
    fun anAcceptWhoseSyncFindsTheSessionGoneIsNotSent() = runTest {
        revokedSession()
        remintAnswer = Remint.REFUSE

        assertEquals(AcceptOutcome.Blocked(TrackerBlock.STEAM_SESSION_MISSING), tracker().acceptDeal(DealId("deal-1")))
        assertEquals(emptyList(), marketplace.acceptedDeals)
    }

    @Test
    fun aCreateWakeWhoseOfferReadEndsTheSessionFailsOnTheSteamSession() = runTest {
        revokedSession()
        leaseWrites()
        remintAnswer = Remint.REFUSE
        val tracker = tracker(steamWrites = true)

        val outcome = tracker.onPush("""{"type":"wake_all","reason":"directive","wakeId":"w-1"}""")

        assertTrue(requestPaths().any { it.endsWith(SteamEndpointsConfig().getTradeOffersPath) }, "${requestPaths()}")
        assertEquals(WakeOutcome.failed(WakeCause.STEAM_SESSION), outcome)
        assertEquals(TrackerBlock.STEAM_SESSION_MISSING, tracker.state.value.block)
        assertTrue(steamWrites.none { it.url.encodedPath == "/tradeoffer/new/send" })
    }

    @Test
    fun aCommunityRefusalStandsWhateverTheStoreAnswers() = runTest {
        for (answer in listOf(Remint.STORE_ONLY, Remint.REFUSE_THEN_UNREACHABLE)) {
            events.clear()
            clock.advance(1.hours)
            revokedSession()
            remintAnswer = answer
            val tracker = tracker()

            assertEquals(UpdateFailure.STEAM_SESSION, tracker.updateStatus(DealId("deal-1")).failure, "$answer")
            assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession, "$answer")
            assertEquals(listOf<String?>("Steam session ended: Steam refused to renew the session"), sessionFailures(), "$answer")
            platform.clearAccountState()
        }
    }

    @Test
    fun aStoreThatCannotBeRenewedDoesNotStopTheCommunitysRenewal() = runTest {
        for ((answer, status) in listOf(Remint.STORE_FORBIDDEN to "HTTP 403", Remint.STORE_UNREACHABLE to "HTTP 503")) {
            for (expired in listOf(true, false)) {
                val case = "$answer, expired: $expired"
                events.clear()
                clock.advance(1.hours)
                revokedSession()
                if (expired) platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
                remintAnswer = answer
                val tracker = tracker(mobile = mobile())

                if (expired) tracker.checkSteamSession() else assertNull(tracker.updateStatus(DealId("deal-1")).failure, case)
                assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession, case)
                assertNull(platform.remintRefusals.get(DeviceVaultKeys.STEAM_REMINT_REFUSED), case)
                assertNull(attemptsStored(), case)
                val reason = sessionFailures().single().orEmpty()
                assertTrue(reason.startsWith("store: ") && reason.endsWith(status), "$case: $reason")
                platform.clearAccountState()
            }
        }
    }

    @Test
    fun theStoresRefusalEndsNoExpiredSessionTheCommunityAnsweredTemporarily() = runTest {
        for (answer in listOf(Remint.RATE_LIMITED, Remint.NOT_JSON)) {
            for (status in listOf(HttpStatusCode.Forbidden, HttpStatusCode.Unauthorized)) {
                val case = "$answer, store $status"
                events.clear()
                platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
                remintAnswer = answer
                storeRefreshFailure = status

                assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker(mobile = mobile()).checkSteamSession(), case)
                assertEquals("1", attemptsStored(), case)
                assertNull(platform.remintRefusals.get(DeviceVaultKeys.STEAM_REMINT_REFUSED), case)
                assertEquals(listOf<String?>("ajaxrefresh gave no transfer"), sessionFailures(), case)
                platform.clearAccountState()
            }
        }
    }

    @Test
    fun theCommunitysRefusalEndsAnExpiredSessionWhenTheStoreRefusesToo() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        remintAnswer = Remint.REFUSE
        storeRefreshFailure = HttpStatusCode.Forbidden

        assertEquals(SteamWebSessionState.GONE, tracker().checkSteamSession())
        assertEquals(listOf<String?>("Steam session ended: Steam refused to renew the session"), sessionFailures())
    }

    @Test
    fun theCommunitysSetTokenDecidesWhenTheStoreCannotBeRenewed() = runTest {
        for (answer in listOf(Remint.STORE_FORBIDDEN, Remint.STORE_UNREACHABLE)) {
            for (offline in listOf(true, false)) {
                platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
                remintAnswer = answer
                if (offline) {
                    setTokenOffline += "steamcommunity.com"
                } else {
                    setTokenFailures["steamcommunity.com"] = HttpStatusCode.ServiceUnavailable
                }

                assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker(mobile = mobile()).checkSteamSession(), "$answer")
                assertEquals(if (offline) "0" else "1", attemptsStored(), "$answer, offline: $offline")
                assertTrue(sessionFailures().last().orEmpty().startsWith("settoken not accepted: "), "${sessionFailures()}")
                setTokenOffline.clear()
                setTokenFailures.clear()
                platform.clearAccountState()
            }
        }
    }

    @Test
    fun aRejectedTokenTheCommunityCookieStillHoldsIsNotRenewed() = runTest {
        revokedSession()
        remintAnswer = Remint.ACCEPT
        setTokenFailures["steamcommunity.com"] = HttpStatusCode.ServiceUnavailable
        val tracker = tracker()

        assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession, "Steam refused nothing")
        val reason = sessionFailures().single().orEmpty()
        assertTrue(reason.startsWith("settoken not accepted: Steam session request failed") && reason.endsWith("HTTP 503"), reason)
        assertFalse("http" in reason, "no URL: $reason")
    }

    @Test
    fun aSetTokenThatFailsEverywhereSaysWhy() = runTest {
        revokedSession()
        remintAnswer = Remint.ACCEPT
        setTokenFailures["steamcommunity.com"] = HttpStatusCode.TooManyRequests
        setTokenFailures["store.steampowered.com"] = HttpStatusCode.BadGateway

        tracker().updateStatus(DealId("deal-1"))

        val reason = sessionFailures().single().orEmpty()
        assertTrue(reason.startsWith("settoken not accepted: ") && "HTTP 429" in reason, reason)
    }

    @Test
    fun aTemporarySteamErrorIsNoRefusalOfALiveOrAnExpiredToken() = runTest {
        remintAnswer = Remint.RATE_LIMITED
        revokedSession()
        val live = tracker()
        assertEquals(UpdateFailure.STEAM, live.updateStatus(DealId("deal-1")).failure)
        assertEquals(SteamWebSessionState.ALIVE, live.state.value.steamSession)
        platform.clearAccountState()

        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        val expired = tracker()
        assertEquals(SteamWebSessionState.NEEDS_REFRESH, expired.checkSteamSession())
        val asked = remints()
        expired.checkSteamSession()
        assertEquals(asked, remints(), "the next attempt waits")
        clock.advance(1.minutes)
        remintAnswer = Remint.ACCEPT
        assertEquals(SteamWebSessionState.ALIVE, expired.checkSteamSession())
    }

    @Test
    fun aRejectedLiveTokenIsNoLostSessionWhileTheRenewalIsBlockedToo() = runTest {
        // 403 on both hosts is also what a blocked VPN address gets.
        for (answer in listOf(Remint.FORBIDDEN, Remint.UNREACHABLE)) {
            steamRequests.clear()
            events.clear()
            clock.advance(1.hours)
            revokedSession()
            remintAnswer = answer
            val tracker = tracker()

            assertEquals(UpdateFailure.STEAM, tracker.updateStatus(DealId("deal-1")).failure, "$answer")
            assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession, "$answer")
            assertTrue("HTTP" in sessionFailures().single().orEmpty(), "$answer: ${sessionFailures()}")
            val asked = remints()

            tracker.onPush(push)
            assertEquals(asked, remints(), "$answer: the next attempt waits")
            clock.advance(1.minutes)
            tracker.onPush(push)
            assertTrue(remints() > asked, "$answer: and then goes")
            platform.clearAccountState()
        }
    }

    @Test
    fun aNewSessionAfterARefusalIsReMintedAgain() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        remintAnswer = Remint.REFUSE
        val tracker = tracker()
        assertEquals(SteamWebSessionState.GONE, tracker.checkSteamSession())

        // Signed in again, and that session expired too.
        clock.advance(1.hours)
        tracker.importSteamSession(session(alice, left = (-30).minutes))
        remintAnswer = Remint.ACCEPT

        assertEquals(SteamWebSessionState.ALIVE, tracker.checkSteamSession())
    }

    @Test
    fun anExpiredSessionWithoutARefreshCookieReadsGoneWithNoRequest() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours).filterNot { it.name == "steamRefresh_steam" })
        remintAnswer = Remint.ACCEPT
        val tracker = tracker()

        assertEquals(SteamWebSessionState.GONE, tracker.checkSteamSession())
        tracker.onPush(push)

        assertEquals(emptyList(), requestPaths())
        assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession)
    }

    @Test
    fun aReMintThatCouldNotReachSteamIsNoGoneSessionAndIsRetriedLater() = runTest {
        platform.steamCookies.writeSteamCookies(session(alice, left = (-120).hours))
        val cached = SteamCredential(token = "cached", subjectSteamId = alice, expiresAt = clock.now() - 120.hours)
        platform.vault.writeSteamCredential(cached)
        remintAnswer = Remint.UNREACHABLE
        val tracker = tracker()

        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.checkSteamSession())
        val outcome = tracker.onPush(push)
        tracker.checkSteamSession()

        assertEquals(1, requestPaths().size, "${requestPaths()}: no second attempt within the backoff")
        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.state.value.steamSession)
        assertTrue(tracker.state.value.block != TrackerBlock.STEAM_SESSION_MISSING, "${tracker.state.value.block}")
        assertTrue(outcome?.cause != WakeCause.STEAM_SESSION, "$outcome")
        assertEquals(cached, platform.vault.readSteamCredential(), "the cache stays")
        assertTrue(marketplace.heartbeatsSent.none { it.steamSession == SteamWebSessionState.GONE })

        clock.advance(30.seconds)
        tracker.checkSteamSession()
        assertEquals(2, requestPaths().size, "${requestPaths()}")

        // Another expired token (a new sign-in that expired too) starts from zero: asked at once, two failures left.
        tracker.importSteamSession(session(alice, left = (-30).minutes))
        tracker.checkSteamSession()
        assertEquals(3, requestPaths().size, "${requestPaths()}")
        assertEquals(SteamWebSessionState.NEEDS_REFRESH, tracker.state.value.steamSession)

        clock.advance(40.seconds)
        remintAnswer = Remint.ACCEPT
        assertEquals(SteamWebSessionState.ALIVE, tracker.checkSteamSession())
    }

    @Test
    fun aWebViewStoreThatCannotBeReadIsNeitherAGoneSessionNorALogout() = runTest {
        val web = FakeBrowserCookieStore(clock)
        web.signIn("steamcommunity.com", "steamLoginSecure", loginSecure(alice, 20.hours))
        platform.web = web
        val tracker = tracker()
        tracker.onPush(push)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        val credential = platform.vault.readSteamCredential()
        assertEquals(alice, credential?.subjectSteamId)

        web.failReads = true
        tracker.onPush(push)
        tracker.checkSteamSession()

        assertTrue(tracker.state.value.steamSession != SteamWebSessionState.GONE, "${tracker.state.value.steamSession}")
        assertTrue(tracker.state.value.block != TrackerBlock.STEAM_SESSION_MISSING, "${tracker.state.value.block}")
        assertEquals(credential, platform.vault.readSteamCredential(), "the credential stays")
        assertTrue(web.slots.isNotEmpty(), "nothing is cleared")
        assertTrue(marketplace.heartbeatsSent.none { it.steamSession == SteamWebSessionState.GONE })
    }

    @Test
    fun aColdWakeOnAnUnreadableWebViewStoreWithNoCredentialIsNoGoneSession() = runTest {
        val web = FakeBrowserCookieStore(clock)
        web.signIn("steamcommunity.com", "steamLoginSecure", loginSecure(alice, 20.hours))
        web.failReads = true
        platform.web = web
        val tracker = tracker()

        tracker.onPush(push)
        tracker.checkSteamSession()

        assertNull(platform.vault.readSteamCredential())
        assertTrue(tracker.state.value.steamSession != SteamWebSessionState.GONE, "${tracker.state.value.steamSession}")
        assertTrue(tracker.state.value.block != TrackerBlock.STEAM_SESSION_MISSING, "${tracker.state.value.block}")
        assertTrue(marketplace.heartbeatsSent.none { it.steamSession == SteamWebSessionState.GONE })
        assertTrue(web.slots.isNotEmpty(), "nothing is cleared")
    }

    @Test
    fun anotherAccountsSessionSendsNoSteamRequestAtAll() = runTest {
        // A watched deal that needs a proof: every Steam read and the proof would run for it on alice's session.
        marketplace.heartbeatResponse = HeartbeatResponse(
            ttlSeconds = 60,
            linkedSteamId = alice,
            activeTracking = listOf(
                TrackedDeal(
                    dealId = DealId("d1"),
                    steamOfferId = OfferId("7001"),
                    watch = setOf(WatchTarget.GET_TRADE_OFFER, WatchTarget.GET_TRADE_HISTORY),
                    proofRequired = true,
                ),
            ),
        )
        val tracker = tracker()
        tracker.importSteamSession(session(alice))
        tracker.onPush(push)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertTrue(steamRequests.any { it.url.host == "api.steampowered.com" }, "alice's session reads the deal on Steam")

        // The user signs in to Steam as bob; DMarket links alice.
        tracker.importSteamSession(session(bob, left = 30.minutes))
        steamRequests.clear()

        tracker.onPush(push)
        tracker.updateStatus(DealId("d1"))
        val delivery = tracker.startDelivery(DealId("d1"))
        tracker.checkSteamSession()
        tracker.onPush(push)

        assertEquals(emptyList(), steamRequests.map { "${it.url.host}${it.url.encodedPath}" })
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)
        assertTrue(delivery.result is CreateOfferResult.AccountMismatch || delivery.result is CreateOfferResult.Failed)
        // The heartbeat still goes, for the session's own account, and says whose session it is.
        assertEquals(bob, marketplace.heartbeatsSent.last().steamId)
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, marketplace.heartbeatsSent.last().steamSession)
    }

    @Test
    fun anExpiredSessionOfAnotherAccountIsNeitherRefreshedNorRead() = runTest {
        // The linked account changed: its verdict went with the account store, bob's expired session stayed in the vault.
        platform.steamCookies.writeSteamCookies(session(bob, left = (-1).hours))
        val tracker = tracker()

        tracker.onPush(push)
        tracker.updateStatus(DealId("d1"))
        tracker.startDelivery(DealId("d1"))
        tracker.checkSteamSession()
        tracker.onPush(push)

        assertEquals(emptyList(), steamRequests.map { "${it.url.host}${it.url.encodedPath}" })
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)
        // An expired session of another account reads OTHER_ACCOUNT, whatever its cookies; it is never re-minted.
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(bob, marketplace.heartbeatsSent.last().steamId)
    }

    @Test
    fun anExpiredSessionOfAnotherAccountReadsOtherAccountAndNothingOfItIsKept() = runTest {
        for (withRefreshCookie in listOf(false, true)) {
            platform.clearAccountState()
            platform.steamCookies.writeSteamCookies(
                session(bob, left = (-1).hours).filter { withRefreshCookie || it.name != "steamRefresh_steam" },
            )
            platform.vault.writeSteamCredential(SteamCredential(token = "bob", subjectSteamId = bob, expiresAt = clock.now() - 1.hours))
            remintAnswer = Remint.ACCEPT
            val tracker = tracker(mobile = mobile())

            tracker.onPush(push)
            tracker.checkSteamSession()

            assertEquals(emptyList(), requestPaths(), "refresh cookie: $withRefreshCookie")
            assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession, "refresh cookie: $withRefreshCookie")
            // Only the verdict is kept: no credential of bob's, no refusal of his token.
            assertNull(platform.vault.readSteamCredential(), "refresh cookie: $withRefreshCookie")
            assertNull(platform.remintRefusals.get(DeviceVaultKeys.STEAM_REMINT_REFUSED), "refresh cookie: $withRefreshCookie")
        }
    }

    @Test
    fun signingBackInAsTheLinkedAccountLiftsTheBlock() = runTest {
        val tracker = tracker()
        tracker.importSteamSession(session(alice))
        tracker.onPush(push)
        tracker.importSteamSession(session(bob))
        tracker.onPush(push)
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)

        assertEquals(SteamWebSessionState.ALIVE, tracker.importSteamSession(session(alice)))
        tracker.onPush(push)

        assertEquals(TrackerBlock.NONE, tracker.state.value.block)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(alice, marketplace.heartbeatsSent.last().steamId)
    }

    @Test
    fun aCreateRightAfterSigningBackInIsNotRefusedAsAnotherAccount() = runTest {
        val tracker = tracker()
        tracker.importSteamSession(session(alice))
        tracker.onPush(push)
        tracker.importSteamSession(session(bob))
        tracker.onPush(push)
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)

        tracker.importSteamSession(session(alice))
        assertEquals(TrackerBlock.NONE, tracker.state.value.block)
        val delivery = tracker.startDelivery(DealId("d1"))

        assertTrue(delivery.result !is CreateOfferResult.AccountMismatch, "${delivery.result}")
    }

    @Test
    fun theImportKeepsOnlyTheSteamSessionDomains() = runTest {
        val tracker = tracker()

        tracker.importSteamSession(
            session(alice) + listOf(
                SteamCookie("steamLoginSecure", "x", "help.steampowered.com"),
                SteamCookie("browserid", "y", ".steamcommunity.com"),
                SteamCookie("tracker", "z", "dmarket.com"),
            ),
        )

        val stored = platform.steamCookies.readSteamCookies()
        assertEquals(setOf("steamcommunity.com", "store.steampowered.com", "login.steampowered.com"), stored.map { it.domain }.toSet())
        assertTrue(stored.any { it.name == "browserid" && it.domain == "steamcommunity.com" })
    }

    @Test
    fun theOnStartCheckImportsNothingAndLogoutErasesTheCookies() = runTest {
        val tracker = tracker()
        tracker.importSteamSession(session(alice))
        val before = platform.steamCookies.readSteamCookies()

        tracker.checkSteamSession()
        tracker.setForeground(true)
        tracker.checkSteamSession()

        assertEquals(before, platform.steamCookies.readSteamCookies())
        tracker.onLogout()
        assertEquals(emptyList(), platform.steamCookies.readSteamCookies())
    }

    /** A heartbeat for alice leasing one create (to bob) and one cancel of an offer already sent. */
    private fun leaseWrites() {
        marketplace.heartbeatResponse = HeartbeatResponse(
            ttlSeconds = 60,
            linkedSteamId = alice,
            directives = listOf(
                Directive(DirectiveId("create-1"), DirectiveAction.CREATE_OFFER, DealId("d2"), bob, listOf(AssetId("a-1")), "tok"),
                Directive(DirectiveId("cancel-1"), DirectiveAction.CANCEL_OFFER, DealId("d3"), steamOfferId = OfferId("7002")),
            ),
        )
    }

    private val steamWrites get() = steamRequests.filter { it.method == HttpMethod.Post && it.url.host == "steamcommunity.com" }

    @Test
    fun leasedWritesGoToSteamOnTheVaultSessionAndReportTheirOutcomes() = runTest {
        leaseWrites()
        val tracker = tracker(steamWrites = true)
        tracker.importSteamSession(session(alice))

        tracker.onPush(push)

        assertEquals(
            setOf("/tradeoffer/new/send", "/tradeoffer/7002/cancel"),
            steamWrites.map { it.url.encodedPath }.toSet(),
        )
        for (write in steamWrites) {
            val cookies = write.headers.getAll("Cookie").orEmpty().flatMap { it.split("; ") }.map { it.substringBefore('=') }
            assertEquals(listOf("steamLoginSecure", "sessionid"), cookies, "the vault's session, each cookie once")
        }
        val outcomes = marketplace.directiveOutcomes.associate { it.directiveId.value to it.status }
        assertEquals(DirectiveStatus.NEEDS_CONFIRMATION, outcomes["create-1"])
        assertEquals(DirectiveStatus.SUCCESS, outcomes["cancel-1"])
    }

    @Test
    fun offerWritesAreOffByDefault() = runTest {
        leaseWrites()
        val tracker = tracker()
        tracker.importSteamSession(session(alice))

        tracker.onPush(push)
        val delivery = tracker.startDelivery(DealId("d2"))

        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(alice, platform.vault.readSteamCredential()?.subjectSteamId, "the live session's credential is read")
        assertEquals(emptyList(), steamWrites.map { it.url.encodedPath })
        assertTrue(marketplace.directiveOutcomes.none { it.directiveId.value in setOf("create-1", "cancel-1") })
        assertIs<CreateOfferResult.Failed>(delivery.result)
    }

    @Test
    fun noSessionSendsNoWrite() = runTest {
        leaseWrites()
        val tracker = tracker(steamWrites = true)

        tracker.onPush(push)
        tracker.startDelivery(DealId("d2"))

        assertEquals(SteamWebSessionState.GONE, tracker.state.value.steamSession)
        assertEquals(emptyList(), steamWrites.map { it.url.encodedPath })
    }

    @Test
    fun anotherAccountsSessionSendsNoWrite() = runTest {
        val tracker = tracker(steamWrites = true)
        tracker.importSteamSession(session(alice))
        tracker.onPush(push) // the heartbeat names alice as linked
        tracker.importSteamSession(session(bob))
        leaseWrites()
        steamRequests.clear()

        tracker.onPush(push)
        val delivery = tracker.startDelivery(DealId("d2"))

        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(emptyList(), steamRequests.map { "${it.method.value} ${it.url.host}${it.url.encodedPath}" })
        assertEquals(CreateOfferResult.AccountMismatch(alice, bob), delivery.result)
    }

    @Test
    fun anImportBeforeTheTrackerIsBuiltIsReadByTheFirstCycleAfterTheStart() = runTest {
        val mobile = mobile()
        platform.vault.writeSteamCredential(SteamCredential("old-token", alice, clock.now() + 20.hours))

        assertNull(mobile.importSteamSession(session(alice)), "no tracker: the vault is written, no state to give")
        assertEquals(
            setOf("steamcommunity.com", "store.steampowered.com", "login.steampowered.com"),
            platform.steamCookies.readSteamCookies().map {
                it.domain
            }.toSet(),
        )
        assertNull(platform.vault.readSteamCredential(), "the previous session's token is dropped")

        val tracker = tracker(mobile = mobile)
        assertTrue(tracker.start())
        assertNull(tracker.state.value.steamSession, "running, not read yet, nothing blocks")
        tracker.onPush(push)

        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        assertEquals(TrackerBlock.NONE, tracker.state.value.block)
        assertEquals(SteamWebSessionState.ALIVE, marketplace.heartbeatsSent.last().steamSession)
    }

    @Test
    fun anImportOfAnotherAccountBeforeTheStartSendsNoSteamRequestOnTheFirstCycle() = runTest {
        val mobile = mobile()
        mobile.importSteamSession(session(bob))
        val tracker = tracker(mobile = mobile)

        tracker.onPush(push)

        assertEquals(emptyList(), steamRequests.map { "${it.url.host}${it.url.encodedPath}" })
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)
        assertEquals(bob, marketplace.heartbeatsSent.single().steamId)
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, marketplace.heartbeatsSent.single().steamSession)
    }

    @Test
    fun logoutErasesASessionImportedBeforeTheStart() = runTest {
        val mobile = mobile()
        mobile.importSteamSession(session(alice))
        val tracker = tracker(mobile = mobile)

        tracker.onLogout()

        assertEquals(emptyList(), platform.steamCookies.readSteamCookies())
    }

    @Test
    fun aLogoutWithNoTrackerBuiltErasesTheImportedSessionAndKeepsTheDeviceId() = runTest {
        val mobile = mobile()
        val deviceId = platform.deviceIds.current()
        mobile.importSteamSession(session(alice))
        platform.vault.writeSteamCredential(SteamCredential("token", alice, clock.now() + 20.hours))

        mobile.onLogout()

        assertEquals(emptyList(), platform.steamCookies.readSteamCookies())
        assertNull(platform.vault.readSteamCredential())
        assertEquals(deviceId, platform.deviceIds.current())
    }

    @Test
    fun aLogoutWithATrackerBuiltStopsItAndErasesTheSession() = runTest {
        val mobile = mobile()
        val tracker = tracker(mobile = mobile)
        assertTrue(tracker.start())
        mobile.importSteamSession(session(alice))

        mobile.onLogout()

        assertFalse(tracker.state.value.running)
        assertEquals(emptyList(), platform.steamCookies.readSteamCookies())
    }

    @Test
    fun anotherLinkedAccountKeepsTheVaultAndTheGuardReadsOtherAccount() = runTest {
        val tracker = tracker()
        tracker.importSteamSession(session(alice))
        tracker.onPush(push)
        assertEquals(SteamWebSessionState.ALIVE, tracker.state.value.steamSession)
        val vault = platform.steamCookies.readSteamCookies()

        // The DMarket user now links bob: his loop opens his own stores, the Steam session stays alice's.
        linked = bob
        marketplace.heartbeatResponse = HeartbeatResponse(ttlSeconds = 60, linkedSteamId = bob)
        steamRequests.clear()
        assertTrue(tracker.start())
        tracker.onPush(push)

        assertEquals(bob, tracker.state.value.account)
        assertEquals(vault, platform.steamCookies.readSteamCookies(), "storageFor another account leaves the vault")
        assertEquals(SteamWebSessionState.OTHER_ACCOUNT, tracker.state.value.steamSession)
        assertEquals(TrackerBlock.STEAM_ACCOUNT_MISMATCH, tracker.state.value.block)
        assertEquals(emptyList(), steamRequests.map { "${it.url.host}${it.url.encodedPath}" })
    }
}
