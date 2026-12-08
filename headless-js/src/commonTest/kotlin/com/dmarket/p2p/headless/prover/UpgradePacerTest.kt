package com.dmarket.p2p.headless.prover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class UpgradePacerTest {
    private var now = Duration.ZERO
    private val pacer = UpgradePacer(UpgradePacing()) { now }

    @Test
    fun an_accounts_turns_are_2_1_s_apart_and_another_account_is_not_held_by_them() {
        assertNull(pacer.take("a"))
        assertEquals(2_100.milliseconds, pacer.take("a"))
        assertNull(pacer.take("b"), "another account signs at once")
        now += 2_000.milliseconds
        assertEquals(100.milliseconds, pacer.take("a"))
        now += 100.milliseconds
        assertNull(pacer.take("a"))
        assertEquals(2_100.milliseconds, pacer.take("a"), "a turn taken books the next")
    }

    @Test
    fun a_429_waits_1_s_and_one_within_a_minute_of_the_last_waits_60_s() {
        pacer.refused("a")
        assertEquals(1.seconds, pacer.refusedFor("a"))
        assertNull(pacer.refusedFor("b"))
        now += 1.seconds
        assertNull(pacer.refusedFor("a"))
        assertNull(pacer.take("a"))
        now += 10.seconds
        pacer.refused("a")
        assertEquals(60.seconds, pacer.refusedFor("a"))
        assertEquals(60.seconds, pacer.take("a"), "no turn while a 429 is waited out")
        now += 60.seconds
        assertNull(pacer.take("a"))
    }

    @Test
    fun a_429_more_than_a_minute_after_the_last_waits_1_s_again() {
        pacer.refused("a")
        now += 61.seconds
        pacer.refused("a")
        assertEquals(1.seconds, pacer.refusedFor("a"))
    }

    @Test
    fun a_forgotten_account_starts_afresh() {
        pacer.refused("a")
        assertNull(pacer.take("b"))
        pacer.forget("a")
        assertNull(pacer.refusedFor("a"))
        assertNull(pacer.take("a"))
    }
}
