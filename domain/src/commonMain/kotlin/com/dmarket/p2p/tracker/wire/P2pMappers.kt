package com.dmarket.p2p.tracker.wire

import com.dmarket.p2p.tracker.model.AccountId
import com.dmarket.p2p.tracker.model.AssetId
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DeviceId
import com.dmarket.p2p.tracker.model.DirectiveId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TradeId
import com.dmarket.p2p.tracker.model.TransactionId
import com.dmarket.p2p.tracker.model.WakeOutcome
import com.dmarket.p2p.tracker.model.marketplace.CounterpartyBadges
import com.dmarket.p2p.tracker.model.marketplace.Deal
import com.dmarket.p2p.tracker.model.marketplace.DealActionResult
import com.dmarket.p2p.tracker.model.marketplace.DealCounterparty
import com.dmarket.p2p.tracker.model.marketplace.DealRole
import com.dmarket.p2p.tracker.model.marketplace.DeviceRegistration
import com.dmarket.p2p.tracker.model.marketplace.Directive
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAck
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAction
import com.dmarket.p2p.tracker.model.marketplace.DirectiveOutcome
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatRequest
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatResponse
import com.dmarket.p2p.tracker.model.marketplace.InventoryAck
import com.dmarket.p2p.tracker.model.marketplace.InventoryReport
import com.dmarket.p2p.tracker.model.marketplace.Money
import com.dmarket.p2p.tracker.model.marketplace.P2PDealState
import com.dmarket.p2p.tracker.model.marketplace.ProofResult
import com.dmarket.p2p.tracker.model.marketplace.ProofSite
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.model.marketplace.TrackedDeal
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusReport
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusResult
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusSource
import com.dmarket.p2p.tracker.model.marketplace.WatchTarget
import com.dmarket.p2p.tracker.port.marketplace.DealRefresh
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Domain ⇄ wire conversions for the golden C1 contract. Kept separate from the DTOs so the JSON
 * contract is auditable at a glance. Timestamps are RFC3339 strings (`Instant.parse`/`toString`),
 * `Money.amount` is cents-as-string, `proof_payload` is opaque base64, and `account_id` is never sent.
 */

// ---- heartbeat ---------------------------------------------------------------------------------

fun HeartbeatRequest.toDto(): HeartbeatRequestDto = HeartbeatRequestDto(
    clientVersion = clientVersion,
    platform = platform,
    foreground = foreground,
    steamId = steamId.value,
    deviceId = deviceId.value,
    trackerState = steamSession?.let {
        TrackerStateDto(
            steamSession = "STEAM_SESSION_STATE_${it.name}",
            network = network?.let { type -> "NETWORK_TYPE_${type.name}" },
            backgroundProveAllowed = backgroundProveAllowed,
        )
    },
    wakeId = wakeId,
)

fun DeviceRegistration.toDto(): RegisterDeviceRequestDto = RegisterDeviceRequestDto(
    platform = platform,
    pushProvider = pushProvider.wireName,
    pushTokenType = pushTokenType,
    pushToken = pushToken,
    clientVersion = clientVersion,
    capabilities = capabilities,
    apnsEnvironment = apns?.environment,
    apnsTopic = apns?.topic,
)

fun WakeOutcome.toAckDto(deviceId: DeviceId, wakeId: String): WakeAckRequestDto =
    WakeAckRequestDto(wakeId = wakeId, deviceId = deviceId.value, outcome = kind.wireName, cause = cause?.wireName)

fun TrackedDealDto.toDomain(): TrackedDeal = TrackedDeal(
    dealId = DealId(dealId),
    steamOfferId = steamOfferId?.takeIf { it.isNotBlank() }?.let(::OfferId),
    watch = watch.map(WatchTarget::fromWire).toSet(),
    proofRequired = proofRequired,
    role = DealRole.fromWire(role),
    lastOfferCode = lastOfferCode,
    steamTradeId = steamTradeId?.takeIf { it.isNotBlank() }?.let(::TradeId),
    proveAfter = proveAfter.toFreshnessMark(),
    proofSites = proofSites.orEmpty().map(ProofSite::fromWire).toSet(),
    // Fail-open like a freshness mark: a malformed or zero deadline is no deadline, never a failed heartbeat.
    deadline = deadlineTime.toFreshnessMark(),
    assetId = assetId?.takeIf { it.isNotBlank() }?.let(::AssetId),
    transactionId = transactionId?.takeIf { it.isNotBlank() }?.let(::TransactionId),
)

