package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.STEAM_ID
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.headless.node.tempDir
import com.dmarket.p2p.headless.steamToken
import com.dmarket.p2p.tracker.notary.HostedProofOutcome
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.KillCause
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.NotaryUpgradeSigner
import com.dmarket.p2p.tracker.notary.ProofFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * [ForkedChild] on real Node child processes, not on a fake process object: a fork that fails leaves the pool at once
 * (Node emits `error` and never `exit`), a child the SDK killed after an `error` is not reported as the kernel's
 * out-of-memory kill, and a child whose channel closed is killed once if it stays past the grace, never if it exits.
 */
class ForkedChildRealProcessTest {
    private val processes = mutableMapOf<ForkedChild, dynamic>()
    private var exits = 0

    /** A child a failed test left alive would hold the test run open. */
    @AfterTest
    fun cleanUp() {
        processes.keys.forEach { it.kill() }
    }

    private suspend fun script(body: String = "process.on('message', () => {}); setInterval(() => {}, 1000);"): String {
        val dir = tempDir()
        val script = join(dir, "idle-child.js")
        nodeFs.promises.writeFile(script, body).unsafeCast<Promise<Any?>>().await()
        return script
    }

    private fun fork(script: String, execPath: String? = null): ForkedChild {
        val options: dynamic = js("({})")
        options.execArgv = emptyArray<String>()
        options.stdio = arrayOf("ignore", "pipe", "pipe", "ipc")
        options.serialization = "json"
        if (execPath != null) options.execPath = execPath
        val process = nodeChildProcess.fork(script, emptyArray<String>(), options)
        return ForkedChild(process, onLine = { _, _, _ ->
        }, onNotice = { _, _, _ -> }, onExit = { exits++ }, exitGrace = 300.milliseconds).also { processes[it] = process }
    }

    private fun proof(deal: String) = HostedProofRequest(
        NotaryProofRequest(dealId = deal, subjectSteamId = STEAM_ID, steamOfferId = "555", kind = "TRADE_OFFER"),
        steamAccessToken = steamToken(),
        steamSessionId = "acct-a",
    )

    @Test
    fun a_fork_that_never_started_is_finished_as_gone_and_frees_its_slot_once() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script(), execPath = "/nonexistent/dir/node")

            val gone = withTimeoutOrNull(5_000) { child.exited.await() }
            assertNotNull(gone, "a fork that failed to spawn must complete exited: it never emits exit")
            assertTrue(child.gone)
            assertEquals(1, exits, "onExit is called once")

            child.kill()
            delay(200)
            assertEquals(1, exits, "a later kill or close does not free the slot a second time")
        }
    }

    @Test
    fun a_fork_that_never_started_tells_its_proof_the_prover_exited() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script(), execPath = "/nonexistent/dir/node")
            val event = withTimeoutOrNull(5_000) { child.events.receive() }

            val exited = assertIs<ChildEvent.Exited>(event, "a fork that failed to spawn must end its events with Exited")
            assertEquals(KillCause.EXITED, exited.cause())
        }
    }

    @Test
    fun a_child_the_sdk_killed_after_an_error_is_exited_not_out_of_memory() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script())
            // The real ChildProcess raises `error` as it does on a failed IPC send: the SDK answers with SIGKILL.
            child.raiseError("channel closed")

            val event = withTimeoutOrNull(5_000) { child.events.receive() }
            val exited = assertIs<ChildEvent.Exited>(event)
            assertEquals("SIGKILL", exited.signal)
            assertEquals(KillCause.EXITED, exited.cause(), "a SIGKILL the SDK sent is not the kernel's out-of-memory kill")
        }
    }

    @Test
    fun a_sigkill_the_sdk_did_not_send_is_still_out_of_memory() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script())
            nodeProcess.kill(child.pid.toInt(), "SIGKILL")

            val event = withTimeoutOrNull(5_000) { child.events.receive() }
            assertEquals(KillCause.OUT_OF_MEMORY, assertIs<ChildEvent.Exited>(event).cause())
        }
    }

    @Test
    fun a_proof_whose_child_the_sdk_killed_after_an_error_fails_as_exited() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script())
            child.raiseError("channel closed")

            val outcome = runProofOnChild(
                child,
                1,
                proof("deal-1"),
                NotaryUpgradeSigner { NotaryUpgradeHeaders(mapOf("X-Api-Key" to "k")) },
                proxyRequired = false,
                ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 2, assetsDir = "/nowhere"),
                ProverLimits(connectDeadline = 5_000.milliseconds, sessionDeadline = 5_000.milliseconds),
            )

            val failure = assertIs<ProofFailure.ProverKilled>(assertIs<HostedProofOutcome.Failed>(outcome).failure)
            assertEquals(KillCause.EXITED, failure.cause, "a child the SDK killed after an error fails as exited")
            assertTrue(child.endedBySdk, "the pool starts no backoff only for a child that is marked as ended by the SDK")
        }
    }

    @Test
    fun a_child_that_closes_its_channel_and_stays_is_killed_by_the_sdk_once() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script("process.disconnect(); setInterval(() => {}, 1000);"))

            val exited = assertIs<ChildEvent.Exited>(withTimeoutOrNull(5_000) { child.events.receive() })
            assertEquals("SIGKILL", exited.signal)
            assertEquals(KillCause.EXITED, exited.cause(), "a SIGKILL the SDK sent for a closed channel is not out of memory")
            assertEquals("the prover's channel was closed", exited.detail(), "the reason names the closed channel, not the signal")
            assertTrue(child.endedBySdk, "a child killed for its closed channel is ended by the SDK")
            delay(400)
            assertTrue(child.events.tryReceive().isFailure, "one end, one event")
            assertEquals(1, exits, "onExit is called once")
        }
    }

    @Test
    fun a_child_that_closes_its_channel_and_exits_on_its_own_is_not_ended_by_the_sdk() = runTest {
        withContext(Dispatchers.Default) {
            val child = fork(script("process.disconnect(); setTimeout(() => process.exit(3), 50);"))

            val exited = assertIs<ChildEvent.Exited>(withTimeoutOrNull(5_000) { child.events.receive() })
            assertEquals(3, exited.code)
            assertTrue(!child.endedBySdk, "an exit within the grace is the child's own: it still backs the notary off")
            delay(400)
            assertTrue(child.events.tryReceive().isFailure, "one end, one event")
            assertEquals(1, exits, "onExit is called once, and no kill follows")
        }
    }

    private fun ForkedChild.raiseError(message: String) {
        val process: dynamic = processes.getValue(this)
        process.emit("error", js("new Error(message)"))
    }
}
