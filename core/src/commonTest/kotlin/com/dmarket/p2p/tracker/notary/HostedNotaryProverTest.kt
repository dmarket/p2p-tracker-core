package com.dmarket.p2p.tracker.notary

import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.OfferId
import com.dmarket.p2p.tracker.model.SteamId
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.net.STEAM_PROXY_MISSING_DETAIL
import com.dmarket.p2p.tracker.net.SteamProxy
import com.dmarket.p2p.tracker.runtime.SteamRoute
import com.dmarket.p2p.tracker.support.FakeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class HostedNotaryProverTest {
    private val clock = FakeClock()
    private val binding = ProvenReadBinding(dealId = DealId("deal-1"), steamOfferId = OfferId("555"))
    private val headers = NotaryUpgradeHeaders(mapOf("X-Api-Key" to "pub", "X-Sign-Date" to "1", "X-Request-Sign" to "dmar ed25519 ab"))
    private val signer = NotaryUpgradeSigner { headers }

    private fun credential(left: kotlin.time.Duration = 2.hours) = SteamCredential(TOKEN, SteamId(STEAM_ID), clock.now() + left)

    /** A host that records what it was handed and answers [answer]. */
    private class RecordingHost(var answer: HostedProofOutcome = HostedProofOutcome.Proved("cHJvb2Y=")) : ProofHost {
        val proofs = mutableListOf<HostedProofRequest>()
        val signed = mutableListOf<NotaryUpgradeHeaders>()

        override suspend fun prove(proof: HostedProofRequest, upgrade: NotaryUpgradeSigner): HostedProofOutcome {
            proofs += proof
            signed += upgrade.sign()
            return answer
        }
    }

    private fun prover(host: ProofHost, maxConcurrency: Int = 1) = HostedNotaryProver(
        host = host,
        upgrade = signer,
        clock = clock,
        steamSessionId = SESSION_ID,
        maxConcurrency = maxConcurrency,
        minTokenLifetime = 30.minutes,
    )

    @Test
    fun a_proof_goes_to_the_host_with_the_token_beside_a_credential_free_request() = runTest {
        val host = RecordingHost()
        val proof = prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential())

        assertEquals(DealId("deal-1"), proof.dealId)
        assertEquals("cHJvb2Y=", proof.proofPayload)
        val sent = host.proofs.single()
        assertEquals(TOKEN, sent.steamAccessToken)
        assertEquals(SESSION_ID, sent.steamSessionId)
        assertEquals(notaryProofRequest(binding, ProvenReadKind.TRADE_OFFER, SteamId(STEAM_ID)), sent.request)
        val json = Json.encodeToString(NotaryProofRequest.serializer(), sent.request)
        assertFalse(TOKEN in json, "the request JSON carries no token")
        assertFalse(TOKEN in sent.toString() || SESSION_ID in sent.toString(), "toString redacts both Steam values")
        assertEquals(listOf(headers), host.signed)
    }

    @Test
    fun a_proof_takes_the_routes_proxy_and_tells_the_route_how_it_went() = runTest {
        val proxy = SteamProxy.parse("http://trader:s3cret-pass@203.0.113.7:3128")
        val route = SteamRoute(clock) { proxy }
        val host = RecordingHost(HostedProofOutcome.Failed(ProofFailure.ProxyUnreachable("could not connect to the proxy: ECONNREFUSED")))
        val prover = HostedNotaryProver(host, signer, clock, SESSION_ID, route = route)

        val failure = assertFailsWith<HostedProofException> { prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential()) }
        assertIs<ProofFailure.ProxyUnreachable>(failure.failure)
        assertEquals(proxy, host.proofs.single().steamProxy)
        assertFalse("s3cret" in host.proofs.single().toString() || "203.0.113.7" in host.proofs.single().toString())
        assertTrue(route.isUnreachable)
        assertEquals("could not connect to the proxy: ECONNREFUSED", route.detail)

        host.answer = HostedProofOutcome.Proved("cHJvb2Y=")
        prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential())
        assertFalse(route.isUnreachable, "a proof made through the proxy went through it")
    }

    @Test
    fun a_route_that_requires_a_proxy_and_holds_none_starts_no_proof_and_never_asks_the_host() = runTest {
        val route = SteamRoute(clock, required = { true }) { null }
        val host = RecordingHost()
        val prover = HostedNotaryProver(host, signer, clock, SESSION_ID, route = route)

        val failure = assertFailsWith<HostedProofException> { prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential()) }

        assertEquals(ProofFailure.NotStarted(STEAM_PROXY_MISSING_DETAIL), failure.failure)
        assertTrue(host.proofs.isEmpty(), "the host was never handed a proof it would dial Steam for directly")
        assertTrue(route.isProxyMissing)
    }

    @Test
    fun a_proof_tells_its_host_whether_the_proxy_is_required_so_its_steam_leg_can_never_go_direct() = runTest {
        val proxy = SteamProxy.parse("http://trader:s3cret-pass@203.0.113.7:3128")
        var pinned = false
        val host = RecordingHost()
        val prover = HostedNotaryProver(host, signer, clock, SESSION_ID, route = SteamRoute(clock, required = { pinned }) { proxy })

        prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential())
        pinned = true
        prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential())

        assertEquals(listOf(false, true), host.proofs.map { it.steamProxyRequired })
        assertTrue(host.proofs.all { it.steamProxy == proxy })
    }

    @Test
    fun the_proxy_failure_is_the_steam_legs_more_exact_word() {
        assertEquals(
            ProofFailure.ProxyUnreachable("the proxy answered CONNECT with HTTP 407"),
            ProofFailures.classify(
                targetError = "the proxy answered CONNECT with HTTP 407",
                proxyError = "the proxy answered CONNECT with HTTP 407",
                message = "io error",
            ),
        )
        assertEquals(
            ProofFailure.UpgradeRefused(401),
            ProofFailures.classify(upgradeStatus = 401, proxyError = "x"),
            "the notary's word first",
        )
    }

    @Test
    fun no_proof_starts_on_a_token_with_under_thirty_minutes_left() = runTest {
        val host = RecordingHost()
        val failure = assertFailsWith<HostedProofException> {
            prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential(left = 29.minutes))
        }
        assertEquals(ProofFailure.NotStarted(PROOF_TOKEN_EXPIRING_REASON), failure.failure)
        assertTrue(PROOF_TOKEN_EXPIRING_REASON in failure.message.orEmpty())
        assertTrue(host.proofs.isEmpty(), "no host was asked")

        prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential(left = 30.minutes))
        assertEquals(1, host.proofs.size)
    }

    @Test
    fun the_token_check_goes_with_the_proof_so_a_host_asks_it_again_when_it_grants_a_slot() = runTest {
        val host = RecordingHost()
        prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential(left = 31.minutes))
        val refuseAtGrant = assertNotNull(host.proofs.single().refuseAtGrant)

        assertEquals(null, refuseAtGrant())
        clock.advance(2.minutes)
        assertEquals(ProofFailure.NotStarted(PROOF_TOKEN_EXPIRING_REASON), refuseAtGrant(), "the wait for a slot used the token's life up")
    }

    @Test
    fun the_scheduler_that_asked_is_asked_too_when_the_host_grants_a_slot() = runTest {
        val host = RecordingHost()
        var wanted = true
        val scheduled =
            ProofRequestContext(ProofRequestKind.Status, deadlineMs = null, refuseAtGrant = {
                if (wanted) null else ProofFailure.NotStarted("withdrawn")
            })
        withContext(scheduled) { prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential(left = 31.minutes)) }
        val refuseAtGrant = assertNotNull(host.proofs.single().refuseAtGrant)

        assertEquals(null, refuseAtGrant(), "still wanted: the slot is taken")
        wanted = false
        assertEquals(ProofFailure.NotStarted("withdrawn"), refuseAtGrant(), "no longer wanted: no prover starts")
    }

    @Test
    fun a_withdrawal_at_grant_wins_over_a_token_close_to_its_expiry() = runTest {
        val host = RecordingHost()
        val scheduled = ProofRequestContext(ProofRequestKind.Status, deadlineMs = null, refuseAtGrant = { proofWithdrawn() })
        withContext(scheduled) { prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential(left = 31.minutes)) }
        clock.advance(2.minutes)

        val refused = assertNotNull(host.proofs.single().refuseAtGrant)()
        assertEquals(proofWithdrawn(), refused, "the scheduler's withdrawal, not the token's expiry")
        assertTrue(assertNotNull(refused).isWithdrawal())
    }

    @Test
    fun a_trailing_lambda_on_a_request_context_is_still_its_on_attempt_failed_callback() {
        var failed = 0
        // The 2.0.0-beta call shape: the trailing lambda is onAttemptFailed, and nothing refuses at grant.
        val context = ProofRequestContext(ProofRequestKind.Status, 1_000L) { failed++ }
        context.onAttemptFailed()
        assertEquals(1, failed)
        assertEquals(null, context.refuseAtGrant())
    }

    @Test
    fun a_failure_keeps_its_structure_and_says_it_in_the_message() = runTest {
        val host = RecordingHost(HostedProofOutcome.Failed(ProofFailure.UpgradeRefused(503)))
        val failure = assertFailsWith<HostedProofException> { prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential()) }
        assertEquals(ProofFailure.UpgradeRefused(503), failure.failure)
        assertEquals("the notary refused the upgrade: HTTP 503", failure.message)
    }

    @Test
    fun a_host_that_throws_is_read_as_another_failure() = runTest {
        val host = ProofHost { _, _ -> error("fork failed: EAGAIN") }
        val failure = assertFailsWith<HostedProofException> { prover(host).proveRead(binding, ProvenReadKind.TRADE_OFFER, credential()) }
        assertEquals(ProofFailure.Other("fork failed: EAGAIN"), failure.failure)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun one_proof_at_a_time_by_default_and_two_when_configured() = runTest {
        for (limit in 1..2) {
            val release = CompletableDeferred<Unit>()
            var running = 0
            var peak = 0
            val host = ProofHost { _, _ ->
                running++
                peak = maxOf(peak, running)
                release.await()
                running--
                HostedProofOutcome.Proved("cA==")
            }
            val prover = prover(host, maxConcurrency = limit)
            val proofs = List(3) { async { prover.proveRead(binding, ProvenReadKind.TRADE_OFFER, credential()) } }
            runCurrent()
            assertEquals(limit, peak, "at most $limit at once")
            release.complete(Unit)
            proofs.forEach { it.await() }
        }
    }

    @Test
    fun more_than_two_at_once_is_refused() {
        assertFailsWith<IllegalArgumentException> { prover(RecordingHost(), maxConcurrency = 3) }
        assertFailsWith<IllegalArgumentException> { prover(RecordingHost(), maxConcurrency = 0) }
        assertEquals(1, HostedNotaryProver(RecordingHost(), signer, clock, SESSION_ID).maxConcurrency)
    }

    @Test
    fun the_upgrade_headers_print_no_value() {
        assertEquals("NotaryUpgradeHeaders(X-Api-Key, X-Sign-Date, X-Request-Sign: <redacted>)", headers.toString())
    }

    @Test
    fun failures_round_trip_as_json_with_a_type() {
        val failures = listOf(
            ProofFailure.UpgradeRefused(401),
            ProofFailure.SessionClosed(1013, "queue full"),
            ProofFailure.NotaryUnreachable("ECONNREFUSED"),
            ProofFailure.VersionMismatch(ProofFailures.VERSION_ERROR),
            ProofFailure.SteamFailed(403, "Steam answered HTTP 403"),
            ProofFailure.LimitsExceeded("online phase"),
            ProofFailure.ProverKilled(KillCause.OUT_OF_MEMORY),
            ProofFailure.NotStarted("backoff"),
            ProofFailure.Other("boom"),
        )
        for (failure in failures) {
            val json = Json.encodeToString(ProofFailure.serializer(), failure)
            assertTrue("\"type\"" in json, json)
            assertEquals(failure, Json.decodeFromString(ProofFailure.serializer(), json))
        }
        assertIs<ProofFailure.ProverKilled>(
            Json.decodeFromString(ProofFailure.serializer(), """{"type":"prover_killed","cause":"session_deadline"}"""),
        )
    }

    private companion object {
        const val STEAM_ID = "76561198000000001"
        const val TOKEN = "eyJhbGciOiJFZERTQSJ9.eyJzdWIiOiI3NjU2MTE5ODAwMDAwMDAwMSJ9.c2lnbmF0dXJl"
        const val SESSION_ID = "0123456789abcdef01234567"
    }
}
