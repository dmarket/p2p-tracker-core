package com.dmarket.p2p.tracker.loop

import com.dmarket.p2p.tracker.notary.ProofFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Every 2.0.0-beta call shape of [ProofRequestContext] still compiles and binds its lambdas as it did: a scheduler outside
 * this repo builds one. A context that refuses at grant is made by name, so it never competes with them.
 */
class ProofRequestContextTest {
    private val calls = mutableListOf<String>()

    private fun ProofRequestContext.fireAll(): ProofFailure? {
        onStarted()
        onFailing()
        onAttemptFailed()
        return refuseAtGrant()
    }

    @Test
    fun a_trailing_lambda_is_on_attempt_failed() {
        val context = ProofRequestContext(ProofRequestKind.Status, 1_000L) { calls += "attemptFailed" }
        assertNull(context.fireAll())
        assertEquals(listOf("attemptFailed"), calls)
    }

    @Test
    fun one_positional_lambda_is_on_started() {
        val context = ProofRequestContext(ProofRequestKind.Status, 1_000L, { calls += "started" })
        assertNull(context.fireAll())
        assertEquals(listOf("started"), calls)
    }

    @Test
    fun three_positional_lambdas_are_on_started_on_failing_and_on_attempt_failed() {
        val context = ProofRequestContext(
            ProofRequestKind.Status,
            1_000L,
            { calls += "started" },
            { calls += "failing" },
            { calls += "attemptFailed" },
        )
        assertNull(context.fireAll())
        assertEquals(listOf("started", "failing", "attemptFailed"), calls)
    }

    @Test
    fun a_named_on_started_is_on_started() {
        val context = ProofRequestContext(ProofRequestKind.HoldExpiry, null, onStarted = { calls += "started" })
        assertNull(context.fireAll())
        assertEquals(listOf("started"), calls)
        assertEquals(ProofRequestKind.HoldExpiry, context.kind)
        assertNull(context.deadlineMs)
    }

    @Test
    fun refusing_at_grant_is_asked_at_grant_and_keeps_the_other_callbacks() {
        val refusal = ProofFailure.NotStarted("withdrawn")
        val context = ProofRequestContext.refusingAtGrant(
            ProofRequestKind.Status,
            1_000L,
            refuseAtGrant = { refusal },
            onStarted = { calls += "started" },
        ) { calls += "attemptFailed" }
        assertEquals(refusal, context.fireAll())
        assertEquals(listOf("started", "attemptFailed"), calls)
    }
}
