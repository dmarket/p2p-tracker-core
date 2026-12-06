package com.dmarket.p2p.sdk.prover

import com.dmarket.p2p.headless.prover.PROVER_CHILD_ARG
import com.dmarket.p2p.headless.prover.ProverPoolHost
import com.dmarket.p2p.headless.prover.ProverSettings
import com.dmarket.p2p.sdk.STEAM_ID
import com.dmarket.p2p.sdk.node.NodeModules
import com.dmarket.p2p.sdk.steamToken
import com.dmarket.p2p.tracker.adapter.host.SystemClock
import com.dmarket.p2p.tracker.notary.HostedProofOutcome
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.ProofFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The production executable of this module (a CommonJS bundle that loads `ws` with `require`) run as a confined
 * prover child by a real pool: the dependency grant must cover `ws`, so the child gets past loading and answers the
 * proof request instead of exiting with a permission error on `node_modules/ws/package.json`.
 *
 * The built executable is named by `SDK_NODE_EXECUTABLE`, which this module's test task sets.
 */
class ProverChildGrantTest {
    @Test
    fun the_production_executable_runs_as_a_confined_prover_child() = runTest(timeout = 60.seconds) {
        val env: dynamic = NodeModules.process.env
        val script = env.SDK_NODE_EXECUTABLE as? String
        assertNotNull(script, "SDK_NODE_EXECUTABLE must name the built production executable")
        val output = StringBuilder()
        val assets = NodeModules.path.join(js("require('node:os')").tmpdir() as String, "no-such-assets")
        val pool = ProverPoolHost(
            script,
            listOf(PROVER_CHILD_ARG),
            ProverSettings(notaryUrl = "ws://127.0.0.1:9/", threadCount = 1, assetsDir = assets),
            SystemClock(),
            size = 1,
            onLine = { _, _, line -> output.appendLine(line) },
        )
        try {
            val proof = HostedProofRequest(
                NotaryProofRequest(dealId = "deal-1", subjectSteamId = STEAM_ID, steamOfferId = "5550001", kind = "TRADE_OFFER"),
                steamAccessToken = steamToken(exp = Clock.System.now() + 2.hours),
                steamSessionId = "0123456789abcdef01234567",
            )
            val outcome = withContext(Dispatchers.Default) { pool.prove("sdk", null, proof, { NotaryUpgradeHeaders(emptyMap()) }) }
            assertTrue(!output.contains("ERR_ACCESS_DENIED"), "the confined executable was denied a read: $output")
            val failure = (outcome as? HostedProofOutcome.Failed)?.failure
            assertTrue(failure !is ProofFailure.ProverKilled, "the child died instead of answering: $failure $output")
        } finally {
            pool.close()
        }
    }
}