/**
 * The backend's freshness mark, or `null` for "no demand" — which is what every malformed shape degrades to.
 * Three guards, and each one is a live hazard rather than defensive habit:
 *
 *  - **blank.** The one guard here that is precaution rather than a known shape: protojson omits an unset
 *    `Timestamp` rather than spelling it `""`, so this is the gateway's hand-written REST projection being
 *    covered, not protojson. (For the sibling `steam_trade_id` the same guard is *mandatory* — that one is a
 *    proto3 **string**, which protojson does render as `""`, and `TradeId`'s `init require` throws on it.)
 *  - **unparseable.** `runCatching`, deliberately NOT the bare `Instant::parse` used for
 *    [HeartbeatResponseDto.serverTime] below. A throw here does not lose one deal: it aborts the whole
 *    [HeartbeatResponseDto.toDomain], surfaces in the loop's final `catch (_: Throwable)` as a status-less
 *    heartbeat failure, counts toward `SERVER_ERROR_THRESHOLD`, and shows the user "we lost connection with
 *    DMarket" on a healthy connection — with no tracking list, and with the next-heartbeat schedule never
 *    advanced, so every wake re-fails on the same body. Fail-open is the only safe direction: a dropped mark
 *    costs one delayed payout that the backend re-demands on its next heartbeat.
 *  - **the epoch.** A zero `google.protobuf.Timestamp` parses perfectly and reads as a mark every deal on
 *    the account is behind — i.e. one full MPC session per tracked deal per cycle, across the install base.
 *    An absent demand must be an absent field, never a zero instant.
 *
 * Truncated to whole milliseconds, so the in-memory value and the persisted one are the same value by
 * construction rather than by convention: every `Instant` this client stores round-trips through epoch
 * millis, and a nanosecond-precision mark read back from storage is strictly less than the same mark
 * re-parsed from the next heartbeat — which would defeat the monotone latch and re-prove forever. Flooring
 * puts the client's copy at most 1 ms early, which is harmless: the client never compares attestation times,
 * the mark is only its own latch key.
 */
private fun String?.toFreshnessMark(): Instant? {
    val text = this?.takeIf { it.isNotBlank() } ?: return null
    val millis = runCatching { Instant.parse(text) }.getOrNull()?.toEpochMilliseconds() ?: return null
    return if (millis > 0) Instant.fromEpochMilliseconds(millis) else null
}

fun DirectiveDto.toDomain(): Directive = Directive(
    directiveId = DirectiveId(directiveId),
    action = DirectiveAction.fromWire(action),
    dealId = dealId?.takeIf { it.isNotBlank() }?.let(::DealId),
    partnerSteamId = partnerSteamId?.takeIf { it.isNotBlank() }?.let(::SteamId),
    assetIds = assetIds.map(::AssetId),
    tradeToken = tradeToken,
    contextId = contextId,
    steamOfferId = steamOfferId?.takeIf { it.isNotBlank() }?.let(::OfferId),
    // Kept rather than discarded once [DirectiveAction.fromWire] has collapsed it: an action this build
    // does not know is reported back, and the report has to name what the backend asked for.
    rawAction = action.takeIf { it.isNotBlank() },
    deadline = deadlineTime.toFreshnessMark(),
    leaseTtl = leaseDuration?.let(::protoDurationOrNull)?.takeIf { it.isPositive() },
)

fun HeartbeatResponseDto.toDomain(): HeartbeatResponse = HeartbeatResponse(
    activeTracking = activeTracking.map { it.toDomain() },
    directives = directives.map { it.toDomain() },
    serverTime = serverTime?.takeIf { it.isNotBlank() }?.let(Instant::parse),
    ttlSeconds = ttlSeconds,
    linkedSteamId = linkedSteamId?.takeIf { it.isNotBlank() }?.let(::SteamId),
    updateRequired = updateRequired,
    // Fail-open like a freshness mark: a malformed or zero time is no schedule, never a failed heartbeat.
    updateDueTime = updateDueTime.toFreshnessMark(),
)

