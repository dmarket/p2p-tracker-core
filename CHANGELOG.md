# Changelog

All notable changes to the two npm packages built from this repository, `@dmarket/p2p-tracker-core` and
`@dmarket/p2p-tracker-headless`, are documented in this file. Both are released together under one version, so
one section covers both.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html), and commit messages follow
[Conventional Commits](https://www.conventionalcommits.org/).

Releases are automated: both packages are published to npm at `VERSION_NAME` (in `gradle.properties`) when
an approved release branch runs, and for a stable version the section matching it becomes the notes of the one
GitHub Release.

## [Unreleased]

### Fixed

- Mobile: a Steam session is renewed again before and after its token expires. Steam refused every renewal because `settoken` was sent with `Origin: http://localhost` (DMA-1534).
- A Steam URL with a backslash before its path is refused, so session secrets cannot reach another host through it.
- The mobile tracker now sends `reversalInitiatorSteamId` with a reversal it reports, as the web tracker does.
- Mobile: a Steam session that Steam ended before its token expired is now renewed, or reads `GONE` when Steam refuses, so the app asks for a Steam sign-in instead of failing every status update.
- Mobile: a Steam session renewal that did not land is now reported as `SteamReadFailed("session")` with its reason. The reason starts with `Steam session ended: ` only when the user must sign in to Steam again.
- Mobile: a Steam session whose renewal Steam answered three times without renewing it, or which Steam rejected twice with no way to renew it, now reads `GONE`, so the app asks for a Steam sign-in.
- Mobile: in the last hour of a Steam token, failed renewals now pause between attempts and stop after three that Steam answered, instead of repeating on every cycle.
- Mobile: a Steam session renewal that got no answer from Steam (no network, a timeout) is tried again after a pause and never ends the session.
- Mobile: a Steam session is now renewed, and not ended, when only `store.steampowered.com` fails to renew. `SteamReadFailed("session")` then has a reason that starts with `store: `.
- Mobile: a cancellation or a timeout inside the host's own `EventObserver` no longer stops a tracker cycle or fails `checkSteamSession` and `importSteamSession`.
- Mobile: `acceptDeal` is no longer sent when its sync finds the Steam session ended, and a wake that ends the same way reports `STEAM_SESSION`.
- Mobile: a proof made right after the Steam session was renewed now uses the new session instead of failing on the old one.

## [2.0.1-beta] - 2026-12-15

### Added

- Headless: `trackerState().trackedDeals` lists each tracked deal as a `TrackedDealRef` with its `steamOfferId` and `transactionId` (DMA-1083).
- Kotlin: `HeadlessTracker.trackedDeals()` returns the deals the tracker watches, as the backend served them (DMA-1083).
- `DirectiveDropped`, `SteamWriteDeferred` and `DirectiveExecuted` of a `cancel_offer` carry its `steamOfferId`, whatever the outcome (DMA-1083). In the wire JSON, `DirectiveDropped` and `SteamWriteDeferred` leave the key out when there is no offer.
- `ProofScheduler.withdraw(dealId, session)` drops one proof request of a deal (DMA-1083). Its default calls `cancel(dealId)`, so an existing scheduler needs no change.
- `ProofSession.refuseAtGrant()` lets a scheduler's host refuse a request as it grants it a slot; `ProofRequestContext.refusingAtGrant(...)` passes it to the host (DMA-1083). A request refused there ends as `ProofFailure.NotStarted` with `withdrawn = true` (`proofWithdrawn()`, `isWithdrawal()`).
- Headless: `proverPoolState().requests[].read`, and `read` on `ProofQueued` and `ProofCancelled`, name the Steam read a proof is for (DMA-1083).

### Changed

- JVM: the constructors and `copy` of `LifecycleEvent.DirectiveDropped`, `LifecycleEvent.SteamWriteDeferred` and `ProofFailure.NotStarted` take one more parameter, with a default (DMA-1083). A consumer compiled against 2.0.0-beta that builds one of them must be compiled again.

### Fixed

- Headless: the prover pool keeps two proofs of one deal on different Steam reads as two requests (DMA-1083).
- A deal the backend watches on both axes is proved on the transfer axis only (DMA-1083).
- A proof whose deal the latest heartbeat moves to the other axis is not made or sent, and is reported as `ProofSuppressed`; the deal's other proofs stay queued (DMA-1083).

## [2.0.0-beta] - 2026-12-10

### Added

- Headless: `createProverPool`, `closeProverPool` and `proverPoolState` run one prover pool for the whole process, its requests ordered by deal deadline (DMA-1083).
- Headless: `createHeadlessTracker({accountLabel})` names a tracker in the pool's state, events and lines; a label must be unique per pool, and a tracker's `notaryUrl` must equal the pool's (DMA-1083).
- Headless: `createHeadlessTracker({startDelayMs})` and `start(handle, {startDelayMs})` delay a tracker's first cycle (DMA-1083).
- Headless: `setSteamWrites(handle, enabled)` turns a running tracker's Steam writes on or off (DMA-1083).
- Headless: `checkTradingApiKey` checks a DMarket trading key without holding it, and `pushTradingApiKey` holds a key checked that way with `options.checked` (DMA-1083).
- Headless: `pushSteamProxy(handle, proxy)` replaces a tracker's Steam proxy and keeps its token (DMA-1083).
- Headless: `createRateGuard`, `rateGuardState` and `createHeadlessTracker({rateGuard})` share one rate guard that keeps `answers + inFlight` at 40 or less (DMA-1083).
- Headless: the events `ProofQueued`, `ProofStarted`, `ProofFailing` and `ProofCancelled` report the pool's requests, and `TrackerState` gains `accountLabel`, `cycleStartedAtMs`, `lastCycleEndedAtMs`, `nextCycleDueAtMs` and `proofs` (DMA-1083, DMA-1196).
- Headless: each release that is not a snapshot, beta releases included, is attested keyless with cosign, and its GitHub Release carries the bundle and the verify command (README, "Verify the headless package") (DMA-1083).

### Changed

- **BREAKING (headless): `createHeadlessTracker` no longer takes `prover` or `onProverLine`, and passing `prover` throws `"prover moved to createProverPool"` (DMA-1083).** Build the pool with `createProverPool` and hand it to every tracker as `proverPool`; its `size` replaces `maxConcurrency`.
- **BREAKING (headless): proofs run off the cycle: a cycle hands each proof to the pool and returns, and a finished proof is reported by its own coroutine (DMA-1083).**
- **BREAKING (headless): `stop` also cancels the tracker's proofs in the pool, which report `prover_killed` with the new kill cause `cancelled` (DMA-1083).**
- **BREAKING (headless): no request of the library uses a process-wide proxy (`HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`, `NODE_USE_ENV_PROXY` or a global dispatcher) (DMA-1083).** The per-account Proxy pin of 1.1.0-beta is replaced by the host's `steam.proxyRequired` setting, applied to every tracker as `requireSteamProxy`.
- Headless: a proof's Steam leg goes only through its own tracker's proxy, and a proxy on a loopback, link-local or cloud metadata address is refused as `STEAM_PROXY_UNREACHABLE` (DMA-1083, DMA-1257).
- Headless: the prover child runs with file reads limited to the package, `assetsDir` and each runtime dependency's package root, no writes and no child processes, and with network access on a Node with a network permission scope (DMA-1257, DMA-1267).
- Headless: a notary `401` on one account's upgrade holds back only that account's proofs (30 s, doubling to 5 minutes) until one of its proofs comes back or its key changes (DMA-1083).
- Headless: the pool spaces each account's notary upgrades at least 2.1 s apart, within DMarket's limit of 3 a second and 30 a minute, and a `429` holds back only that account (DMA-1083).
- Headless: `maxClockSkewMs()` returns 120 000 (two minutes, was 60 000), and `clockSkewed`, the `CLOCK_SKEWED` push refusal and sdk-node's `CLOCK_SKEW` use that threshold (DMA-1263).
- Headless: no cycle runs before `start`, whatever is pushed; `cycle(handle)` runs one cycle now before `start` and waits for the first-cycle slot after it (DMA-1263).
- Headless: a prover process the library killed itself (after an `error`, on `stop`, on a cancel, or for its closed IPC channel) backs nothing off, and one killed for its closed channel fails as `prover_killed` with cause `exited` (DMA-1258, DMA-1288).

### Fixed

- Headless: the journal keeps no reported codes of a deal a day after it left tracking, and a handled directive id stored before a restart goes once its window of about three directive lease TTLs (6 minutes by default) has passed since the first heartbeat after the restart, per instance (DMA-1083, DMA-1259, DMA-1268, DMA-1283).

## [1.6.1-beta] - 2026-12-10

### Changed

- On a deal where this device is the buyer, a decisive status the backend asks a proof for is now proven like the seller's, on every cycle and wake and for every site, `offer_confirmed` included. When DMarket refuses the buyer's proof, its status report still goes once, so a transition the seller proved first is not left pending (DMA-1303).
- Android: a proof DMarket refused is not proven again by a later wake or cold start for `NotaryConfig.acceptedProofTtlMs`. `TrackerProgressStore` gains `loadRefusedProofs`, `recordRefusedProof` and `clearRefusedProofs` with no-op defaults, read only with the new `LoopConfig.persistRefusedProofs` (DMA-1303).

### Removed

- `ProofSkipReason.SELLER_PROVES`: the buyer's role no longer holds a proof back (DMA-1303).

### Fixed

- A new Steam offer under a deal id the device already tracked (the same buyer and listing again, or a replacement offer) is now reported and proven on its own, so a decline on the same code as the previous offer no longer leaves the deal open. A host with its own `TrackerProgressStore` must persist `ReportedStatus.offerId` (DMA-1299).

## [1.6.0-beta] - 2026-12-03

### Added

- Android: native proofs in proxy mode reach the notary through the Worker frontend when `NotaryConfig.transport` is `"egress"`, as the web prover does; `notaryUrl` is then the Worker's WSS address.

### Changed

- Every `create_offer` now reads the account's sent offers first, on the extension and in the headless package too, and reports a found offer to the same partner with exactly the directive's assets instead of sending a second one; while that read fails, the create waits for the next serve. A host that builds its own loop with `TradeTrackerCore.createLoop` must pass a `SteamReadClient` that implements `sentOffers`, or no create is sent, and `SteamWriteConfig.bindLookbackMarginMs` now defaults to 125 min (DMA-1022).
- Extension: a `create_offer` Steam did not answer is now held and checked against the account's sent offers, so an offer Steam made despite the timeout is reported with its id instead of `failed`. Every create that fails without Steam's answer (offline, `failed to fetch`) is held up to 2 minutes before it is reported `failed` (DMA-1117).

### Fixed

- A create that Steam answers with a `strError` ending in `(16)` and no `success` is now read as unanswered, like `{"success":16}`, instead of being reported as `failed` (DMA-1117).
- Mobile: a Steam session whose access token expired while the app was idle is renewed from the Steam refresh cookie, on the app's return and on the next cycle, instead of reading `GONE` and asking the user to sign in to Steam again; `GONE` now means no refresh cookie, or Steam refused it. An expired session of another account now reads `OTHER_ACCOUNT`, with or without a refresh cookie (DMA-662).

## [1.5.0-beta] - 2026-11-26

### Added

- A Steam proxy per tracker for the headless package: `pushSteamToken(handle, accessToken, {proxy: "http://user:pass@host:port"})` holds the proxy with the token (a later push without `proxy` keeps it, another URL replaces it, and `proxy: null` is refused once one has been held; see below), and every Steam call (an `undici` `Agent` per tracker, on `undici`'s own `fetch`) and every proof's Steam leg (MPC target leg) becomes an HTTP `CONNECT` tunnel through it. DMarket and the notary stay direct. The proxy is write-only and redacted from every log line, error, event and `onProverLine` output; it reaches a prover process over IPC only. New dependency: `undici` 7.30.2, exact (DMA-1012).
- Fail closed when that proxy cannot be reached: nothing falls back to a direct connection. A create or a cancel not sent for it is deferred (`SteamWriteDeferred` of its `kind`, with `reasons().steamProxyUnreachable`), never read or reported failed; the new `SteamProxyUnreachable` event (with the waiting `dealIds`) and `SteamProxyRecovered` event, `trackerState().steamProxyUnreachable` / `steamProxyUnreachableSinceMs`, and the proof failure `proxy_unreachable` say so; such a proof failure does not count toward the prover's breaker, and the proofs it holds back start again with `SteamProxyRecovered` rather than after the rest of their backoff. `CreateOfferResult.NotSent` and `CancelOfferResult.NotSent` are the core's results for such writes. A malformed `proxy` rejects with an `Error` coded `steamProxyInvalidCode()` (`STEAM_PROXY_INVALID`) (DMA-1012).
- Mobile: the push device registration adds the `background_prove` capability when the tracker has the native prover (`AndroidTracker.install(nativeProofs)`, `MobileTracker(proofEngine)`) (DMA-540).
- Mobile: `AndroidTracker.install(steamSessionInWebView = true)` keeps the core's Steam session in the WebView's `CookieManager`, shared with the app's WebViews, instead of the core's sealed vault; off by default. With it `importSteamSession()` copies nothing, logout clears every Steam host's cookies in the WebView, and the app must not clear the WebView's Steam cookies itself (DMA-662).
- Mobile: `MobileTracker.clearSteamSession()` and `AndroidTracker.clearSteamSession()` delete the core's Steam session and the token read from it, for a Steam sign-in that must replace the session (DMA-662).
- Headless: the Steam proxy is optional, but once a proxy is held no Steam traffic goes direct again: `proxy: null` is refused and a proof running direct when it arrives is cut and rerun (DMA-1012). New: `createHeadlessTracker({requireSteamProxy})` to start pinned after a restart, `steamProxyLockedCode()` / `steamProxyRequiredCode()`, `trackerState().steamProxy` / `steamProxyRequired`, the `SteamProxyMissing` event and the `proxy_pinned` kill cause.

### Changed

- Mobile: on the buyer's phone `P2pTracker.updateStatus` now proves the deal's accepted, declined, cancelled, completed or reversed trade itself instead of leaving it to the seller, under the same proof gate and update permit (DMA-664).
- Mobile: `P2pTracker.updateStatus` takes `afterSteamReturn`; with it the buyer's update after Accept in Steam proves even while the update permit is spent, once per permit window, and a refusal of that proof (the deal moved on) is no update failure and does not hold the report (DMA-664).
- Mobile: the tracker no longer keeps sent end-of-deal proofs on the device, and removes the ones 1.4.0 stored when it next starts (DMA-540).
- Mobile: the Steam session is read through `MobileTrackerPlatform.steamCookieStore`, a `SteamCookieStore`; a platform gives its WebView store as `webCookies`, and `VaultCookieJar` is now `WebCookieJar` (DMA-662).

### Fixed

- Headless: when the proxy client fails to load, only that Steam call fails, the next one loads it again, and the proxy is not reported unreachable for it (DMA-1012).
- Headless: a proxy that lets Steam reads through but refuses the prover's tunnel gets one early proof retry, then proofs wait out their backoff (DMA-1012).
- Headless: the creates for a partner that wait behind one the Steam proxy kept from going out are deferred with `reasons().steamProxyUnreachable` too (DMA-1012).
- Headless: after a proof fails with `proxy_unreachable`, the next Steam answer through the same proxy, over a kept-alive connection too, ends the outage: `SteamProxyRecovered` arrives and `trackerState().steamProxyUnreachable` is `false` again (DMA-1012).
- Headless: a proxy pushed in place of an unreachable one that cannot be reached either gets its own `SteamProxyUnreachable`, with its `detail` (DMA-1012).
- Headless: a token push that names the proxy already held leaves the proofs waiting on it as they are (DMA-1012).
- Headless: a Trading API key push leaves the proof wait that follows an unreachable Steam proxy as it is (DMA-1012).
- Headless: a Steam proxy that answers `CONNECT` with any 2xx opens the tunnel (DMA-1012).
- Headless: a proxy whose user or password has both a percent escape and a character outside the BMP, such as an emoji, now authenticates with exactly that user and password (DMA-1012).
- Headless: a proxy user or password that is part of a word, such as `steam`, is redacted only where it stands alone, so `onProverLine` lines and proof failure texts keep Steam host names like `steamcommunity.com` intact (DMA-1012).
- Android: a native proof keeps every frame the notary sent before it closed the socket, even when the prover had not read them yet (DMA-540).
- Android: cancelling an MPC native proof while it connects to Steam ends it at once instead of after the connect timeout (DMA-540).
- Mobile: `updateStatus` no longer spends a Retry on a proof cut by `stop()`, and two updates of the same deal at once no longer run more notary sessions than the permit allows (DMA-1016).
- Mobile: an update that waited for a running cycle past its permit's `nextAllowedAt` takes a new permit before it runs, or answers `TIMEOUT` with no session when it already took one itself, never `RATE_LIMITED` for another update's new permit (DMA-1016).
- Android: a native proof the update's cycle deadline cuts after the notary accepted the connection now spends a Retry, as the notary already spent that session (DMA-1016).
- Mobile: cancelling `updateStatus` spends a Retry only once the notary accepted the proof's connection; a Cancel before that (waiting for the prover, minting its token, connecting) spends none (DMA-1016).
- Mobile: a proof that was not delivered no longer keeps `StatusUpdate.retryLeft` at 1 or lets `updateStatus` past a spent permit once its deal leaves tracking or Steam shows another code for it (DMA-1016).
- Mobile: a create Steam refused frees its deal at once when the cycle is cut right after, instead of after the 2-minute unanswered grace (DMA-664).
- Android: cancelling a native proof while it waits for the notary's answer to the WebSocket upgrade ends it at once instead of after the 30 s connect timeout (DMA-540).
- Mobile: `NativeNotaryProver.cancel(dealId)` finds a proof that is just starting and cancels every running proof of that deal (DMA-540).
- Mobile: a Steam offer create stopped while the tracker reads the account's sent offers before it no longer holds the deal's next create for up to 15 minutes after a restart (DMA-664).
- Mobile: on a buyer's deal, a status report that did not reach DMarket (a 5xx, a dropped call) is again `UpdateFailure.DMARKET` on a manual status update and `failed` (`other`) on a wake; only DMarket's `P2P_PROOF_REQUIRED` refusal of it is skipped (DMA-664).
- A failed fetch's cause is read again on Ktor 3.6, which stopped wrapping the rejection in a `JsError`: `HttpTransportException.detail` had been empty for every failed Steam call on Node (DMA-1012).
- Mobile: `updateStatus` no longer spends a Retry on a proof the notary refused or could not be reached for, on one cut by the cycle deadline, or on a second update of the same deal started while the first one was taking its permit (DMA-1016).
- Mobile: after a Steam session change, a heartbeat that fails (a 429, a 5xx, the network) is retried after the heartbeat floor or the `Retry-After`, not on every cycle (DMA-664).

## [1.4.0-beta] - 2026-11-25

### Added

- Android: `NativeProverBridge` exposes the native TLSN prover (issuance, progress, cancellation, the proven response, saved material and presentation), and `NativeProverStream` runs a prover stream over a host `NativeProverTransport`. Call issuance off the main thread; failures throw `NativeProverException` with a `NativeProverStatus` (DMA-540).
- The core is published as Maven artifacts `com.dmarket.p2p:trade-tracker-core` and `com.dmarket.p2p:trade-tracker-domain`, with an Android AAR (minSdk 24). On Android, `platformEd25519Signer` throws `UnsupportedOperationException` for now (DMA-661).
- Android: the tracker runs. Call `AndroidTracker.install(...)` in `Application.onCreate`, then `startTracker()`; `AndroidTracker.tracker` is a `P2pTracker` with `state`, `setForeground`, `onPush` and `deviceId`. Enqueue each wake push with `P2pTrackerWorker.enqueue(context, payload)`: the core acknowledges it and syncs, and polls only while the app is in the foreground (DMA-661).
- `PushEnvelopeDto` reads `proveAfter` and `issuedAt`, and `toWakeOrNull()` returns them with the wake. The wake envelope and its ack are provisional until the backend contract defines them (DMA-661).
- Android: `AndroidTrackerPlatform` keeps the tracker state on disk per Steam account, seals the Steam credential and the device id with an Android Keystore key, and authenticates DMarket calls through the host's token layer. `MarketplaceTokenSupplier.supply(rejectedToken)` gets `null` for the token to use now and, after a 401, the token DMarket refused: refresh only if it is still the current one. Exclude the core's `SharedPreferences` files from backup and device transfer as the README shows (DMA-661).
- Android: `P2pTracker.updateStatus(dealId, allowCellularProof)` runs one sync, watch and report for a manual status update and returns `StatusUpdate` with `checkedAt`, `code`, `proofState`, `retryAfter` and an `UpdateFailure`. A 429 from DMarket or Steam sets `retryAfter` and the deal's `cooldownUntil` instead of passing silently (DMA-661).
- Android: on a metered network a notary proof runs only with the user's option or `allowCellularProof`; otherwise it is deferred, `ProofDeferred` is emitted and the status it proves is not reported until it runs. `AndroidTracker.install` takes a required `cellularProofs` option (DMA-661).
- New lifecycle events `ProofDeferred` and `RateLimited` (DMA-661).
- Android: `AndroidTracker.install` and `MobileTracker` take an optional `backgroundProofs` option. `cellularProofs` then covers only a cycle on screen; `backgroundProofs` covers a wake and a background cycle and is what the heartbeat reports as `backgroundProveAllowed`. Without it `cellularProofs` governs both (DMA-540).
- Android: `P2pTracker.startDelivery(dealId)` is the seller's "Create trade": the core calls `create-trade` and creates the offer itself, once per deal however often it is asked. It returns `DeliveryOutcome` with the `CreateOfferResult`, the backend's `reasonCode` on a refusal and a `DealCallError` (429, network, timeout, server status and P2P code) when the call failed; call it only on the seller's action, never as a retry (DMA-661).
- Android: `P2pTracker.acceptDeal(dealId)` syncs, then accepts the deal; it returns `AcceptOutcome` with the backend's `DealActionResult`, the `TrackerBlock` that kept it from being sent, or a `DealCallError` with the HTTP status and the P2P code (DMA-661).
- `P2pTracker.onLogout()` stops the tracker and erases the Steam credential and the account's state; the device id stays. Call it when the user logs out of DMarket (DMA-661).
- Android: `P2pTracker.getDeal(dealId)` returns the deal as `DealRead`. `Deal` gains `cancellable`, `nextAction`, `createOffer`, `cancelFee`, `cancelFeeEndTime` and `counterparty` (DMA-661).
- Android: the Steam session lives in the core's vault, and `P2pTracker.checkSteamSession()` renews it for ON_START. Call `AndroidTracker.importSteamSession()` (`MobileTracker.importSteamSession(cookies)` for other hosts) right after every Steam sign-in in the app, a Steam sign-in to DMarket included, once `install(...)` ran, with or without a built tracker, never on start (DMA-662).
- Android: `AndroidTracker.onLogout()` erases the Steam session, the Steam credential and the account's state whether or not the tracker is built, and keeps the device id; call it on every DMarket logout in place of `P2pTracker.onLogout()`. `MobileTracker.onLogout()` is the same call for other hosts (DMA-662).
- `TrackerState.steamSession` reports the Steam session as `ALIVE`, `NEEDS_REFRESH`, `GONE` or `OTHER_ACCOUNT`, and the Android heartbeat sends it as `trackerState.steamSession`; on `OTHER_ACCOUNT` the tracker sends no request to Steam. Read the session's state from this field alone, not combined with `block` (DMA-662).
- Android: the tracker runs the directives the backend leases, and creates and cancels Steam offers on the session in its vault when `AndroidTracker.install(steamWrites = true)`. `steamWrites` is off by default; `reportUnsentCreates` sets whether a create that never reached Steam is reported `failed` (DMA-662).
- Android: a Steam offer create or cancel starts only inside its directive's lease (2 min unless the backend sends `leaseDuration`), counted on a clock that runs through sleep; with under 30 s left the tracker heartbeats first, and a lease that heartbeat does not renew gets no write. `MobileTrackerPlatform.elapsedClock` is that clock (DMA-662).
- Android: before a sync's Steam offer creates the tracker reads the account's active sent offers once and, for each create, reports an offer to the same partner with the same assets that no other deal holds instead of creating a second one. `SteamReadClient.sentOffers(credential, historicalCutoff)` is the new read, and `SteamWriteConfig.bindLookbackMarginMs` (10 min) widens how far back it looks for an accepted offer (DMA-662).
- Mobile: `P2pTracker.onPush(payload, deadline, allowProof)` returns a `WakeOutcome` (`done`, `deferred` or `failed` with a `WakeCause`) and acknowledges the wake on `POST /exchange/v1/p2p/ext/wake-ack`: `done` on receipt, then the final outcome. It reads the contract's wake (`v`, `wakeId`, `transactionId`, `deadline`), drops a wake past its `deadline` without a sync, and with `allowProof = false` runs no proof (DMA-540).
- Mobile: `P2pTracker.registerDevice(pushToken, provider, apns)` and `unregisterDevice()` register this install's push token on `PUT`/`DELETE /exchange/v1/p2p/ext/devices/{deviceId}` with the capabilities `wake_v1` and, when Steam writes are on, `steam_writes`. Call them after login and on a new token, and on logout before the DMarket session ends (DMA-540).
- The mobile heartbeat sends the `wakeId` it answers and `trackerState.network` and `trackerState.backgroundProveAllowed` (DMA-540).
- New lifecycle event `WakeFinished`; `WakeReceived` gains `wakeId`, `transactionId`, `reason` and `expired` (DMA-540).
- Android: `AndroidTracker.install(nativeProofs = true)` proves decisive transitions with the native TLSN prover over the host's `OkHttpClient`, in `NotaryConfig.mode` `mpc` or `proxy`; off by default. `AndroidTracker.prover` (`NativeNotaryProver`) gives `progress` and `traffic` per proof and `cancel(dealId)`, which ends the proof with `PROOF_CANCELLED_REASON` (DMA-540).
- Mobile: the tracker keeps each end-of-deal proof it sent for 30 days from the deal's final status, in the account's storage; logout, a Steam account switch and an unlink erase it. `AndroidTracker.clearStoredProofs()` (`MobileTracker.clearStoredProofs()`, `P2pTracker.clearStoredProofs()`) erases it on demand (DMA-540).
- Mobile: `P2pTracker.updateStatus(dealId, allowCellularProof, retries)` takes the deal's permit on `POST /exchange/v1/p2p/deals/{id}/refresh` before it runs and allows `1 + retries` notary sessions under it (a cancelled one counts; `retries` defaults to 1). `StatusUpdate` gains `nextAllowedAt` and `retryLeft`, and a refresh 429 sets `retryAfter` to its exact `Retry-After` for that deal only (DMA-963, DMA-1016).
- Mobile: `UpdateFailure.PROOF_REFUSED` reports a proof DMarket received and refused (`verified: false`) during a manual status update (DMA-1016).
- A proof whose delivery to DMarket got no verdict (a 5xx, a timeout, a 429) is sent again with the same bytes within the hour instead of a new notary session, and a resend DMarket answers "already accepted", or one on a deal that no longer needs a status update, counts as verified. `LifecycleEvent.ProofFailed` gains `undelivered`, and `Deal` gains `needsStatusUpdate` (DMA-1016).
- `TrackedDeal.transactionId` carries the deal record's id from the heartbeat, the id a mobile wake names its deal by (DMA-1066).

### Changed

- Android: `trade-tracker-core` depends on the new artifact `com.dmarket.p2p:trade-tracker-prover-android`, which carries the TLSN prover's native libraries for `arm64-v8a`, `armeabi-v7a` and `x86_64` (DMA-540).
- The bundled TLSN prover is `@dmarket/steam-provenance` 1.2.0 (`GIT_SHA` 21864905497b64532eb2b40efa99a56695a9a895); `pkg/` and `transport/` are unchanged (DMA-540).
- The mobile tracker is assembled in common code: `MobileTracker` over a `MobileTrackerPlatform`, which `AndroidTrackerPlatform` now extends. `AndroidTrackerStores` is renamed `MobileTrackerStores`; `AndroidTracker.install` is unchanged (DMA-661).
- Android: `P2pTrackerWorker` gives each wake 9 minutes and puts its outcome in the work's output data (`outcome`, `cause`) (DMA-540).
- `WakeAcknowledger.acknowledge` takes the wake id and its `WakeOutcome` (DMA-540).
- Android: a throw from `MarketplaceTokenSupplier.supply` is a temporary DMarket connection failure with no sign-in prompt (`DM_CONNECTION_ERROR` after two in a row), no longer a logout. Return `null` when there is no DMarket session (DMA-663).
- Android: each Steam offer create and cancel is reported to DMarket as soon as Steam answers, before the next write and before any proof, instead of in one call at the end of the sync (DMA-662).
- A 429 on `POST /exchange/v1/p2p/ext/notary` emits `RateLimited` instead of `ProofFailed`, and a manual status update reports it as `UpdateFailure.RATE_LIMITED`, not `NOTARY` (DMA-1016).
- Mobile: a proof that was made but not delivered is `UpdateFailure.DMARKET` on a manual status update and `failed/other` on a wake, not `notary`, and a manual update sends it again even when the deal's permit is spent. `StatusUpdate.retryLeft` is at least 1 while such a proof waits; a 429 on its delivery still answers `RATE_LIMITED` with its `retryAfter` (DMA-1016).
- On a deal where this device is the buyer (`TrackedDeal.role` `BUYER`), a changed decisive status no longer runs a notary session: the seller's tracker proves it, and the buyer's report goes once without a proof (`ProofSuppressed` with `ProofSkipReason.SELLER_PROVES`). DMarket refusing that report is no `UpdateFailure` and does not fail a wake; a `proveAfter` mark is still proven (DMA-664).

### Fixed

- Trackers no longer go offline after Steam's November 24 update: the Steam credential is read from the `steamLoginSecure` session cookie. `SteamScrapeConfig.tokenRegex` and `steamIdRegex` are no longer read (DMA-1070).
- Mobile: a `prove_offer` or `prove_release` wake whose deal still waits on its proof, an offer awaiting Steam Guard included, now ends with the final ack `deferred` (`cellular_not_allowed`) or `failed` (`notary`, `os_killed`, `other`) instead of `done`. The first ack stays `done` (DMA-1066).
- Mobile: when the Steam session is gone or could not be renewed, the tracker still sends a heartbeat with `trackerState.steamSession` set to that state, once per change of state, so DMarket stops counting the device reachable; before, it sent nothing until the session came back (DMA-664).
- Mobile: a wake whose Steam offer create got no answer from Steam now ends with the final ack `failed` (`other`) instead of `done` (DMA-664).
- Mobile: a Steam offer create cut short by a wake's deadline after its request went out keeps the deal held across a restart until the offer is found among the account's sent offers, so a second offer is not created in the meantime (DMA-664).
- Mobile: a Steam offer create that got no answer (a timeout, a dropped connection) is no longer reported `failed` at once: the tracker looks for the offer among the account's sent offers for 2 minutes and reports it when found. With `reportUnsentCreates = false` a create whose offer is not found is dropped unreported, so its lease lapses (DMA-664).
- A Steam offer create or cancel stopped by the host (a wake's deadline, the OS stopping the work) is no longer reported `failed` on `/trade-actions` and no longer parks the partner (DMA-664).
- Android: a wake whose `P2pTrackerWorker` starts before the app has built the tracker waits up to 2 minutes for it and then runs, instead of ending at once with no sync and no ack. With no tracker by then the work ends with `outcome` `failed` and `cause` `other` and no ack is sent (DMA-540).

### Removed

- `KtorSteamSessionScraper` is replaced by `CookieSteamSessionScraper(gateway, sessionCookieName)`; hosts that construct it must switch (DMA-1070).

## [1.3.0-beta] - 2026-11-10

### Added

- Opt-in Worker egress for proxy issuance: `NotaryConfig.transport` and headless/SDK `prover.transport` (`"direct"` or `"egress"`, default `"direct"`). It needs a capable prover package and a configured Worker; MPC with egress is rejected (DMA-501).
- Opt-in notary proxy issuance: `NotaryConfig.mode` and headless/SDK `prover.mode` (`"mpc"` or `"proxy"`, default `"mpc"`). The shipped `@dmarket/steam-provenance@1.0.1` supports MPC only; proxy and egress need 1.1.0 or later through `prover.assetsDir` (DMA-501).
- The host can pause offer creation while cancels and trade tracking keep running. New `setCreatesPaused(handle, paused)`; while paused, `awaitDirectiveOutcome` answers `status:"creates_paused"` for an offer it would have created (DMA-482).

### Fixed

- A DMarket access token the server refused with a 401 while its `exp` was still ahead is no longer resent on every cycle: it is held back for 15 minutes (`DefaultMarketplaceCredentialProvider.Config.refusedAccessHold`), across restarts through two new defaulted `MarketplaceRefreshStateStore` methods. A refresh that then fails with a non-401 shows a connection error for four attempts and the sign-in prompt on the fifth. A host provider that answers a 401 with the refused token itself now gets one request and no retries (DMA-1007).
- Token rotation keeps each DMarket cookie's own attributes (`HttpOnly`, `domain`, `path`, `sameSite`) (DMA-815).
- The web vault keeps the Steam credential in `storage.session` and removes the old copy. A host that opens `storage.session` to content scripts with `setAccessLevel` must close it first (DMA-817).
- Partner persona names for the impersonation check are read from `IPlayerService/GetPlayerLinkDetails`, so an offer to a renamed account is now flagged. New config field `SteamEndpointsConfig.getPlayerLinkDetailsPath` (DMA-857).
- A warning on an active offer is cleared while the persona-name read fails, unless the warning was made on the name. `SuspiciousOffer.byName` now also marks a sent offer flagged on the name (DMA-818).

## [1.2.0-beta] - 2026-11-03

### Added

- `SuspiciousOfferCheck` flags active Steam offers and reports them in the new lifecycle event
  `SuspiciousOutgoingOffers`, once per offer and level; it never cancels or changes an offer (DMA-818, DMA-819).
  Outgoing `UNLINKED_GIVE_ONLY`: no tracked deal, no own create lease (`tracker_create_leases`, 24 h) and no trusted
  partner explains a give-only offer. `IMPERSONATION`: a partner in `TrackerConfig.knownScamPartners` (seeded with
  `76561198781084366`) or whose persona name poses as DMarket (look-alikes, leetspeak, separators, one typo; names via
  the new `SteamReadClient.personaNames`, a failed read is `SteamReadFailed("persona_names")`); a received offer
  (`scanReceivedOffers`, on in `createBrowserLoop`) only when active, taking the user's items and from a known scam
  account, since DMarket's deposit bots send the same shape. Reads happen only with a tracked deal or on the host's push
  `{"type":"wake_all","reason":"offers_page"}`, at most once per `activeOfferIntervalMs` or per 30 s on request. The
  event carries `direction`, `personaName` and `cleared` (earlier-reported offers a later read listed and no longer
  flags). JS: `trustPartner(steamId)`, `setKnownScamPartners(handle, ids)`, `startTrackerWithEvents(…,
  knownScamPartners)`. API: `SteamSentOffer` gains `assetIdsReceived` and `direction` (default `SENT`);
  `SteamReadClient.offers()` reads both lists in one call; `TradeTrackerLoop(offerGuard = null)` leaves the check off.
  Breaking for a web host: `createBrowserLoop` reports received offers, so read `direction`.
- Received offers from an account whose persona name poses as DMarket are checked against DMarket's own record when
  `TrackerConfig.receivedOfferNameCheck` is on (off by default). Such an offer is `IMPERSONATION` when DMarket answers
  that it is not one of its bots' offers and that answer is at least `isTradeOurGraceMs` old (default 120 000); DMarket's
  "ours", no answer or a younger answer leave it unflagged, and a known scam account still wins. The question is the new
  port `DmarketOfferVerifier`, implemented by `KtorMarketplaceClient.isOurs` as one unauthenticated
  `GET /marketplace-api/v1/plugin/is-trade-our/{offerId}` with no retry or refresh and its own 5 s timeout; any failure
  is no answer, reported as `SteamReadFailed("is_trade_our")`, and ends the asking for that scan. At most 5 offers are
  asked per scan, those not yet warned about first and the newest first, a "yes" is remembered while the offer is
  listed, and a warning is never cleared on a scan that got no answer or no persona name for it (sent offers included),
  nor because the sender renamed away from DMarket: only DMarket's "yes" clears it. The grace runs on DMarket's server clock,
  from the HTTP `Date` of its first "not ours" reply to that of the current one: `isOurs` returns a
  `DmarketOfferAnswer(isOurs, serverTime)`, and a reply without a usable `Date` never ends the grace. The first stamp
  is kept by the new `OfferGuardStore.recordNotOurs`/`notOursSince` so a worker respawn does not restart it; neither
  Steam's `time_created` nor the device clock counts, so a device clock running fast or changed between scans cannot
  move it. Such an offer carries
  `SuspiciousOffer.byName` (`"byName": true` on the wire), so a host tells it from a known scam account. `OfferGuardStore` gains `reported()`. `TradeTrackerLoop` and
  `TradeTrackerCore.createLoop` take a trailing `offerVerifier` (default none: no name-based warning);
  `createBrowserLoop` passes its marketplace client. `TrackerConfig` gains both fields as its last parameters.

### Changed

- After a refused credential (401 on the heartbeat) the next heartbeat waits one floor, then doubles, capped at 15 min;
  a heartbeat that gets through or a new credential resets the streak. It retried every due cycle before.
- `DealRoleBinding.allowsWrite` refuses a write before the first heartbeat (`activeTracking == null`); within a
  heartbeat an absent or `UNKNOWN` role still allows it, as before.
- **BREAKING (JS): `createTrade(...)` and `TradeTrackerLoop.createTrade` are removed (DMA-814).** The host built the
  Steam offer from whatever the page sent. `awaitDirectiveOutcome(handle, dealId, timeoutMs)` /
  `TradeTrackerLoop.awaitDirectiveOutcome(dealId, timeout, cycleScope)` takes only a deal id, fetches the deal's
  `create_offer` directive with its own `POST /p2p/deals/{id}/create-trade` (new `MarketplaceClient.startDelivery`; the
  backend parks the lease under the caller for 2 min, DMA-610, so a heartbeat never sees it while the page waits) and
  runs it through the heartbeat's directive path, so a later lease of the same directive never writes a second offer. A
  `reasonCode` is `Failed` with `the backend refused the delivery: <code>`; an answer without `createOffer` is settled
  from the deal's claim, else the call is repeated once after 2 s (`LoopConfig.createDirectiveRetryDelays`) and ends in
  `Failed`. Each call is the seller's consent for the current attempt, so call it only on the seller's request. The
  outcome JSON is unchanged (`failed`/`OTHER`, `duplicate:true`, `create_in_flight`). Time to `Failed` without a
  directive about 2.5 s; worst case with 30 s HTTP timeouts 62 s warm, 92 s on a fresh instance. Debug harness:
  `createTradeInSession` is now `awaitCreateInSession(handle, dealId, timeoutMs)`.
- `DealActionResponseDto`/`DealActionResult` gain `createOffer` (`CreateOfferDto`), mapped to a `create_offer`
  `Directive`; `DealActionResponseDto.toDomain` takes the deal id. `P2PDealState.fromWire` accepts the gateway's
  spelling without the `P2P_DEAL_STATE_` prefix, which decoded every state as `UNKNOWN` before.

### Fixed

- `FetchMarketplaceCookieTokenStore` keeps the `HttpOnly` flag when it rewrites the session cookies after a token
  rotation; `cookies.set` treated an absent flag as non-HttpOnly (DMA-815).
- The single-trade history read (`transfersByTradeId`, `GetTradeStatus`) built its URL from the literal text
  `${endpoints.steamApiBaseUrl}${endpoints.getTradeStatusPath}` and never reached Steam, since DMA-318.

## [1.1.0-beta] - 2026-10-28

### Fixed

- A `cancel_offer`'s answer is read from Steam's body on every HTTP status. Steam serves its EResult envelope
  `{"success":<n>}` under a `500` as readily as under a `200`, and the HTTP layer threw on the status first, so an
  EResult `11` under a `500` read as a bare `HTTP 500`. A `200` carrying an HTML or login page, an empty body or `{}`
  was reported as a cancelled offer; it is now a failed cancel. Only `{"tradeofferid":…}` under a 2xx, or EResult `1`,
  is a cancel that landed.
- A `create_offer` Steam answered EResult `16` (Timeout), under any status, reads as
  `Steam create answered EResult 16 (Timeout)`: a transport failure (`SteamCreateFailureCause.TRANSPORT`), held and
  settled from the sent offers under `LoopConfig.unansweredCreateGrace`. It read as an unrecognised failure.
- A cancel Steam did not answer (no response, or EResult `16`) whose offer could not be read reports nothing and keeps
  the directive, told as `DirectiveDropped`: a `failed` would have it written again on nothing. Only with
  `LoopConfig.checkFailedCancels`.

- A proof `/notary` refuses with a 4xx, for a deal that has closed or is gone, is that transition's verdict, like
  a delivered `verified: false`. It was read as a proof the backend never saw: the transition was proven again on
  every wake while the deal stayed tracked, and each refusal counted towards parking the prover for every deal.
  The `ProofSubmitted` event carries the status and the gateway's code (`HTTP 409 P2P_DEAL_CLOSED`). A 5xx, a
  `408` or a transport failure is still retried.
- A Trading API key goes out as `X-Api-Key` in the case it was pushed in. `TradingApiKey.publicKey` was
  lowercased, and DMarket looks a key up by its exact string, so a valid key registered in capitals was refused.
  Keys are still compared without regard to case: the same key pushed in another case is `KeyChange.SAME`, and
  requests carry the spelling pushed last.
- A create whose request Ktor's JS engine rejected (`Error: Fail to fetch`, which is how every create's network
  failure reads, in the browser too) is a transport failure (`SteamCreateFailureCause.TRANSPORT`) rather than an
  unrecognised one: `SteamWriteConfig.transportFailureMarkers` gains `fail to fetch`. Such failures now count
  towards the create surface's breaker (`globalBreakerThreshold`) and carry the transport cause.
- `trackerCoreVersion()` and the heartbeat's fallback `clientVersion` report the real library version.
  Both returned a hand-written `0.1.0-SNAPSHOT` through every release up to 1.0.3-beta; the value is now
  generated from `VERSION_NAME` at build time.
- History states 4, 5, 6, 7, 9 and 11 are decisive transitions, alongside 3 and 12. A reversal Steam
  reported as 4, 5, 6, 7 or 11 went out unproven, and a refund is never moved on an unproven report.
- A heartbeat that comes due while a cycle runs goes out right after that cycle. The next wake took it for a failed
  heartbeat and retried it a poll floor later, so a watch cycle that ran past the beat pushed `HeadlessTracker`'s
  heartbeat from 80 s to ~140 s at a `ttlSeconds` of 85. A heartbeat that was tried and failed is still retried after
  a poll floor. In the browser the alarm's one-minute floor applies either way.

### Added

- A second npm package, `@dmarket/p2p-tracker-headless`: the headless tracker for Node.js hosts, with its prover
  processes and the same pinned TLSN prover, built from `:headless-js`; `core/npm/prepare-package.sh headless-js`
  prepares it.
- `DirectiveStatus.NOT_ACTIONABLE` (`not_actionable`): a cancel whose offer is no longer live, the command spent
  without a confirmed cancellation. A stored outcome or write claim whose status a build cannot name is skipped where
  it is read and kept in storage.
- `LoopConfig.reportNotActionable`, off by default: a cancel decided by `FailedCancelCheck.decide`. A live offer
  (`2`, `9`) is `failed`; a terminal one (`3`–`8`, `10`, `11`) is `not_actionable` and the cancel is marked handled; an
  unanswered cancel whose offer reads `6` is `success`. The read that settles a cancel also reports the offer's code on
  `/trade-events` for a deal the heartbeat does not track, once.

- `sanitizeHttpFailures`, `createHttpClient`, `createSteamHttpClient` and `createMarketplaceHttpClient` take a
  trailing `describeTransportCauses`. On, a failed fetch that Ktor's JS engine reports as a bare `Fail to fetch`
  throws an `HttpTransportException` whose `detail` is the cause Node's fetch gives (`read ECONNRESET`,
  `UND_ERR_SOCKET: other side closed`, a DNS error), redacted and capped, ahead of the redacted URL; the message keeps
  `Fail to fetch`, so it is still a transport failure. Off by default, so the browser's failures read as before;
  `HeadlessTracker` turns it on.
- `LoopConfig.checkFailedCancels`: a `cancel_offer` Steam refuses is followed by one read of its offer, and the
  offer's state decides the report (`FailedCancelCheck`). Steam refuses a cancel of an offer that is no longer active
  with an error that alone reads like a network failure. An offer already countered, expired, cancelled, declined,
  invalid or cancelled by second factor reports `FailedCancelCheck.ALREADY_INACTIVE_STATUS` (`FAILED` for now) with
  the state as its error, e.g. `offer already canceled (state 6)`, and is marked handled: a re-lease of it is
  answered with that outcome, not another cancel. An
  accepted or escrowed offer reports `FAILED` with that state; an open or unread one reports Steam's error as before.
  Each check is told as `LifecycleEvent.FailedCancelChecked`. Off by default; `HeadlessTracker` turns it on.
- `startTrackerWithEvents` and `createBrowserLoop` take an optional trailing `clientVersion`: the host's
  own build, sent as the heartbeat's `clientVersion` so the backend can tell which build a device runs.
  Omitted or blank, the heartbeat reports this library's version as before. Appended last, so existing
  positional calls are unchanged.
- A tracked deal's `proofSites`: the places the backend enforces a proof at on that deal. A decisive code
  whose site is not listed is reported at once, without a proof. An empty list, or a site name this build
  does not know, proves the full decisive set as before.
- `TrackedDeal.deadline` (when the phase its watch serves times out) and `Directive.deadline` (a
  `create_offer`'s create deadline) read the heartbeat's `deadlineTime`; `HeartbeatResponse.dealDeadlines()`
  gives each deal the earlier of the two. Absent, blank, malformed or zero is `null`, never a failed
  heartbeat. Informational: the loop does not act on them.
- `TrackedDeal.assetId` reads the heartbeat's `assetId`, in the deal snapshot's form; blank is `null`.
- A host that runs without a browser can compose the loop itself:
  - `MarketplaceAuthenticator.headersFor` lets an authenticator sign each DMarket request (method, path
    with query, exact body) instead of attaching a token. The default is unchanged.
  - `HeaderSessionSteamOfferCreator` and `HeaderSessionSteamOfferCanceller` send the Steam session, the
    `sessionid` and the anti-CSRF `Referer`/`Origin` as explicit headers. They build only the fixed create
    and cancel URLs, like the browser writers.
  - `PersistedTrackerProgressStore`, `PersistedLoopStateStore` and `PersistedDeviceIdStore` keep the loop's
    state over any `DeviceKeyValueStore`.
  - `LoopConfig.requireLinkedSteamId` takes no Steam action while the heartbeat names no linked Steam
    account (`LinkedSteamIdUnknown`), and `LoopConfig.minWriteTokenLifetime` defers creates on a token about
    to expire. Both are off by default.
  - `TradeTrackerLoop.linkedSteamId`, and `RuntimeSurface.Headless`, which reports platform `sdk`.
  - `PushedSteamToken.check` vets a Steam access token a host pushes in: a steamid64 `sub`, a `web`
    audience, no refresh audience (`renew`/`derive`) and an `exp` still ahead. A refusal's reason never
    carries the token.
  - `PushedSteamSession` holds a pushed Steam token in memory and is the loop's credential cache and source
    (`vault`, `scraper`), so a push reaches the loop's next cycle without waiting for the previous token to
    go stale. It binds to the account the last heartbeat named as linked, once a heartbeat for the current
    DMarket account has come back (`heartbeatReturned`, `forgetLinkedAccount`, `boundSteamId`); before that
    the first token is held on trust. A token for another account is refused
    (`SteamPushResult.WrongAccount`) and never evicts the held one. Nothing is written to storage, and no
    result carries the token: `SteamPushResult.Held` names only the account and the expiry.
  - `HeadlessTracker` composes and drives the loop for such a host. The host pushes the Trading API key
    (`pushTradingApiKey`, held once a signer is built for it; `TradingKeyPushResult`) and a Steam access
    token (`pushSteamToken`); both stay in memory, and the first key and every held token heartbeat at once.
    It neither heartbeats nor touches Steam until a key and a live token are held, binds the Steam account
    fail-closed, starts no create on a token with under 30 minutes left, and generates the Steam `sessionid`
    from the platform's CSPRNG. `HeadlessPlatform` takes the storage for the loop's non-secret state
    (`storageFor`, one store per Steam account), the clock, an event observer and an optional HTTP engine;
    `state()` reports what is held without either secret.
  - `HeadlessTracker` serves one DMarket account. A key pushed while another is held replaces it only after a
    heartbeat signed with it names the Steam account the held key is bound to (`KeyChange.ROTATED`). A key for
    another account is refused (`TradingKeyPushResult.AccountChanged`, naming both public keys and both linked
    accounts), and so is one DMarket refuses (`Invalid`) or whose heartbeat does not come back (`Unverified`):
    the held key and the binding stay, and switching accounts takes a restart. The check is one heartbeat beside
    the loop, for the same device, and leaves the loop's schedule as it was. With no account bound yet a checked
    key replaces the held one (`KeyChange.REPLACED`); with no Steam token ever pushed there is nothing to check,
    and the first heartbeat after a token is pushed takes the binding. A key whose account links no Steam
    account is another account's.
  - `TradingApiAuthenticator` signs each DMarket request with a Trading API key (`TradingApiKey`): Ed25519
    over method, path with query, body and timestamp, sent as `X-Api-Key`, `X-Sign-Date` and
    `X-Request-Sign`, with nothing to refresh on a `401`. `platformEd25519Signer` signs through the JDK on
    the JVM and through WebCrypto on the web (Chrome 137+; Node 24), and refuses a secret that does not
    belong to the public key. The secret is never sent.
  - `HttpConfig.maxReportBodyBytes` caps the body of one `/trade-events` or `/trade-actions` request; a
    longer batch goes out as several requests, in order, and a single report over the cap goes alone. A
    gateway that buffers a large body to disk can check a request signature against an empty body, so a
    signed batch past its buffer is rejected. `null` (the default) means off in the browser and 7 KiB on
    `HeadlessTracker`; `0` is off. Appended last, so positional calls are unchanged. A failure stops the
    batch: reports already sent keep their results, and the rest count as unacknowledged and go out again
    on a later cycle. `reportTradeStatus` signals that case with `TradeStatusBatchInterruptedException`,
    which carries what was delivered.
  - `BundledWasmProverModule` takes an optional `WasmProverHost`: where the prover's assets are, the
    compiled `.wasm` to hand to its init, the `WebSocket` constructor for each notary connect, and a
    connector for the target leg in place of the `wss://` proxy. Every member defaults to what the
    extension does, so the browser path is unchanged. `WasmProverHost.onTargetResponse` is handed the
    target's HTTP status before the presentation is built and can refuse it; unset, the status is not read.
  - `HeadlessPlatform.proving` (`HeadlessProving`) lets `HeadlessTracker` prove through a host that runs the
    prover itself (`ProofHost`), at most one proof at a time by default and two at most. `HostedNotaryProver`
    hands each proof to the host as a credential-free `NotaryProofRequest` with the Steam token and session
    id beside it (`HostedProofRequest`), and a `NotaryUpgradeSigner`: the host asks it for the notary upgrade's
    `X-Api-Key`, `X-Sign-Date` and `X-Request-Sign` right before it connects, signed afresh each time over
    `GET` of the notary URL's path with an empty body (`TradingApiNotaryUpgradeSigner`). The key never leaves
    the tracker. No proof starts on a Steam token with under 30 minutes left (`PROOF_TOKEN_EXPIRING_REASON`).
    The host answers `HostedProofOutcome`: a presentation, or a `ProofFailure` that keeps what ended the proof
    apart (refused upgrade and its status, closed session and its code, unreachable notary, protocol version,
    Steam leg, MPC limits, killed prover and why, not started); `ProofFailures.classify` reads one out of what a
    host observed. Without `proving` the tracker makes no proof, as before.
  - `runHostedProof` runs one such proof in a host's prover context with the wasm prover over the
    `WasmProverHost` seams; the notary socket must authenticate by headers. `HeaderSteamProofCookieSource`
    (and `PushedSteamSession.proofCookies`) builds the Steam web session a cookie-authenticated proven read
    sends from the token. `TradingApiSignature.redact` blanks signed-header values in a log line.
  - `HeadlessTracker`'s heartbeat reports `foreground` from the token: `true` while the token has 40 minutes
    left and no heartbeat has named another Steam account as linked, from the first heartbeat on. That is 10
    minutes more than a create needs: DMarket keeps a seller present for a few heartbeat cadences after the last
    `foreground: true`, and a deal a buyer accepts on that tail still gets its create. Once an
    account is bound, a token that expires or is
    missing no longer stops the heartbeat: it goes on for the bound account with `foreground: false` and
    touches nothing on Steam. In the loop these are `LoopConfig.foregroundMinTokenLifetime` and
    `LoopConfig.heartbeatWithoutCredential`, off by default.
  - `HeadlessTracker` keeps the loop's state per account: `HeadlessPlatform.storageFor` is called for the
    Steam account DMarket links to the key's account. Until the first heartbeat names it, the state of the
    held token's account is read and writes are held in memory; a heartbeat for that account writes them,
    one for another drops them.
  - `HeadlessTracker(steamWrites = false)` builds no offer writer, and `LoopConfig.steamWrites` off drops
    every leased `create_offer` and `cancel_offer` unreported and refuses `createTrade`.
  - `LoopConfig.reportUnsentCreates` off never answers `FAILED` for a `create_offer` that did not reach
    Steam (refused by the account or buyer-role guard, or deferred), which DMarket reads as the seller failing
    to deliver; the lease lapses instead. `HeadlessTracker` turns it off.
  - A 429 from DMarket quiets `HeadlessTracker` until `Retry-After` has passed and not before a backoff that
    doubles from 30 s to 10 min, with up to a quarter more at random. `createLoop` takes the `Random` its
    draws use.
  - `RuntimeSurface.Headless` has its own cadence: it aims its heartbeat `CadenceConfig.headlessHeartbeatMarginMs`
    (5 s) inside the advertised ttl, not a whole poll floor, above a `headlessHeartbeatFloorMs` of 30 s, so at
    the 80-95 s DMarket hands out it beats every 75-90 s instead of every 60 s. Its poll floor stays the
    browser's `webPollFloorMs` (60 s), and with it how often Steam is read. `CadencePolicy.heartbeatMargin` and
    `heartbeatWakeDelay` expose the rule. Every other surface is unchanged.
  - `HeadlessTrackerState` adds `trackedDealIds`, `clockOffset` and `clockSkewed` (DMarket's `Date` against
    the host's clock, past `HeadlessTracker.MAX_CLOCK_SKEW`), `steamNotLinked` (the heartbeat's
    `403 P2P_STEAM_NOT_LINKED`), `updateRequired` and `updateDueTime`, and `dealDeadlines` (the last
    heartbeat's, by deal). A key refused while the clock is off is `Unverified`, not `Invalid`.
    `TradeTrackerLoop.trackedDealIds` lists the last heartbeat's deals.
  - `HeartbeatResponse.updateRequired` and `updateDueTime` read the backend's minimum-version signals; absent,
    they are `false` and `null`, and a malformed time is no schedule.
  - `KtorMarketplaceClient(onServerDate = …)` hears the `Date` of every DMarket reply, a refusal included, and
    `HttpStatusException.serverDate` carries it. A failed heartbeat's body is read for the gateway's
    machine code, carried as `MarketplaceServerErrorException.errorCode`: the `code` field of the gateway's
    `{"code","message"}` reply as sent, a status text with no `P2P_` prefix included, or the first `P2P_…`
    token in a body that is not such an object.
- `DirectiveExecuted` carries the deal it acted for and the outcome's error.
- `LoopConfig.unansweredCreateGrace`, off by default: a `create_offer` Steam did not answer
  (`SteamCreateFailureCause.TRANSPORT`) is not reported `FAILED`, since Steam may have made the offer and
  `FAILED` would leave it with nobody to cancel it. The deal's claim stays in flight, so no second create
  starts, and later cycles read the account's sent offers (`SteamReadClient.sentOffers`, `SteamSentOffer`):
  the offer to the same partner giving the same assets is reported `needs_confirmation`/`success` with its
  id; none once the grace has passed since the attempt is reported `failed`; a failed read waits. The check
  ends with the claim's TTL or the create's deadline (`UnansweredCreateCheck`), reporting nothing, told as
  `DirectiveDropped` with `UNANSWERED_CREATE_UNSETTLED`. `LifecycleEvent.CreateUnanswered` says a create is
  held. `DealWriteClaim.unanswered` (`UnansweredCreate`) and `DealWriteClaimStore.replace` (a compare-and-set)
  carry it; an implementation of `DealWriteClaimStore` outside this library must add it. `SteamReadClient.sentOffers`
  has a default that throws, so such a create is then never settled by a read. `HeadlessTracker` turns it on
  with a two-minute grace.
- `DirectiveDropped.dealId` names the deal of an offer write dropped because `LoopConfig.steamWrites` is off
  (reason `OFFER_WRITES_DISABLED`, now public). Appended last with a `null` default; the event's JSON carries
  `dealId` only when it is set, so the browser's events are unchanged.
- A heartbeat sent with no Steam session (`LoopConfig.heartbeatWithoutCredential`) tells each leased
  `create_offer` and `cancel_offer` it does not run as a `DirectiveDropped` with its deal and
  `STEAM_SESSION_MISSING_DROP_REASON`. They stay unreported, as before.

### Changed

- `SteamOfferCanceller.cancelOffer` returns a `CancelOfferResult` (`Cancelled`, `NotLive`, `Unanswered`, `Refused`)
  instead of throwing on a cancel that did not land.

- The history axis joins a deal with no trade id by the heartbeat's `assetId` and reads no
  `GET /exchange/v1/p2p/deals/{id}` for it; a ref that matches nothing waits for the next heartbeat rather
  than a deal read. From a backend that does not send the field, the lookup works as before.
- The browser facade persists loop progress, loop state and the device id through the common persisted
  stores over `chrome.storage.local`. Storage keys and value formats are unchanged.
- The TLSN prover moves to steam-provenance commit `ac583a4` (1.0.3-beta shipped `99e090a`), and is now
  taken at build time from the npm package `@dmarket/steam-provenance`, pinned to exactly
  `0.1.0-SNAPSHOT.30` and to that release's registry integrity, instead of from a copy committed to this
  repository. The layout hosts rely on is unchanged: `pkg/`, `transport/` and `VERSION` at the package
  root, and the prover package is not added to `dependencies`. The build verifies the pin, the package's
  `SHA256SUMS` and `WASM_SHA256` before it copies anything. Deploy against a notary built from `ac583a4`'s
  `dep/tlsn` pin.
- The TLSN prover moves to `@dmarket/steam-provenance@1.0.1`, steam-provenance commit `3fe3354`
  (`3fe335478bb7078372900de7fd0dee481bc8fdb3`). It embeds the same TLSNotary revision as `ac583a4`
  (`dep/tlsn` `0231612`) and speaks the same `tlsn.notary.v2` subprotocol, so it works against the same
  notaries. Its built-in root set no longer trusts the compromised eMudhra and AAA Certificate Services
  roots; Steam's hosts chain to ISRG Root X1 and are unaffected. `transport/` gains `connectTcp` and
  `TcpIoChannel` (direct TCP for the target leg through a host connector) and a Node-only `dist/node.js`,
  which imports `node:` built-ins and is reachable only through the transport's `/node` export: nothing in
  the browser path loads it.

## [1.0.3-beta] - 2026-09-23

### Fixed

- `create_offer` and `cancel_offer` no longer fail with `no Steam session cookie` after a browser
  restart. Steam's `sessionid` is a browser-session cookie while the login cookie persists, so a write
  that fired before the user opened Steam found no `sessionid` and gave up without contacting Steam. The
  write actuals now mint it with one request to the community root and fail only if it is still absent.

## [1.0.2-beta] - 2026-09-23

### Fixed

- A failed `cancel_offer` outcome carries Steam's own (redacted) refusal reason instead of a generic
  string, so an offer Steam already closed can be told apart from a transient failure.
- A replacement `create_offer` for a deal whose offer Steam closed without a trade (expired, cancelled,
  declined, invalid items, cancelled by second factor) now creates a new offer instead of re-reporting the
  dead offer's id. The deal's create claim is released when the watch sees the offer closed, and a
  suppressed duplicate checks the claimed offer on Steam before replaying it.

### Added

- `DeadOfferClaimReleased` lifecycle event.

## [1.0.1-beta] - 2026-09-08

### Added

- Refused directives are reported as `unsupported` / `malformed`, releasing their lease.
- Targeted single-trade history read when the windowed read has no row for a deal.

### Changed

- Offer states 8 and 10 are decisive transitions.
- A decisive closure no proof can cover is reported once, unproven, instead of withheld.

## [1.0.0-beta.1] - 2026-09-04

First public release of the trade-tracker core. It is the **seller plugin core** of DMarket's P2P
flow, where skins stay in users' Steam inventories rather than in DMarket custody: it heartbeats to
the backend, executes device-leased directives, watches both Steam trade axes, and reports raw Steam
status codes. The buyer has no plugin, and this library contains **no UI** — each client links it and
provides its own.

This is a **beta line**. The tracking path is complete and functional. TLSN proof generation ships
behind a host-supplied proving context and stays inert until the backend flips per-trade
`proof_required` — see *Current limitations* in the [README](README.md).

### Added

**The loop and the pure engine**

- A directive-driven runtime cycle. `TradeTrackerLoop` heartbeats, executes the directives the
  backend leased to this device, watches the deals it was told to watch, reports every outcome, and
  arms its own next wake. Three entry shapes: `runOnce()` for OS-driven wakes, `start(scope)` for a
  continuous loop, and `wakeFromPush(signal)` for a one-shot push callback. Cycles are
  single-flighted by a mutex, so a scheduled wake and a delivered push can never run one
  concurrently.
- **Every decision is a pure function.** `DirectivePlanner.plan(heartbeat, handled)` filters the
  leased directives down to what this tick should execute, enforcing single-flight per directive id
  and dropping malformed or unknown actions so a new backend action is forward-compatible.
  `TrackerTick.reduce(now, tracking, observed, reported)` compares the freshly observed raw Steam
  codes against the last-reported baseline and emits one report per changed axis, plus a proof
  intent where one is due. Neither reads a clock nor performs IO, so the whole decision surface is
  unit-testable with **zero mocks**.
- **The backend decides; the client executes.** The client never chooses what to create or cancel and
  never decodes a Steam status — it forwards raw codes and the backend owns the deal state machine.
  Its only local classification is change detection plus a fixed decisive set for proof routing.
- `:domain` is pure by construction — no HTTP client, no platform API, no clock — enforced by the
  module graph, and it is the audited surface. `:core` keeps every side effect behind a port, with a
  web implementation and a safe default per port so unimplemented platform seams still compile.

**The two Steam write surfaces**

- **Exactly two writes — create and cancel, never confirm.** A leased `create_offer` POSTs a new
  trade offer and **stops at `CreatedNeedsConfirmation`**; the user confirms in the official Steam
  app. A leased `cancel_offer` cancels a sent offer. Enforcement is by encapsulation: each write
  builds only its one fixed URL, so no confirm, Guard-code or `mobileconf` endpoint is reachable
  through these ports — and those suffixes are deliberately not host-tunable, because a
  remotely-tunable write path could reach a forbidden endpoint.
- A cancel's outcome is read from Steam's resulting offer state, not from the HTTP status alone.
- A refused create names its cause in the outcome it reports back.

**Create back-pressure**

- **Per-counterparty create chains.** Steam caps outstanding offers per partner and blocks the whole
  POST surface if you keep pushing past that cap, while the backend leases every create it wants
  done — often dozens, often all for one partner. So creates are grouped by counterparty and run as
  one chain per partner: concurrent across partners, strictly sequential within one, stopping at the
  first failure. The grouping and capping is a pure function (`CreateChainPlanner`).
- **A jittered, escalating cooldown.** `SteamWriteThrottle` parks a refused counterparty, and parks
  the whole create surface once a global failure threshold is crossed, so a re-leased directive does
  not re-hit Steam on every heartbeat. The throttle state persists and survives a service-worker
  respawn. Cancels are never throttled — a cancel *frees* the partner's quota.

**Watching both trade axes**

- Both Steam axes are watched — per-offer state and account-wide trade history — as account-wide
  batch reads, covering both trade directions.
- **Reports batch.** Changed raw codes go out as one trade-events call, and directive outcomes as one
  trade-actions call at the end of the cycle's create work rather than one call per write. An outcome
  missing from the response counts as unaccepted, so it stays stored for a resend.
- The Steam trade-protection window is reported.
- **Rollback correlation.** A trade-protection reversal is two history records rather than one, and
  the resolved initiator of the reversal travels to the backend instead of being dropped at the wire.
- Present-inventory snapshots on a leased inventory scan, following Steam's paging cursor. A
  truncated enumeration reports itself as incomplete instead of looking like an empty inventory.

**Role awareness**

- A watched deal carries which side of it this account is on, and both writes respect it. The offer
  axis is direction-agnostic; the history axis is not, so the role is what makes history attribution
  correct.

**Idempotency**

- Three independent guards, all persisted across worker respawns: **single-flight per directive id**,
  **per-deal write dedup** (at most one create and one cancel per deal per device, whatever the host
  or a re-lease asks for — a duplicate replays the first result, and this is the only guard that
  catches a *fresh* directive id for a deal already written), and **per-deal status dedup** so an
  unchanged code is never re-reported.

**TLSN proofs**

- **The prover ships inside the package** and is `import()`ed lazily on the first proof, so a build
  that never enables it never loads the ~10 MB module. CI verifies the vendored artifact against its
  published upstream checksums before anything builds — a tampered prover would run multi-party
  computation with access to the device Steam session and a live DMarket token.
- **The notary is off unless the host supplies a proving context, enforced in code rather than by
  convention.** The real prover is selected on one condition — a host proof delegate. Pass none and
  the loop gets a no-op prover: no WASM module loads, no notary socket opens, and the proxy default
  is inert. That is the state of every caller that supplies no prover today.
- Proof routing is driven by the backend's per-deal `proof_required` plus a **fixed decisive set** of
  status transitions, not by a client capability.
- **A freshness re-attestation path.** The backend stamps a deal when its protection hold expires and
  releases the payout only against a proof attested at or after that mark. This is a second,
  independent reason to mint a proof, and it exists precisely when *nothing changed* — so it runs
  above the change detector and above the dedup baseline, and it is answered regardless of role. It
  spends no extra Steam poll: the account-wide history read it rides on is already bounded and
  hourly-sparse once a deal is baselined. A per-deal ledger records the greatest mark a verified
  proof satisfied, alongside a backoff ladder for a refused one.
- **Budgets are sized to the request being proven** rather than paid flat, with a configurable
  margin, and the online-decryption budget is learned from the prover instead of guessed. Record
  count and data caps are exposed as tunables.
- **A wedged prover cannot starve the loop.** Proofs are minted one at a time behind a breaker with
  equal-jitter cooldowns, so a reliably-failing prover neither blocks the heartbeat (and presence
  with it) nor parks healthy deals behind it, and it is not retried on every wake forever. A proof
  the backend already accepted is not re-minted; one it rejected is not re-submitted every tick.
- **Proofs run before the reports they corroborate,** and a report whose proof has not verified is
  withheld rather than sent unbacked.
- A seam for running proofs off the service worker, since the loop itself lives in one.

**Credentials and sessions**

- Two credentials flow through the library and are kept strictly separate: the **device-only Steam
  session** and the **DMarket bearer**.
- **Steam.** `SteamCredentialProvider` composes three ports — device-local secure storage, a scraper
  that re-acquires a fresh session token from an already-logged-in browser session, and a background
  keep-alive for the web session. Freshness keys on the token's own `exp` claim with a configurable
  skew. The vault defaults to the **library-owned** platform vault (extension storage on web,
  Keychain / Android Keystore on native), so a host never handles the plaintext credential. A session
  already past its expiry can be recovered rather than requiring a fresh sign-in.
- **DMarket.** Token rotation is implemented once, in common code, over two thin ports — so a
  platform supplies a token store and gets the whole algorithm: single-flight, a rotation rate limit,
  a persisted refused-token latch, a three-way compare-and-swap against the competing writer, and a
  status policy in which **only** a 401 or a token-less 200 may mean "sign in again". The access
  token's authority is its `exp` claim, not its cookie's, because the web frontend deliberately gives
  both cookies the refresh token's much longer expiry.
- **A host that already refreshes DMarket tokens replaces the provider wholesale.** Two authorities
  rotating one shared credential is strictly worse than either alone, so that seam is a single port
  rather than a set of overrides. Auth attachment is likewise pluggable, letting each platform supply
  the one path that fits it.
- **One blocking state a host renders.** A logged-out session resolves into the single
  highest-priority reason the tracker is blocked, most actionable first — DMarket session missing,
  then Steam session missing, then a Steam account mismatch, then a DMarket connection error, then
  none. A failed Steam scrape on its own stays **signal-only**: it is equally what a rate-limit, a
  5xx or a page change looks like, and must not be shown to the user as "you are signed out". Hosts
  should treat an unrecognised value as blocked rather than as all-clear.
- Steam user profiles — nickname, avatars and account level — behind a reader that batches summaries,
  fetches levels in parallel under a concurrency cap, retries rate limits with jittered backoff, and
  caches per id on a TTL. Authorised, like every Steam read here, by the device session token; no Web
  API key, and nothing leaves the device.

**Scheduling and observability**

- **Cadence is client-owned.** `CadencePolicy` drives the deal-watch poll on caller-chosen poll
  classes clamped to per-surface and per-mode floors (asking a suspended phone to wake every 60s is a
  lie the OS will not honour, so the floor wins). The heartbeat cadence follows the TTL the backend
  returned, clamped to that floor and a safety ceiling. The loop arms the next wake to whichever is
  sooner, and aims slightly *ahead* of the advertised cadence so it does not land after it every
  single period.
- On web the loop **self-drives**: a single named alarm that survives service-worker teardown, re-armed
  each cycle (replace, never stack), with a thrown cycle surfaced rather than silently costing the
  next wake.
- **Push delivery is the host's job.** The library parses a backend push payload and nudges one
  cycle; it owns no push transport, and is poll-only by default.
- **A lifecycle event firehose** as secret-free JSON: heartbeats, cycle completions, Steam read
  failures, directive outcomes, proofs submitted / failed / suppressed, reports deliberately
  deferred, and a Steam account mismatch. Plus the live count of actively-watched trades — a
  `StateFlow` on native, a subscription and a synchronous read on JS.
- Retries use full-jitter exponential backoff, honouring `Retry-After`, applied in-call by the HTTP
  clients and bounded by tunables.

**Distribution and configuration**

- **Kotlin/JS library distribution** consumable as `@dmarket/p2p-tracker-core`: an ES module with
  bundled TypeScript types and a deliberately thin exported facade — start, stop, deliver-push,
  subscribe-to-count, plus lower-level factories for a host that wants to drive cycles itself. All
  Steam wiring is internal; JS only ever holds an opaque handle and never sees the Steam credential.
- An iOS XCFramework and an Android AAR build from the same source, enabled on request.
- **`TrackerConfig`** — one typed, host-suppliable bundle of every operationally tunable or
  third-party-dependent value the library would otherwise hardcode: cadence intervals and floors,
  retry bounds, credential-freshness skews, HTTP timeouts, notary budgets and concurrency, Steam base
  URLs and read endpoints, the fragile scraping patterns, cookie names, and the inventory context id.
  `TrackerConfig.defaults()` reproduces the in-code baseline exactly, so omitting it changes nothing.
  Durations are integer milliseconds to stay JS-friendly across the export boundary.
- **A multi-game seam.** The CS2 app id is never hardcoded; everything Steam encodes per title lives
  behind `GameAdapter`, and the shipped registry enables CS2 only. Adding a title is registering an
  adapter and flipping the enabled set — a config change, never an engine edit.
- **Strongly-typed ids throughout** — deal, Steam account, offer, trade, asset, directive and device
  — never bare strings. The deal id is the canonical tracking key.
- A coverage gate of ≥70% on `:domain` (currently ~90%+), with every domain suite running on **both**
  JVM and JS Node from the same Kotlin source.
- A dev-only conformance harness carrying one callable probe per report and write request, so a
  backend can be verified against the real client and the real deserializer. It is never published,
  nothing depends on it, and its diagnostics redact secrets by default.

### Security

- **The Steam session token is device-only and is never transmitted to DMarket.** It is reachable
  only through the Steam-facing ports, and **no marketplace method accepts it**, so the boundary
  cannot be crossed by accident. This is the central invariant, and the reason the clients are open
  source: anyone can verify it.
- **Five hard rules, treated as build-blocking in review:** no auto-click of Steam's web Send button,
  no Steam Guard / Mobile Authenticator code generation, no reading Steam's `identity_secret` or
  `shared_secret`, no POSTs to `mobileconf` endpoints, and no annotation of non-DMarket trade offers.
- **Request URLs and response bodies never reach a string that leaves the core.** Non-2xx HTTP
  failures are re-minted as status, method and a redacted URL — never a body, and with no retained
  cause or response object; a response body is opt-in per request, always scrubbed and capped. The
  serialization library's debug info, which appends the offending input verbatim to a decoding error,
  is forced off for every `Json` instance. Credential-bearing types redact in `toString()` while
  serializing unchanged. Failure messages that cross a boundary go through a scrub-and-cap helper,
  which also covers throwables the core does not own. The redactor matches tokens **by shape** as well
  as by key name, so a token echoed with no recognisable key in front of it no longer passes through.
- **Steam endpoint hosts are compiled in.** The four base URLs are validated against a fixed Steam
  host set on construction *and* on copy, so paths and query-parameter names stay tunable while the
  hosts do not — the device-only Steam token travels on one of them as a query parameter, and an
  off-Steam base now throws instead of being used. The session-transfer fallback target is
  allow-listed too, and nothing is POSTed if no candidate passes.
- **Both Steam writes are bound to the browser session's own account.** Reads and writes authenticate
  differently — reads pass the session token, writes POST with the browser's cookie session — so
  every write site now verifies the cookie's account immediately before writing, catching a switch
  that happened after the credential was acquired rather than a cycle later. Both identity axes fail
  **open**, so a missing backend field or a cookie hiccup never blocks a legitimate write, and a
  refused write reports failure so the backend releases its lease. The emitted event names only the
  account we hold a token for, never whoever else is signed into the browser.
- **The DMarket refresh token goes to DMarket's own refresh endpoint and nowhere else** — the resolved
  endpoint is allow-listed to the API base or site origin before the request is built, and both
  tokens, the request body and the response are in the redactor's named-secret set. Steam's durable
  refresh cookie is never read.
- No plaintext in-memory credential vault is exported from the JS API.
- Diagnostics redact by default, printing a token's length, decoded claims and a fingerprint rather
  than the token — the claims are what actually distinguish "wrong scope", "expired" and "transport
  problem", so redaction costs no diagnostic power.

[Unreleased]: https://github.com/dmarket/p2p-tracker-core/compare/v2.0.1-beta...HEAD
[2.0.1-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v2.0.0-beta...v2.0.1-beta
[2.0.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.6.1-beta...v2.0.0-beta
[1.6.1-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.6.0-beta...v1.6.1-beta
[1.6.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.5.0-beta...v1.6.0-beta
[1.5.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.4.0-beta...v1.5.0-beta
[1.4.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.3.0-beta...v1.4.0-beta
[1.3.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.2.0-beta...v1.3.0-beta
[1.2.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.1.0-beta...v1.2.0-beta
[1.1.0-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.0.3-beta...v1.1.0-beta
[1.0.3-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.0.2-beta...v1.0.3-beta
[1.0.2-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.0.1-beta...v1.0.2-beta
[1.0.1-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v1.0.0-beta.1...v1.0.1-beta
[1.0.0-beta.1]: https://github.com/dmarket/p2p-tracker-core/releases/tag/v1.0.0-beta.1
