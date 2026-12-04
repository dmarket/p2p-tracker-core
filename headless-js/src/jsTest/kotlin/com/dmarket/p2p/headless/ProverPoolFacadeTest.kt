package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.tempDir
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The library's pool surface (T3): the pool handle, the tracker's pool options, and the per-tracker switch. */
class ProverPoolFacadeTest {
    private val host = TestHost()

    private fun poolOptions(size: Int = 1): dynamic {
        val o: dynamic = js("({})")
        o.size = size
        return o
    }

    @Test
    fun a_pool_handle_is_an_empty_frozen_object() = runTest {
        val pool = createProverPoolForTest(poolOptions(2), fakeProverPackage("prove"))
        assertTrue(js("Object.isFrozen")(pool) as Boolean)
        assertEquals(0, (js("Object.keys")(pool) as Array<String>).size)
        closeProverPool(pool).await()
    }

    @Test
    fun pool_options_are_refused_by_name() {
        for (size in listOf(0, 17, -1)) {
            val error = assertFailsWith<IllegalArgumentException> { createProverPool(poolOptions(size)) }
            assertTrue("size" in error.message.orEmpty(), error.message)
        }
        val unknown = poolOptions()
        unknown.bogus = true
        assertTrue("bogus" in assertFailsWith<IllegalArgumentException> { createProverPool(unknown) }.message.orEmpty())
    }

    @Test
    fun a_closed_pool_rejects_later_calls_and_is_refused_by_a_tracker() = runTest {
        val pool = createProverPoolForTest(poolOptions(), fakeProverPackage("prove"))
        closeProverPool(pool).await()
        val error = try {
            proverPoolState(pool)
            null
        } catch (e: Throwable) {
            e
        }
        assertEquals("unknown prover pool", error?.message)
        val options = host.options(tempDir())
        options.proverPool = pool
        assertTrue("proverPool" in assertFailsWith<IllegalArgumentException> { createHeadlessTracker(options) }.message.orEmpty())
    }

    @Test
    fun tracker_options_are_validated_by_name_without_echoing_the_value() = runTest {
        val cases = listOf<Pair<String, (dynamic) -> Unit>>(
            "prover moved to createProverPool" to { o -> o.prover = js("({})") },
            "accountLabel" to { o -> o.accountLabel = "bad label!" },
            "accountLabel" to { o -> o.accountLabel = "" },
            "startDelayMs" to { o -> o.startDelayMs = -1 },
            "proverPool" to { o -> o.proverPool = js("({})") },
        )
        for ((expected, spoil) in cases) {
            val options = host.options(tempDir())
            spoil(options)
            val error = assertFailsWith<IllegalArgumentException> { createHeadlessTracker(options) }
            assertTrue(expected in error.message.orEmpty(), "${error.message}")
            assertTrue("bad label!" !in error.message.orEmpty())
        }
    }

    @Test
    fun set_steam_writes_is_a_function_taking_a_handle_and_a_flag() = runTest {
        val handle = host.tracker()
        setSteamWrites(handle, false)
        setSteamWrites(handle, true)
        stop(handle).await()
        setSteamWrites(handle, false)
    }
}