// ---- trade-events (ReportTradeStatus) ----------------------------------------------------------

fun TradeStatusReport.toDto(): TradeStatusReportDto = TradeStatusReportDto(
    dealId = dealId.value,
    source = source.wireName,
    steamStatusCode = steamStatusCode,
    clientTime = clientTime.toString(),
    reversalInitiatorSteamId = reversalInitiatorSteamId?.value,
    settlementTime = settlementTime?.toString(),
)

fun List<TradeStatusReport>.toRequestDto(): ReportTradeStatusRequestDto = ReportTradeStatusRequestDto(reports = map { it.toDto() })

fun TradeStatusResultDto.toDomain(): TradeStatusResult = TradeStatusResult(
    dealId = DealId(dealId),
    accepted = accepted,
    reason = reason,
    // Tolerant like `DealRole.fromWire` / `WatchTarget.fromWire`, and for the same reason: this field is not
    // in the frozen contract, and the live gateway serialises with protojson — which renders an enum as its
    // proto name (`HISTORY`, or `TRADE_STATUS_SOURCE_HISTORY`), not the lowercase wire spelling. Matching
    // case-insensitively on the last `_`-separated segment reads all three alike. An unrecognised value maps
    // to `null` ("no opinion"), which downgrades this result to deal-level matching rather than mis-matching.
    source = source?.lowercase()?.substringAfterLast('_')?.let { token ->
        TradeStatusSource.entries.firstOrNull { it.wireName == token }
    },
)

fun ReportTradeStatusResponseDto.toDomain(): List<TradeStatusResult> = results.map { it.toDomain() }

// ---- notary (SubmitProof) ----------------------------------------------------------------------

fun ProofSubmission.toDto(): SubmitProofRequestDto = SubmitProofRequestDto(dealId = dealId.value, proofPayload = proofPayload)

fun SubmitProofResponseDto.toDomain(): ProofResult = ProofResult(dealId = DealId(dealId), verified = verified, reason = reason)

// ---- trade-actions (ReportDirective) -----------------------------------------------------------

fun DirectiveOutcome.toDto(): ReportDirectiveRequestDto = ReportDirectiveRequestDto(
    directiveId = directiveId.value,
    dealId = dealId?.value,
    // The backend's own token wins over ours. They are the same string for every action this build
    // knows; they differ exactly when the action does not parse, which is the case this field exists
    // for — echoing our `"unknown"` placeholder there would name nothing the backend leased.
    action = rawAction ?: action.wireName,
    status = status.wireName,
    steamOfferId = steamOfferId?.value,
    error = error,
)

fun ReportDirectiveResponseDto.toDomain(): DirectiveAck =
    DirectiveAck(directiveId = DirectiveId(directiveId), accepted = accepted, reason = reason)

fun List<DirectiveOutcome>.toRequestDto(): ReportDirectivesRequestDto = ReportDirectivesRequestDto(reports = map { it.toDto() })

fun ReportDirectivesResponseDto.toDomain(): List<DirectiveAck> = results.map { it.toDomain() }

// ---- inventory (ReportInventory) ---------------------------------------------------------------

fun InventoryReport.toDto(): ReportInventoryRequestDto = ReportInventoryRequestDto(
    directiveId = directiveId.value,
    steamId = steamId.value,
    deviceId = deviceId.value,
    scanComplete = scanComplete,
    presentAssetIds = presentAssetIds.map { it.value },
    contextId = contextId,
)

fun ReportInventoryResponseDto.toDomain(): InventoryAck = InventoryAck(
    cancelledOfferIds = cancelledOfferIds.map(::OfferId),
    accepted = accepted,
    reason = reason,
)

// ---- deals (C2 reads) --------------------------------------------------------------------------

