package com.dmarket.p2p.headless.prover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * R34: Node emits `error` when an IPC send or a kill fails, and `exit` may or may not follow. A child that errors is
 * killed first and leaves the pool only once it has exited, so the pool never counts fewer processes than are alive.
 */
class ForkedChildErrorTest {
    private val handlers: dynamic = js("({})")
    private val kills = mutableListOf<String>()
    private var exits = 0

    private fun fakeProcess(): dynamic {
        val process: dynamic = js("({pid: 4242, connected: true, stdout: null, stderr: null})")
        process.on = { event: String, handler: dynamic -> handlers[event] = handler }
        process.kill = { signal: String ->
            kills += signal
            true
        }
        process.disconnect = {}
        return process
    }

    private fun child(): ForkedChild = ForkedChild(fakeProcess(), onLine = { _, _, _ -> }, onNotice = { _, _, _ -> }, onExit = { exits++ })

    @Test
    fun an_error_event_kills_the_child_and_frees_its_slot_only_when_it_has_exited() {
        val child = child()

        handlers["error"](js("new Error('channel closed')"))

        assertEquals(listOf("SIGKILL"), kills, "the child is killed before it is given up")
        assertEquals(0, exits, "the slot is not freed while the process may still be alive")
        assertFalse(child.exited.isCompleted, "the process is not known to be gone")

        handlers["exit"](null, "SIGKILL")

        assertEquals(1, exits)
        assertTrue(child.exited.isCompleted)
    }

    @Test
    fun an_error_event_after_the_exit_does_not_free_the_slot_twice() {
        val child = child()

        handlers["exit"](0, null)
        handlers["error"](js("new Error('late')"))

        assertEquals(1, exits)
        assertTrue(child.exited.isCompleted)
        assertTrue(kills.isEmpty(), "a child that has exited is not killed: $kills")
    }
}
