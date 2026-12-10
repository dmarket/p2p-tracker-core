package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.STEAM_ID
import com.dmarket.p2p.headless.TestClock
import com.dmarket.p2p.headless.node.join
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
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The process-wide prover pool's error paths on real prover processes, forked by the pool itself: a child the SDK
 * has to kill (its IPC channel broke, before or after the SDK's answer) starts no pool-wide backoff, a child that
 * crashes or exits on its own still does, and a fork that cannot start frees the only slot of a size-1 pool so the next
 * request runs and the account can be stopped.
 */
class ProverPoolErrorPathsTest {
    private val clock = TestClock()
    private val upgrade =
        NotaryUpgradeSigner { NotaryUpgradeHeaders(mapOf("X-Api-Key" to "k", "X-Sign-Date" to "1", "X-Request-Sign" to "s")) }
    private val pools = mutableListOf<ProverPoolHost>()
    private val originalExecPath: dynamic = nodeProcess.execPath

    @AfterTest
    fun cleanUp() {
        nodeProcess.execPath = originalExecPath
        pools.forEach { it.close() }
    }

    private suspend fun pool(mode: String, size: Int = 1): ProverPoolHost {
        val dir = tempDir()
        val script = join(dir, "fake-prover.js")
        nodeFs.promises.writeFile(script, FAKE_CHILD).unsafeCast<Promise<Any?>>().await()
        return ProverPoolHost(
            script = script,
            args = listOf(mode),
            settings = ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 2, assetsDir = "/nowhere"),
            clock = clock,
            size = size,
            limits = ProverLimits(
                connectDeadline = 5_000.milliseconds,
                sessionDeadline = 5_000.milliseconds,
                exitGrace = 300.milliseconds,
            ),
            confineChildren = false,
        ).also { pools += it }
    }

    private fun proof(deal: String) = HostedProofRequest(
        NotaryProofRequest(dealId = deal, subjectSteamId = STEAM_ID, steamOfferId = "555", kind = "TRADE_OFFER"),
        steamAccessToken = steamToken(),
        steamSessionId = "acct-a",
    )

    private suspend fun ProverPoolHost.outcomeOf(deal: String, what: String): HostedProofOutcome = withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000) { prove("acct-a", 1_000, proof(deal), upgrade) }
    } ?: throw AssertionError("timed out waiting for $what")

    @Test
    fun a_child_the_sdk_kills_after_its_channel_broke_starts_no_pool_wide_backoff() = runTest {
        val pool = pool("drop-channel")

        val outcome = pool.outcomeOf("deal-1", "the proof of a child with a broken channel")

        assertIs<ProofFailure.ProverKilled>(assertIs<HostedProofOutcome.Failed>(outcome).failure)
        assertNull(pool.notaryBackoffUntilMs(), "a kill the SDK sent must not pause every account's proofs")
    }

    @Test
    fun a_child_whose_channel_closes_after_the_sdk_answered_is_killed_and_starts_no_pool_wide_backoff() = runTest {
        // The SDK's answer is written before the child closes its channel: no send fails, only the channel's close says so.
        val pool = pool("drop-channel-after-headers")

        val outcome = pool.outcomeOf("deal-1", "the proof of a child that closed its channel after the answer")

        assertNull(pool.notaryBackoffUntilMs(), "a channel that closed under a live child must not pause every account's proofs: $outcome")
        val failure = assertIs<ProofFailure.ProverKilled>(assertIs<HostedProofOutcome.Failed>(outcome).failure)
        assertEquals(KillCause.EXITED, failure.cause, "the SDK ended it for its closed channel, not for a deadline")
    }

    @Test
    fun a_child_that_closes_its_channel_and_exits_on_its_own_still_starts_the_pool_wide_backoff() = runTest {
        val pool = pool("close-then-exit")

        val outcome = pool.outcomeOf("deal-1", "the proof of a child that closed its channel and exited")

        assertIs<ProofFailure.ProverKilled>(assertIs<HostedProofOutcome.Failed>(outcome).failure)
        assertNotNull(pool.notaryBackoffUntilMs(), "an exit the SDK did not cause backs the notary off, closed channel or not")
    }

    @Test
    fun a_child_that_crashes_on_its_own_still_starts_the_pool_wide_backoff() = runTest {
        val pool = pool("crash")

        val outcome = pool.outcomeOf("deal-1", "the proof of a crashing child")

        assertIs<ProofFailure.ProverKilled>(assertIs<HostedProofOutcome.Failed>(outcome).failure)
        assertNotNull(pool.notaryBackoffUntilMs(), "a crash the SDK did not cause backs the notary off")
    }

    @Test
    fun a_fork_that_cannot_start_frees_the_only_slot_the_next_request_runs_and_the_account_stops() = runTest {
        val pool = pool("normal")
        nodeProcess.execPath = "/nonexistent/node-binary"

        val failed = pool.outcomeOf("deal-1", "the proof of a fork that cannot start")
        nodeProcess.execPath = originalExecPath

        assertIs<HostedProofOutcome.Failed>(failed)
        assertEquals(0, pool.liveChildren, "the failed fork still holds the pool's only slot")

        val next = pool.outcomeOf("deal-2", "the next request after a failed fork")
        assertIs<HostedProofOutcome.Proved>(next)

        val stopped = withContext(Dispatchers.Default) { withTimeoutOrNull(5_000) { pool.cancelAccount("acct-a") } }
        assertNotNull(stopped, "stopping the account did not resolve")
        assertTrue(pool.liveChildren == 0, "the stopped account's process is still counted: ${pool.liveChildren}")
    }

    private companion object {
        const val FAKE_CHILD = """
            const mode = process.argv[2];
            process.on('message', (raw) => {
              const msg = JSON.parse(raw);
              if (msg.type === 'prove') {
                if (mode === 'crash') process.exit(1);
                const wanted = JSON.stringify({ type: 'headers_wanted', id: msg.id });
                if (mode === 'drop-channel') {
                  // Asks for the headers, then closes its end of the channel and stays alive. The SDK's answer may still
                  // reach it first (a loaded machine); it never answers back.
                  process.send(wanted, () => process.disconnect());
                } else {
                  setTimeout(() => process.send(wanted), 20);
                }
              } else if (msg.type === 'headers') {
                // Closes its channel only once the SDK's answer has reached it, and stays alive.
                if (mode === 'drop-channel-after-headers') return process.disconnect();
                if (mode === 'close-then-exit') { process.disconnect(); process.exit(1); }
                if (mode === 'drop-channel') return;
                process.send(JSON.stringify({ type: 'proved', id: msg.id, presentation: 'cHJvb2Y=:' + process.pid }));
              }
            });
            if (mode === 'drop-channel' || mode === 'drop-channel-after-headers') setInterval(() => {}, 1000);
            else process.on('disconnect', () => process.exit(0));
        """
    }
}