fun MoneyDto.toDomain(): Money = Money(currencyCode = currency, amountCents = amount.toLong())

fun Money.toDto(): MoneyDto = MoneyDto(currency = currencyCode, amount = amountCents.toString())

/** Unknown states degrade to [P2PDealState.UNKNOWN], never crash. */
fun DealDto.toDomain(): Deal = Deal(
    dealId = DealId(dealId),
    state = P2PDealState.fromWire(state),
    buyerAccountId = AccountId(buyerAccountId),
    sellerAccountId = AccountId(sellerAccountId),
    offerId = OfferId(offerId),
    assetId = AssetId(assetId),
    price = price.toDomain(),
    steamOfferId = steamOfferId?.takeIf { it.isNotBlank() }?.let(::OfferId),
    reasonCode = reasonCode,
    // Prefer the current spelling, fall back to the one the deal detail served before it was aligned onto
    // the proto field. Reading only one of the two blanks the buyer's accept link on one side of the deploy.
    trustedAcceptUri = (trustedAcceptUri ?: trustedAcceptUrlLegacy)?.takeIf { it.isNotBlank() },
    createdAt = Instant.parse(createTime),
    updatedAt = Instant.parse(updateTime),
    cancellable = cancellable,
    nextAction = nextAction?.takeIf { it.isNotBlank() },
    createOffer = createOffer?.toDirective(DealId(dealId)),
    cancelFee = cancelFee?.toDomain(),
    // A bad optional field costs itself, not the whole deal read.
    cancelFeeEndTime = cancelFeeEndTime?.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() },
    // A counterparty without an account id still names the other party; one with nothing to show is dropped.
    counterparty = counterparty?.let { c ->
        val accountId = c.accountId?.takeIf { it.isNotBlank() }?.let(::AccountId)
        val steamId = c.steamId?.takeIf { it.isNotBlank() }?.let(::SteamId)
        if (accountId == null && steamId == null && c.name.isNullOrBlank()) return@let null
        DealCounterparty(
            accountId = accountId,
            steamId = steamId,
            name = c.name,
            avatar = c.avatar,
            badges = c.badges?.let { CounterpartyBadges(it.steamLevel, it.tradingStatus, it.profilePrivate, it.validTradeUrl) },
        )
    },
    needsStatusUpdate = needsStatusUpdate,
)

/** [DealActionResponseDto.createOffer] as the `create_offer` [Directive] for [dealId]; `null` for a blank directive id. */
fun CreateOfferDto.toDirective(dealId: DealId): Directive? = directiveId.takeIf { it.isNotBlank() }?.let {
    DirectiveDto(
        directiveId = it,
        dealId = dealId.value,
        action = DirectiveAction.CREATE_OFFER.wireName,
        partnerSteamId = partnerSteamId,
        assetIds = assetIds,
        tradeToken = tradeToken,
        contextId = contextId,
        leaseDuration = leaseDuration,
    ).toDomain()
}

fun DealActionResponseDto.toDomain(dealId: DealId): DealActionResult = DealActionResult(
    state = P2PDealState.fromWire(state),
    applied = applied,
    reasonCode = reasonCode,
    createOffer = createOffer?.toDirective(dealId),
)

/** An unreadable `nextAllowedAt` reads as no known wait, as an absent one does: the app may ask again. */
fun DealRefreshResponseDto.toDomain(): DealRefresh = DealRefresh(
    tracked = trackedDeal != null,
    nextAllowedAt = nextAllowedAt?.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() },
)

/** The JSON form of `google.protobuf.Duration` (`"120s"`, `"-1.5s"`, up to 9 fraction digits); `null` when malformed. */
internal fun protoDurationOrNull(text: String): Duration? {
    val match = PROTO_DURATION.matchEntire(text) ?: return null
    val (sign, whole, fraction) = match.destructured
    val seconds = whole.toLongOrNull() ?: return null
    val duration = seconds.seconds + fraction.padEnd(9, '0').toLong().nanoseconds
    return if (sign == "-") -duration else duration
}

private val PROTO_DURATION = Regex("""(-?)(\d+)(?:\.(\d{1,9}))?s""")
