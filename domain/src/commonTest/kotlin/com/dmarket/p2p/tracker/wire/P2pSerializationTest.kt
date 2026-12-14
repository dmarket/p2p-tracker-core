package com.dmarket.p2p.tracker.wire

import com.dmarket.p2p.tracker.engine.DealRoleBinding
import com.dmarket.p2p.tracker.model.AccountId
import com.dmarket.p2p.tracker.model.AssetId
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.DeviceId
import com.dmarket.p2p.tracker.model.DirectiveId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.TradeId
import com.dmarket.p2p.tracker.model.TransactionId
import com.dmarket.p2p.tracker.model.marketplace.DealCounterparty
import com.dmarket.p2p.tracker.model.marketplace.DealRole
import com.dmarket.p2p.tracker.model.marketplace.DirectiveAction
import com.dmarket.p2p.tracker.model.marketplace.DirectiveOutcome
import com.dmarket.p2p.tracker.model.marketplace.DirectiveStatus
import com.dmarket.p2p.tracker.model.marketplace.HeartbeatRequest
import com.dmarket.p2p.tracker.model.marketplace.Money
import com.dmarket.p2p.tracker.model.marketplace.NetworkType
import com.dmarket.p2p.tracker.model.marketplace.P2PDealState
import com.dmarket.p2p.tracker.model.marketplace.ProofSite
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusReport
import com.dmarket.p2p.tracker.model.marketplace.TradeStatusSource
import com.dmarket.p2p.tracker.port.marketplace.DealRefresh
import com.dmarket.p2p.tracker.port.steam.SteamWebSessionState
import com.dmarket.p2p.tracker.support.deal
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class P2pSerializationTest {
    private inline fun <reified T> roundTrip(dto: T): T = TrackerJson.decodeFromString(TrackerJson.encodeToString(dto))

    // ---- heartbeat -------------------------------------------------------------------------

    @Test
    fun heartbeat_request_round_trips() {
        val dto = HeartbeatRequestDto(
            clientVersion = "0.3.0",
            platform = "web_chrome",
            foreground = true,
            steamId = "76561198000000001",
            deviceId = "device-abc-123",
        )
        assertEquals(dto, roundTrip(dto))
    }

    @Test
    fun heartbeat_request_carries_the_steam_session_only_when_set() {
        val request = HeartbeatRequest(
            clientVersion = "1.0.0",
            platform = "android_native",
            foreground = false,
            steamId = SteamId("76561198000000001"),
            deviceId = DeviceId("device-abc-123"),
        )

        val web = TrackerJson.encodeToString(request.toDto())
        assertFalse("trackerState" in web, web)
        assertFalse("steamSession" in web, web)

        SteamWebSessionState.entries.forEach { state ->
            val mobile = TrackerJson.parseToJsonElement(TrackerJson.encodeToString(request.copy(steamSession = state).toDto()))
            val session = mobile.jsonObject.getValue("trackerState").jsonObject.getValue("steamSession").jsonPrimitive.content
            assertEquals("STEAM_SESSION_STATE_${state.name}", session)
            assertFalse("steamSession" in mobile.jsonObject, "not at the top level: $mobile")
        }
        assertEquals(4, SteamWebSessionState.entries.size)
    }

    @Test
    fun a_wake_heartbeat_carries_its_wake_id_and_the_device_state_beside_the_session() {
        val request = HeartbeatRequest(
            clientVersion = "1.0.0",
            platform = "android",
            foreground = false,
            steamId = SteamId("76561198000000001"),
            deviceId = DeviceId("device-abc-123"),
            steamSession = SteamWebSessionState.ALIVE,
            network = NetworkType.WIFI,
            backgroundProveAllowed = false,
            wakeId = "w-1",
        )
        val json = TrackerJson.parseToJsonElement(TrackerJson.encodeToString(request.toDto())).jsonObject
        assertEquals("w-1", json.getValue("wakeId").jsonPrimitive.content)
        val state = json.getValue("trackerState").jsonObject
        assertEquals("NETWORK_TYPE_WIFI", state.getValue("network").jsonPrimitive.content)
        assertEquals("false", state.getValue("backgroundProveAllowed").jsonPrimitive.content)

        // No Steam session (web, headless): no trackerState at all, whatever else is set.
        val web = TrackerJson.encodeToString(request.copy(steamSession = null, wakeId = null).toDto())
        assertFalse("trackerState" in web || "wakeId" in web, web)
    }

    @Test
    fun heartbeat_response_decodes() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","proofRequired":true,"watch":["GetTradeOffer"]}
              ],
              "directives": [
                {"directiveId":"dir-1","action":"create_offer","dealId":"d1",
                 "partnerSteamId":"76561198000000002","assetIds":["a1"],"tradeToken":"tok","contextId":2}
              ],
              "ttlSeconds": 120
            }
        """.trimIndent()
        val dto = TrackerJson.decodeFromString<HeartbeatResponseDto>(json)
        val domain = dto.toDomain()
        assertEquals(120, domain.ttlSeconds)
        assertEquals(1, domain.activeTracking.size)
        assertEquals(DealId("d1"), domain.activeTracking[0].dealId)
        assertEquals(true, domain.activeTracking[0].proofRequired)
        assertEquals(null, domain.activeTracking[0].lastOfferCode, "absent means the backend has nothing to seed")
        assertEquals(1, domain.directives.size)
        assertEquals(DealId("d1"), domain.directives[0].dealId)
    }

    @Test
    fun heartbeat_response_carries_the_backends_last_settled_offer_code() {
        // Ahead of the frozen contract, like `role` was — so both shapes must decode: an entry that carries it
        // seeds the dedup baseline, an entry that omits it keeps today's behaviour. Getting the absent case
        // wrong in the other direction (a default code rather than null) would suppress reports the backend
        // still needs. See `BaselineSeed`.
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","proofRequired":true,"watch":["GetTradeOffer"],"lastOfferCode":6},
                {"dealId":"d2","proofRequired":true,"watch":["GetTradeOffer"]}
              ],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

        assertEquals(6, domain.activeTracking[0].lastOfferCode)
        assertEquals(null, domain.activeTracking[1].lastOfferCode)
    }

    @Test
    fun an_explicit_null_last_offer_code_decodes_like_an_absent_one() {
        // Both shapes reach us from a proto3 backend depending on how it serialises an unset optional, and
        // they have to mean the same thing: nothing to seed.
        val json = """
            {"activeTracking":[{"dealId":"d1","watch":["GetTradeOffer"],"lastOfferCode":null}],"ttlSeconds":92}
        """.trimIndent()

        assertEquals(null, TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking[0].lastOfferCode)
    }

    // ---- DMA-280: the freshness mark ------------------------------------------------------------

    @Test
    fun heartbeat_response_carries_the_freshness_mark_and_the_trade_it_names() {
        // Ahead of the frozen contract, like `role` and `lastOfferCode`. Both halves have to arrive: a mark
        // that says WHEN but not WHICH trade leaves the client nothing to read, since the history axis's
        // proven read addresses one trade by id.
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","watch":["GetTradeStatus"],"proofRequired":true,
                 "steamTradeId":"744935517744884653","proveAfter":"2026-09-02T10:15:30Z"},
                {"dealId":"d2","watch":["GetTradeStatus"],"proofRequired":true}
              ],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val tracking = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking

        assertEquals(TradeId("744935517744884653"), tracking[0].steamTradeId)
        assertEquals(Instant.parse("2026-09-02T10:15:30Z"), tracking[0].proveAfter)
        assertNull(tracking[1].steamTradeId, "absent means the backend has nothing to re-attest yet")
        assertNull(tracking[1].proveAfter, "absent means no demand — today's behaviour")
    }

    @Test
    fun an_explicit_null_freshness_mark_decodes_like_an_absent_one() {
        // Both shapes reach us from a proto3 backend depending on how it serialises an unset optional.
        val json = """
            {"activeTracking":[{"dealId":"d1","steamTradeId":null,"proveAfter":null}],"ttlSeconds":92}
        """.trimIndent()
        val deal = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking[0]

        assertNull(deal.steamTradeId)
        assertNull(deal.proveAfter)
    }

    @Test
    fun tracked_deal_round_trips_with_its_freshness_mark() {
        val dto = TrackedDealDto(
            dealId = "d1",
            watch = listOf("GetTradeStatus"),
            steamTradeId = "744935517744884653",
            proveAfter = "2026-09-02T10:15:30Z",
        )
        assertEquals(dto, roundTrip(dto))
    }

    // ---- proof sites ----------------------------------------------------------------------------

    @Test
    fun heartbeat_response_carries_the_minimum_version_signals() {
        val json = """{"ttlSeconds":100,"updateRequired":true,"updateDueTime":"2026-11-01T00:00:00Z"}"""
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()
        assertEquals(true, domain.updateRequired)
        assertEquals(Instant.parse("2026-11-01T00:00:00Z"), domain.updateDueTime)

        val older = TrackerJson.decodeFromString<HeartbeatResponseDto>("""{"ttlSeconds":100}""").toDomain()
        assertEquals(false, older.updateRequired, "absent from an older gateway")
        assertEquals(null, older.updateDueTime)
        for (bad in listOf("", "soon", "1970-01-01T00:00:00Z")) {
            val dto = TrackerJson.decodeFromString<HeartbeatResponseDto>("""{"ttlSeconds":100,"updateDueTime":"$bad"}""")
            assertEquals(null, dto.toDomain().updateDueTime, "a malformed time is no schedule, not a failed heartbeat: $bad")
        }
    }

    @Test
    fun heartbeat_response_carries_the_enforced_proof_sites() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","proofRequired":true,"proofSites":["offer_accepted","trade_reversed"]},
                {"dealId":"d2","proofRequired":true},
                {"dealId":"d3","proofRequired":true,"proofSites":null},
                {"dealId":"d4","proofRequired":true,"proofSites":["offer_accepted","offer_relisted"]}
              ],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val tracking = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking

        assertEquals(setOf(ProofSite.OFFER_ACCEPTED, ProofSite.TRADE_REVERSED), tracking[0].proofSites)
        assertEquals(emptySet(), tracking[1].proofSites, "absent means the backend predates the field")
        // A nil slice from a hand-written projection: a non-null DTO field would throw here and take the whole
        // heartbeat with it.
        assertEquals(emptySet(), tracking[2].proofSites, "an explicit null decodes like an absent list")
        assertEquals(setOf(ProofSite.OFFER_ACCEPTED, ProofSite.UNKNOWN), tracking[3].proofSites, "kept, not dropped")
    }

    @Test
    fun tracked_deal_round_trips_with_its_proof_sites() {
        val dto = TrackedDealDto(dealId = "d1", proofRequired = true, proofSites = listOf("offer_confirmed", "trade_reversed"))
        assertEquals(dto, roundTrip(dto))
    }

    // ---- deadlines ------------------------------------------------------------------------------

    @Test
    fun heartbeat_response_carries_the_phase_and_create_deadlines() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","proofRequired":true,"deadlineTime":"2026-10-16T14:00:00Z"},
                {"dealId":"d2","proofRequired":true}
              ],
              "directives": [
                {"directiveId":"dir-1","action":"create_offer","dealId":"d3","deadlineTime":"2026-10-16T15:00:00Z"},
                {"directiveId":"dir-2","action":"cancel_offer","dealId":"d1","steamOfferId":"8000000001"}
              ],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

        assertEquals(Instant.parse("2026-10-16T14:00:00Z"), domain.activeTracking[0].deadline)
        assertNull(domain.activeTracking[1].deadline, "absent on a frozen deal, and from an older backend")
        assertEquals(Instant.parse("2026-10-16T15:00:00Z"), domain.directives[0].deadline)
        assertNull(domain.directives[1].deadline, "a cancel carries none")
    }

    /** Like a freshness mark: a deadline that cannot be read costs its own field, never the heartbeat. */
    @Test
    fun a_malformed_deadline_is_no_deadline_and_the_heartbeat_still_decodes() {
        for (bad in listOf("\"\"", "\"soon\"", "\"1970-01-01T00:00:00Z\"", "\"0001-01-01T00:00:00Z\"", "null")) {
            val json = """
                {
                  "activeTracking": [{"dealId":"d1","deadlineTime":$bad}],
                  "directives": [{"directiveId":"dir-1","action":"create_offer","dealId":"d2","deadlineTime":$bad}],
                  "ttlSeconds": 92
                }
            """.trimIndent()
            val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

            assertNull(domain.activeTracking.single().deadline, bad)
            assertNull(domain.directives.single().deadline, bad)
            assertEquals(92, domain.ttlSeconds, bad)
        }
    }

    @Test
    fun tracked_deal_and_directive_round_trip_with_their_deadlines() {
        val deal = TrackedDealDto(dealId = "d1", proofRequired = true, deadlineTime = "2026-10-16T14:00:00Z")
        assertEquals(deal, roundTrip(deal))
        val directive = DirectiveDto(directiveId = "dir-1", action = "create_offer", dealId = "d1", deadlineTime = "2026-10-16T14:00:00Z")
        assertEquals(directive, roundTrip(directive))
    }

    // ---- lease duration (contract 27427d2 §5.2) ----------------------------------------------------

    @Test
    fun a_directive_carries_its_lease_duration_and_anything_but_a_positive_one_is_none() {
        val json = """
            {
              "directives": [
                {"directiveId":"dir-1","action":"create_offer","leaseDuration":"300s","leaseExpiresTime":"2026-11-13T12:00:00Z"},
                {"directiveId":"dir-2","action":"cancel_offer"},
                {"directiveId":"dir-3","action":"cancel_offer","leaseDuration":"0s"},
                {"directiveId":"dir-4","action":"cancel_offer","leaseDuration":"-5s"},
                {"directiveId":"dir-5","action":"cancel_offer","leaseDuration":null},
                {"directiveId":"dir-6","action":"cancel_offer","leaseDuration":"1.5s"},
                {"directiveId":"dir-7","action":"cancel_offer","leaseDuration":"0.000000001s"},
                {"directiveId":"dir-8","action":"cancel_offer","leaseDuration":"120"},
                {"directiveId":"dir-9","action":"cancel_offer","leaseDuration":"2m"}
              ]
            }
        """.trimIndent()
        val leases = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().directives.map { it.leaseTtl }

        assertEquals(listOf(300.seconds, null, null, null, null, 1500.milliseconds, 1.nanoseconds, null, null), leases)
    }

    @Test
    fun a_create_trade_directive_carries_its_lease_duration() {
        val json = """{"state":"COMMITTED","createOffer":{"directiveId":"dir-9","leaseDuration":"120s"}}"""
        val result = TrackerJson.decodeFromString<DealActionResponseDto>(json).toDomain(DealId("d1"))

        assertEquals(120.seconds, result.createOffer?.leaseTtl)
    }

    @Test
    fun a_refresh_answer_reads_whether_the_watch_entry_came_and_the_next_allowed_time() {
        fun read(json: String) = TrackerJson.decodeFromString<DealRefreshResponseDto>(json).toDomain()

        assertEquals(
            DealRefresh(tracked = true, nextAllowedAt = Instant.parse("2026-11-24T10:10:00Z")),
            read("""{"nextAllowedAt":"2026-11-24T10:10:00Z","trackedDeal":{"dealId":"d1","proofSites":["release"]}}"""),
        )
        assertEquals(DealRefresh(tracked = true), read("""{"trackedDeal":{"dealId":"d1"}}"""), "no wait known")
        assertEquals(DealRefresh(tracked = false), read("""{"trackedDeal":null}"""), "nothing to prove")
        assertEquals(DealRefresh(tracked = false), read("{}"), "absent like null")
        assertEquals(DealRefresh(tracked = true), read("""{"nextAllowedAt":"soon","trackedDeal":{}}"""), "unreadable time")
    }

    // ---- asset id -------------------------------------------------------------------------------

    @Test
    fun heartbeat_response_carries_the_deals_asset_id() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","assetId":"302028390:1989275999:44977997680:730"},
                {"dealId":"d2"},
                {"dealId":"d3","assetId":""},
                {"dealId":"d4","assetId":null}
              ],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

        assertEquals(AssetId("302028390:1989275999:44977997680:730"), domain.activeTracking[0].assetId)
        assertNull(domain.activeTracking[1].assetId, "absent from a backend that predates the field")
        // `AssetId` throws on a blank: unmapped, this one entry would take the whole heartbeat down.
        assertNull(domain.activeTracking[2].assetId, "an unset proto3 string is no asset, not a thrown decode")
        assertNull(domain.activeTracking[3].assetId)
        assertEquals(92, domain.ttlSeconds)
    }

    @Test
    fun heartbeat_response_carries_the_deals_transaction_id() {
        val json = """
            {"activeTracking": [{"dealId":"d1","transactionId":"tx-1"}, {"dealId":"d2"}, {"dealId":"d3","transactionId":""}]}
        """.trimIndent()
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

        assertEquals(TransactionId("tx-1"), domain.activeTracking[0].transactionId)
        assertNull(domain.activeTracking[1].transactionId, "absent from a backend that does not send it")
        assertNull(domain.activeTracking[2].transactionId, "an unset proto3 string names no record")
    }

    @Test
    fun tracked_deal_round_trips_with_its_asset_id() {
        val dto = TrackedDealDto(dealId = "d1", assetId = "302028390:1989275999:44977997680:730")
        assertEquals(dto, roundTrip(dto))
    }

    /**
     * protojson renders an unset proto3 **string** as `""`, and `TradeId`'s own `init require` throws on a
     * blank. Inside `toDomain()` that throw is not scoped to one deal: it aborts the whole heartbeat decode.
     * Drop the `takeIf { it.isNotBlank() }` in the mapper and this test fails with
     * `IllegalArgumentException`, which is what makes it a regression test rather than a shape assertion.
     */
    @Test
    fun a_blank_trade_id_decodes_as_no_trade_rather_than_throwing() {
        val json = """{"activeTracking":[{"dealId":"d1","steamTradeId":""}],"ttlSeconds":92}"""

        assertNull(TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking[0].steamTradeId)
    }

    /**
     * The one that costs the whole install base. A malformed `proveAfter` must degrade to "no demand for
     * this one deal" — with a bare `Instant.parse` it throws out of `HeartbeatResponseDto.toDomain()`, the
     * loop's final `catch (_: Throwable)` counts it as a status-less heartbeat failure, and after
     * `SERVER_ERROR_THRESHOLD` cycles the user is shown "we lost connection with DMarket" on a healthy
     * connection — with no tracking list at all, and with the next-heartbeat schedule never advanced, so
     * every wake re-fails on the same body.
     *
     * Hence the assertions on `ttlSeconds` and the sibling entry: the point is not that the mark is null,
     * it is that everything ELSE in the heartbeat still decoded.
     */
    @Test
    fun a_malformed_freshness_mark_costs_its_own_deal_and_nothing_else() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"d1","steamTradeId":"744935517744884653","proveAfter":"not-a-date"},
                {"dealId":"d2","steamTradeId":"744935517744884654","proveAfter":"2026-09-02T10:15:30Z"}
              ],
              "directives": [{"directiveId":"dir-1","action":"create_offer","dealId":"d2"}],
              "ttlSeconds": 92
            }
        """.trimIndent()
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()

        assertNull(domain.activeTracking[0].proveAfter, "an unparseable mark is no demand, not a thrown decode")
        assertEquals(TradeId("744935517744884653"), domain.activeTracking[0].steamTradeId, "the rest of the entry survives")
        assertEquals(Instant.parse("2026-09-02T10:15:30Z"), domain.activeTracking[1].proveAfter)
        assertEquals(92, domain.ttlSeconds)
        assertEquals(1, domain.directives.size)
    }

    /**
     * A zero `google.protobuf.Timestamp` parses perfectly and would read as a mark every deal on the account
     * is behind — one full MPC session per tracked deal per cycle, across the install base. An absent demand
     * has to be an absent field, never a zero instant.
     */
    @Test
    fun an_epoch_freshness_mark_is_read_as_no_demand() {
        val json = """{"activeTracking":[{"dealId":"d1","proveAfter":"1970-01-01T00:00:00Z"}],"ttlSeconds":92}"""

        assertNull(TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking[0].proveAfter)
    }

    /**
     * The mark is a latch key compared against a value that has round-tripped through storage, and every
     * `Instant` this client persists is stored as epoch **millis**. protojson emits a `Timestamp` with 0, 3,
     * 6 or 9 fractional digits, so the same instant legitimately arrives spelled two ways — and without
     * flooring at one point, the nanosecond spelling read back from storage is strictly LESS than itself
     * re-parsed next heartbeat, so `incoming > satisfied` holds on every single wake and the deal re-proves
     * forever. Two spellings 502 µs apart must therefore decode equal.
     */
    @Test
    fun a_nanosecond_mark_decodes_equal_to_its_own_millisecond_spelling() {
        fun mark(text: String) = TrackerJson
            .decodeFromString<HeartbeatResponseDto>("""{"activeTracking":[{"dealId":"d1","proveAfter":"$text"}]}""")
            .toDomain().activeTracking[0].proveAfter

        val nanos = mark("2026-09-02T10:15:30.929502890Z")
        val millis = mark("2026-09-02T10:15:30.929Z")
        assertEquals(millis, nanos)
        assertEquals(Instant.fromEpochMilliseconds(nanos!!.toEpochMilliseconds()), nanos, "stored and held are one value")
    }

    /**
     * The live body (verbatim shape from a dev heartbeat, 2026-08-03) once the backend began serving the
     * watch to **both** sides of a deal: `active_tracking[]` mixes roles, and the entry-level `role` is the
     * only thing that says which is which. It is not in the frozen contract yet — hence the third entry,
     * which omits it and must decode as UNKNOWN rather than fail or default to a side.
     */
    @Test
    fun heartbeat_response_decodes_mixed_roles() {
        val json = """
            {
              "activeTracking": [
                {"dealId":"sale-1","steamOfferId":"9277091037","watch":["GetTradeHistory"],"role":"seller"},
                {"dealId":"purchase-1","steamOfferId":"9277092295","watch":["GetTradeHistory"],"role":"buyer"},
                {"dealId":"legacy-1","steamOfferId":"9276726728","watch":["GetTradeHistory"]}
              ],
              "ttlSeconds": 79,
              "linkedSteamId": "76561198077327619"
            }
        """.trimIndent()
        val tracking = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().activeTracking
        assertEquals(listOf(DealRole.SELLER, DealRole.BUYER, DealRole.UNKNOWN), tracking.map { it.role })
        // The whole point of the field: only the purchase is barred from the two Steam write surfaces.
        assertTrue(DealRoleBinding.allowsWrite(tracking, DealId("sale-1")))
        assertFalse(DealRoleBinding.allowsWrite(tracking, DealId("purchase-1")))
        assertTrue(DealRoleBinding.allowsWrite(tracking, DealId("legacy-1")))
    }

    @Test
    fun tracked_deal_round_trips_with_its_role() {
        val dto = TrackedDealDto(dealId = "d1", steamOfferId = "9277092295", watch = listOf("GetTradeHistory"), role = "buyer")
        assertEquals(dto, roundTrip(dto))
        assertEquals(DealRole.BUYER, roundTrip(dto).toDomain().role)
    }

    /**
     * Regression for the live dev-environment heartbeat body (protojson camelCase, verbatim from a session
     * log): a snake_case-keyed client silently lost `ttlSeconds` (→ 0, wrong cadence fallback).
     */
    @Test
    fun heartbeat_response_decodes_protojson_camel_case_body() {
        val json = """{"serverTime":"2026-07-06T12:27:00.929502890Z", "ttlSeconds":90}"""
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()
        assertEquals(90, domain.ttlSeconds)
        assertEquals(0, domain.activeTracking.size)
        assertEquals(0, domain.directives.size)
    }

    @Test
    fun heartbeat_response_decodes_linked_steam_id() {
        val json = """{"ttlSeconds":90,"linkedSteamId":"76561198000000009"}"""
        val domain = TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain()
        assertEquals(SteamId("76561198000000009"), domain.linkedSteamId)
    }

    @Test
    fun heartbeat_response_without_linked_steam_id_is_null() {
        val json = """{"ttlSeconds":90}"""
        assertNull(TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().linkedSteamId)
    }

    @Test
    fun heartbeat_response_blank_linked_steam_id_is_null() {
        val json = """{"ttlSeconds":90,"linkedSteamId":""}"""
        // A blank id must not construct a SteamId (non-blank require) — the guard maps it to null.
        assertNull(TrackerJson.decodeFromString<HeartbeatResponseDto>(json).toDomain().linkedSteamId)
    }

    /**
     * Regression for the live `/trade-actions` ack (protojson camelCase, verbatim from a session log):
     * a snake_case-keyed client failed to decode `directiveId` (required, no default) and swallowed
     * the rejection.
     */
    @Test
    fun report_directive_response_decodes_protojson_camel_case_body() {
        val json = """{"directiveId":"123", "reason":"deal_id is required"}"""
        val ack = TrackerJson.decodeFromString<ReportDirectiveResponseDto>(json).toDomain()
        assertEquals("123", ack.directiveId.value)
        assertEquals(false, ack.accepted)
        assertEquals("deal_id is required", ack.reason)
    }

    @Test
    fun directive_dto_round_trips() {
        val dto = DirectiveDto(
            directiveId = "dir-2",
            action = "create_offer",
            dealId = "d2",
            partnerSteamId = "76561198000000002",
            assetIds = listOf("a1", "a2"),
            tradeToken = "token",
            contextId = 2,
            steamOfferId = null,
        )
        assertEquals(dto, roundTrip(dto))
    }

    // ---- deal ------------------------------------------------------------------------------

    @Test
    fun deal_dto_round_trips_through_domain() {
        val json = """
            {"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TRADE","buyerAccountId":"b1",
             "sellerAccountId":"s1","offerId":"of1","assetId":"a1",
             "price":{"currency":"USD","amount":"1599"},
             "steamOfferId":"st1",
             "trustedAcceptUri":"https://steamcommunity.com/tradeoffer/st1",
             "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T13:00:00Z",
             "unknownFuture":"ignored"}
        """.trimIndent()
        val deal = TrackerJson.decodeFromString<DealDto>(json).toDomain()
        assertEquals(DealId("d1"), deal.dealId)
        assertEquals(P2PDealState.AWAITING_TRADE, deal.state)
        assertEquals(1599L, deal.price.amountCents)
        assertEquals("USD", deal.price.currencyCode)
        assertEquals("https://steamcommunity.com/tradeoffer/st1", deal.trustedAcceptUri)
    }

    @Test
    fun the_deal_detail_reads_the_gateway_shape_with_its_own_fields() {
        // §A5's example: the prefix-stripped state, plus the detail-only fields; cancelFee/cancelFeeEndTime as web reads them.
        val json = """
            {"dealId":"d1","state":"COMMITTED","cancellable":false,"nextAction":"seller_create_trade","needsStatusUpdate":true,
             "buyerAccountId":"b1","sellerAccountId":"s1","offerId":"of1","assetId":"a1",
             "price":{"currency":"USD","amount":"607"},
             "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T13:00:00Z",
             "cancelFee":{"currency":"USD","amount":"30"},"cancelFeeEndTime":"2026-06-16T14:00:00+02:00",
             "counterparty":{"accountId":"b1","steamId":"76561198000000002","name":"Buyer","avatar":"https://a/1.png",
               "badges":{"steamLevel":12,"tradingStatus":"ok","profilePrivate":false,"validTradeUrl":true}},
             "createOffer":{"directiveId":"dir-9","action":"create_offer","partnerSteamId":"76561198000000002",
               "assetIds":["a1"],"tradeToken":"tok","contextId":2}}
        """.trimIndent()
        val deal = TrackerJson.decodeFromString<DealDto>(json).toDomain()

        assertEquals(P2PDealState.COMMITTED, deal.state)
        assertEquals(false, deal.cancellable)
        assertEquals("seller_create_trade", deal.nextAction)
        assertEquals(true, deal.needsStatusUpdate)
        assertEquals(Money("USD", 30), deal.cancelFee)
        assertEquals(Instant.parse("2026-06-16T12:00:00Z"), deal.cancelFeeEndTime)
        val counterparty = assertNotNull(deal.counterparty)
        assertEquals(AccountId("b1"), counterparty.accountId)
        assertEquals(SteamId("76561198000000002"), counterparty.steamId)
        assertEquals("Buyer", counterparty.name)
        assertEquals(12, counterparty.badges?.steamLevel)
        val create = assertNotNull(deal.createOffer)
        assertEquals(DirectiveId("dir-9") to DealId("d1"), create.directiveId to create.dealId)
        assertEquals(DirectiveAction.CREATE_OFFER, create.action)
        assertTrue("tok" !in deal.toString(), "the trade token is a bearer capability")
    }

    @Test
    fun a_deal_detail_without_its_own_fields_reads_them_as_absent() {
        val deal = TrackerJson.decodeFromString<DealDto>(
            """{"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TRADE","buyerAccountId":"b1",
               "sellerAccountId":"s1","offerId":"of1","assetId":"a1","price":{"currency":"USD","amount":"1"},
               "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z"}""",
        ).toDomain()
        assertEquals(P2PDealState.AWAITING_TRADE, deal.state)
        assertNull(deal.cancellable)
        assertNull(deal.nextAction)
        assertNull(deal.createOffer)
        assertNull(deal.cancelFee)
        assertNull(deal.cancelFeeEndTime)
        assertNull(deal.counterparty)
        assertNull(deal.needsStatusUpdate, "absent is unknown, not false")
    }

    @Test
    fun a_counterparty_without_an_account_id_keeps_the_rest_and_one_with_nothing_is_dropped() {
        fun read(counterparty: String) = TrackerJson.decodeFromString<DealDto>(
            """{"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TRADE","buyerAccountId":"b1",
               "sellerAccountId":"s1","offerId":"of1","assetId":"a1","price":{"currency":"USD","amount":"1"},
               "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z",
               "counterparty":$counterparty}""",
        ).toDomain()

        assertEquals(
            DealCounterparty(steamId = SteamId("76561198000000002"), name = "Buyer", avatar = "https://a/1.png"),
            read("""{"accountId":"","steamId":"76561198000000002","name":"Buyer","avatar":"https://a/1.png"}""").counterparty,
        )
        assertEquals(DealCounterparty(name = "x"), read("""{"name":"x"}""").counterparty)
        assertNull(read("""{"accountId":"","steamId":"","name":" ","avatar":"https://a/1.png"}""").counterparty)
        assertNull(read("{}").counterparty)
        assertEquals("c1", read("""{"accountId":"c1"}""").counterparty?.accountId?.value)
    }

    @Test
    fun a_malformed_cancel_fee_end_time_reads_as_absent() {
        val deal = TrackerJson.decodeFromString<DealDto>(
            """{"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TRADE","buyerAccountId":"b1",
               "sellerAccountId":"s1","offerId":"of1","assetId":"a1","price":{"currency":"USD","amount":"1"},
               "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z",
               "cancelFeeEndTime":"soon"}""",
        ).toDomain()

        assertNull(deal.cancelFeeEndTime)
    }

    @Test
    fun the_create_trade_answer_carries_its_create_offer_directive() {
        // The gateway's own shape: the state with its `P2P_DEAL_STATE_` prefix dropped, and the pending create as
        // `createOffer`, mapped to a create_offer directive for the deal the call was made for.
        val json = """
            {"state":"COMMITTED","applied":false,
             "createOffer":{"directiveId":"dir-9","dealId":"d1","action":"create_offer",
               "partnerSteamId":"76561198000000002","assetIds":["a1"],"tradeToken":"tok","contextId":2}}
        """.trimIndent()
        val result = TrackerJson.decodeFromString<DealActionResponseDto>(json).toDomain(DealId("d1"))

        assertEquals(P2PDealState.COMMITTED, result.state)
        assertNull(result.reasonCode)
        val create = assertNotNull(result.createOffer)
        assertEquals(DirectiveId("dir-9"), create.directiveId)
        assertEquals(DirectiveAction.CREATE_OFFER, create.action)
        assertEquals(DealId("d1"), create.dealId)
        assertEquals(SteamId("76561198000000002"), create.partnerSteamId)
        assertEquals(listOf(AssetId("a1")), create.assetIds)
        assertEquals("tok", create.tradeToken)
        assertEquals(2, create.contextId)
        assertTrue("tok" !in result.toString(), "the trade token is a bearer capability")
    }

    @Test
    fun a_refused_create_trade_answer_has_no_create_offer() {
        val json = """{"state":"P2P_DEAL_STATE_CANCELLED","applied":false,"reasonCode":"DeliveryWindowClosed"}"""
        val result = TrackerJson.decodeFromString<DealActionResponseDto>(json).toDomain(DealId("d1"))
        assertEquals(P2PDealState.CANCELLED, result.state)
        assertEquals("DeliveryWindowClosed", result.reasonCode)
        assertNull(result.createOffer)
    }

    @Test
    fun the_accept_link_is_read_under_either_spelling() {
        // The deal detail served `trustedAcceptUrl` until it was aligned onto the proto's
        // `trusted_accept_uri`. Reading only one key blanks the buyer's accept link on one side of that
        // deploy — silently, because the field is nullable and its absence looks like "not set yet".
        fun decode(acceptKey: String) = TrackerJson.decodeFromString<DealDto>(
            """
            {"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TRADE","buyerAccountId":"b1",
             "sellerAccountId":"s1","offerId":"of1","assetId":"a1",
             "price":{"currency":"USD","amount":"1599"},
             "$acceptKey":"https://steamcommunity.com/tradeoffer/st1?partner=1&token=abc",
             "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T13:00:00Z"}
            """.trimIndent(),
        ).toDomain().trustedAcceptUri

        val expected = "https://steamcommunity.com/tradeoffer/st1?partner=1&token=abc"
        assertEquals(expected, decode("trustedAcceptUri"), "the current spelling")
        assertEquals(expected, decode("trustedAcceptUrl"), "the legacy spelling still served pre-deploy")
    }

    @Test
    fun unknown_deal_state_degrades_to_unknown() {
        val json = """
            {"dealId":"d1","state":"P2P_DEAL_STATE_FUTURE","buyerAccountId":"b1",
             "sellerAccountId":"s1","offerId":"of1","assetId":"a1",
             "price":{"currency":"USD","amount":"1"},
             "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z"}
        """.trimIndent()
        val deal = TrackerJson.decodeFromString<DealDto>(json).toDomain()
        assertEquals(P2PDealState.UNKNOWN, deal.state)
    }

    @Test
    fun renamed_states_deserialise_correctly() {
        val awaitingTerminal = TrackerJson.decodeFromString<DealDto>(
            """{"dealId":"d1","state":"P2P_DEAL_STATE_AWAITING_TERMINAL","buyerAccountId":"b1",
               "sellerAccountId":"s1","offerId":"of1","assetId":"a1",
               "price":{"currency":"USD","amount":"1"},
               "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z"}""",
        ).toDomain()
        assertEquals(P2PDealState.AWAITING_TERMINAL, awaitingTerminal.state)

        val manualReview = TrackerJson.decodeFromString<DealDto>(
            """{"dealId":"d1","state":"P2P_DEAL_STATE_MANUAL_REVIEW","buyerAccountId":"b1",
               "sellerAccountId":"s1","offerId":"of1","assetId":"a1",
               "price":{"currency":"USD","amount":"1"},
               "createTime":"2026-06-16T12:00:00Z","updateTime":"2026-06-16T12:00:00Z"}""",
        ).toDomain()
        assertEquals(P2PDealState.MANUAL_REVIEW, manualReview.state)
    }

    @Test
    fun deal_action_response_decodes() {
        val result = TrackerJson.decodeFromString<DealActionResponseDto>(
            """{"state":"P2P_DEAL_STATE_COMMITTED","applied":true}""",
        ).toDomain(DealId("d1"))
        assertEquals(P2PDealState.COMMITTED, result.state)
        assertEquals(true, result.applied)
    }

    // ---- trade-events ----------------------------------------------------------------------

    @Test
    fun report_trade_status_request_round_trips() {
        val dto = ReportTradeStatusRequestDto(
            reports = listOf(
                TradeStatusReportDto(
                    dealId = "d1",
                    source = "offer",
                    steamStatusCode = 3,
                    clientTime = "2026-06-16T12:00:00Z",
                ),
            ),
        )
        assertEquals(dto, roundTrip(dto))
    }

    @Test
    fun a_history_rollback_report_carries_the_reversal_initiator_on_the_wire() {
        // The actor is the whole point of resolving attribution — dropping it at the mapper left the
        // backend with an unattributed rollback it can only park.
        val report = TradeStatusReport(
            dealId = DealId("d1"),
            source = TradeStatusSource.HISTORY,
            steamStatusCode = 12,
            clientTime = Instant.parse("2026-06-16T12:00:00Z"),
            reversalInitiatorSteamId = SteamId("76561198336610283"),
        )
        val encoded = TrackerJson.encodeToString(report.toDto())
        assertTrue(encoded.contains(""""reversalInitiatorSteamId":"76561198336610283""""), encoded)
        assertEquals(report.reversalInitiatorSteamId?.value, roundTrip(report.toDto()).reversalInitiatorSteamId)
    }

    @Test
    fun an_ordinary_status_report_omits_the_initiator_entirely() {
        // A field the backend may not know yet must not appear on every report: null is omitted, so the
        // steady-state batch is byte-identical to what shipped before the field existed.
        val report = TradeStatusReport(
            dealId = DealId("d1"),
            source = TradeStatusSource.OFFER,
            steamStatusCode = 3,
            clientTime = Instant.parse("2026-06-16T12:00:00Z"),
        )
        val encoded = TrackerJson.encodeToString(report.toDto())
        assertEquals(false, encoded.contains("reversalInitiatorSteamId"), encoded)
    }

    @Test
    fun a_history_report_carries_the_settlement_window_as_rfc3339() {
        // Steam publishes unix seconds; this surface is RFC3339, and the conversion is ours. Sending the
        // raw epoch would be silently accepted as a string and land the backend a nonsense window.
        val report = TradeStatusReport(
            dealId = DealId("d1"),
            source = TradeStatusSource.HISTORY,
            steamStatusCode = 3,
            clientTime = Instant.parse("2026-06-16T12:00:00Z"),
            settlementTime = Instant.fromEpochSeconds(1_786_356_000),
        )
        val encoded = TrackerJson.encodeToString(report.toDto())
        assertTrue(encoded.contains(""""settlementTime":"2026-08-10T10:00:00Z""""), encoded)
        assertEquals("2026-08-10T10:00:00Z", roundTrip(report.toDto()).settlementTime)
    }

    @Test
    fun an_ordinary_status_report_omits_the_settlement_window_entirely() {
        // Same contract as the initiator: absent means "window not established", so a null must not be
        // serialised at all — an ordinary batch stays byte-identical to before the field existed.
        val report = TradeStatusReport(
            dealId = DealId("d1"),
            source = TradeStatusSource.OFFER,
            steamStatusCode = 3,
            clientTime = Instant.parse("2026-06-16T12:00:00Z"),
        )
        val encoded = TrackerJson.encodeToString(report.toDto())
        assertEquals(false, encoded.contains("settlementTime"), encoded)
    }

    @Test
    fun report_trade_status_response_decodes() {
        val response = TrackerJson.decodeFromString<ReportTradeStatusResponseDto>(
            """{"results":[{"dealId":"d1","accepted":true}]}""",
        ).toDomain()
        assertEquals(1, response.size)
        assertEquals(DealId("d1"), response.single().dealId)
        assertEquals(true, response.single().accepted)
    }

    // ---- notary ----------------------------------------------------------------------------

    @Test
    fun submit_proof_request_round_trips() {
        val dto = SubmitProofRequestDto(dealId = "d1", proofPayload = "YmFzZTY0")
        assertEquals(dto, roundTrip(dto))
    }

    @Test
    fun submit_proof_response_decodes() {
        val result = TrackerJson.decodeFromString<SubmitProofResponseDto>(
            """{"dealId":"d1","verified":true}""",
        ).toDomain()
        assertEquals(DealId("d1"), result.dealId)
        assertEquals(true, result.verified)
    }

    // ---- trade-actions ---------------------------------------------------------------------

    @Test
    fun report_directive_request_round_trips() {
        val dto = ReportDirectiveRequestDto(
            directiveId = "dir-1",
            dealId = "d1",
            action = "create_offer",
            status = "needs_confirmation",
            steamOfferId = "offer-99",
            error = null,
        )
        assertEquals(dto, roundTrip(dto))
    }

    @Test
    fun report_directives_batch_round_trips_under_the_actions_envelope() {
        val dto = listOf(
            DirectiveOutcome(
                directiveId = DirectiveId("dir-1"),
                action = DirectiveAction.CREATE_OFFER,
                status = DirectiveStatus.NEEDS_CONFIRMATION,
                dealId = DealId("d1"),
                steamOfferId = OfferId("offer-99"),
            ),
            DirectiveOutcome(
                directiveId = DirectiveId("dir-2"),
                action = DirectiveAction.CANCEL_OFFER,
                status = DirectiveStatus.FAILED,
                dealId = DealId("d2"),
                error = "steam refused",
            ),
        ).toRequestDto()

        assertEquals(dto, roundTrip(dto))
        val json = TrackerJson.encodeToString(dto)
        // The envelope name is the contract, and it is the SAME field name /trade-events uses: `{reports:[…]}`.
        assertTrue(json.startsWith("""{"reports":["""), json)
        // explicitNulls = false: an absent steamOfferId/error is omitted, not sent as null.
        assertEquals(false, json.contains("null"), json)
    }

    @Test
    fun a_refusal_report_echoes_the_action_the_backend_named() {
        // The point of carrying rawAction at all. An unsupported report must name the command the backend
        // leased, not this client's `"unknown"` placeholder — that string is the only thing on the report
        // that tells them WHICH action their newer build asked an older one to run.
        val unsupported = DirectiveOutcome(
            directiveId = DirectiveId("dir-1"),
            action = DirectiveAction.UNKNOWN,
            status = DirectiveStatus.UNSUPPORTED,
            dealId = DealId("d1"),
            rawAction = "settle_offer",
        ).toDto()
        assertEquals("settle_offer", unsupported.action)
        assertEquals("unsupported", unsupported.status)

        // A known action needs no echo, and gets the same string either way.
        val malformed = DirectiveOutcome(
            directiveId = DirectiveId("dir-2"),
            action = DirectiveAction.CANCEL_OFFER,
            status = DirectiveStatus.MALFORMED,
            dealId = DealId("d2"),
            error = "cancel_offer missing steam_offer_id",
        ).toDto()
        assertEquals("cancel_offer", malformed.action)
        assertEquals("malformed", malformed.status)
    }

    @Test
    fun an_unknown_directive_action_keeps_its_wire_string() {
        val directive = DirectiveDto(directiveId = "dir-1", action = "settle_offer", dealId = "d1").toDomain()
        assertEquals(DirectiveAction.UNKNOWN, directive.action, "the client cannot execute what it cannot name")
        assertEquals("settle_offer", directive.rawAction, "but it can still report what it was asked for")
    }

    @Test
    fun report_directives_response_parses_a_partial_batch() {
        // A backend may answer fewer results than actions; the mapper must surface exactly what it said and let
        // the caller treat the missing ones as unaccepted.
        val acks = TrackerJson.decodeFromString<ReportDirectivesResponseDto>(
            """{"results":[{"directiveId":"dir-1","accepted":true},{"directiveId":"dir-2","accepted":false,"reason":"stale lease"}]}""",
        ).toDomain()

        assertEquals(listOf(DirectiveId("dir-1"), DirectiveId("dir-2")), acks.map { it.directiveId })
        assertEquals(listOf(true, false), acks.map { it.accepted })
        assertEquals("stale lease", acks[1].reason)
    }

    @Test
    fun report_directives_response_with_no_results_parses_as_empty() {
        assertTrue(TrackerJson.decodeFromString<ReportDirectivesResponseDto>("{}").toDomain().isEmpty())
    }

    // ---- support fixtures ------------------------------------------------------------------

    @Test
    fun deal_fixture_helper_is_usable() {
        assertEquals(P2PDealState.AWAITING_TRADE, deal().state)
    }
}
