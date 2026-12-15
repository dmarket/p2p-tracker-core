package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.PoolProofScheduler
import com.dmarket.p2p.headless.STEAM_ID
import com.dmarket.p2p.headless.TestClock
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.headless.node.tempDir
import com.dmarket.p2p.headless.steamToken
import com.dmarket.p2p.tracker.loop.ProofOutcome
import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.loop.ProofSession
import com.dmarket.p2p.tracker.model.DealId
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.notary.HostedProofOutcome
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.NotaryUpgradeSigner
import com.dmarket.p2p.tracker.notary.ProofFailure
import com.dmarket.p2p.tracker.notary.ProvenReadKind
import com.dmarket.p2p.tracker.notary.proofWithdrawn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The process-wide prover pool against a fake child script: never more than `size` prover processes (idle included),
 * slots in deadline order, no failure from waiting, one backoff per pool, per-account cancel, dropped deals, a child
 * bound to one account, a scrubbed environment and a permission-model spawn.
 *
 * The fake child's behaviour comes from the deal id: `slow-*` never answers, `mid-*` answers after 400 ms, any other
 * after 50 ms. Each child reports over IPC ([ProverPoolHost.onChildMessage]) that it started, the deals and accounts
 * (Steam session ids) it served, and what it saw: it runs under the permission model, which lets it write no file.
 */
class ProverPoolHostTest {
    private val clock = TestClock()
    private val upgrade =
        NotaryUpgradeSigner { NotaryUpgradeHeaders(mapOf("X-Api-Key" to "k", "X-Sign-Date" to "1", "X-Request-Sign" to "s")) }
    private val pools = mutableListOf<ProverPoolHost>()
    private val sampled = mutableListOf<Int>()

    /** What the fake children reported, in the order it arrived. */
    private val reports = mutableListOf<Report>()

    private class Report(val pid: String, val kind: String, val value: String)

    @AfterTest
    fun closePools() {
        pools.forEach { it.close() }
    }

    private suspend fun pool(
        mode: String = "normal",
        size: Int = 4,
        proofsPerChild: Int = 1,
        connectMs: Long = 5_000,
        sessionMs: Long = 5_000,
        assetsDir: String = "/nowhere",
        dir: String? = null,
        pacing: UpgradePacing = UpgradePacing.NONE,
    ): ProverPoolHost {
        val dir = dir ?: tempDir()
        // The script in a directory of its own: the child may read its script's directory (the package it ships in),
        // and `dir` holds what it must not read or write.
        val script = join(tempDir(), "fake-prover.js")
        nodeFs.promises.writeFile(script, FAKE_CHILD).unsafeCast<Promise<Any?>>().await()
        return ProverPoolHost(
            script = script,
            args = listOf(mode, dir),
            settings = ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 2, assetsDir = assetsDir),
            clock = clock,
            size = size,
            limits = ProverLimits(
                connectDeadline = connectMs.milliseconds,
                sessionDeadline = sessionMs.milliseconds,
                proofsPerChild = proofsPerChild,
                exitGrace = 300.milliseconds,
            ),
            pacing = pacing,
        ).also {
            it.onChildMessage = ::collect
            pools += it
        }
    }

    private fun collect(pid: String, text: String) {
        val message: dynamic = runCatching { JSON.parse<dynamic>(text) }.getOrNull() ?: return
        if (message.type != "observe") return
        reports += Report(pid, message.kind as String, message.value as String)
    }

    private fun reported(kind: String): List<Report> = reports.filter { it.kind == kind }

    /** The pids of the children that started. */
    private fun pids(): List<String> = reported("started").map { it.pid }.distinct()

    /** The deals proofs were started for, in order. */
    private fun order(): List<String> = reported("served").map { it.value.substringBefore(' ') }

    /** The accounts (Steam session ids) the child [pid] served. */
    private fun served(pid: String): Set<String> = reported("served").filter { it.pid == pid }.map { it.value.substringAfter(' ') }.toSet()

    /** What the children reported of [kind], as one text. */
    private fun seen(kind: String): String = reported(kind).joinToString("\n") { it.value }

    private fun proof(
        deal: String,
        account: String = "acct-a",
        read: ProvenReadKind = ProvenReadKind.TRADE_OFFER,
        refuseAtGrant: (() -> ProofFailure?)? = null,
    ) = HostedProofRequest(
        NotaryProofRequest(dealId = deal, subjectSteamId = STEAM_ID, steamOfferId = "555", kind = read.name),
        steamAccessToken = steamToken(),
        steamSessionId = account,
        refuseAtGrant = refuseAtGrant,
    )

    private fun alive(pid: String): Boolean = try {
        nodeProcess.kill(pid.toInt(), 0)
        true
    } catch (_: Throwable) {
        false
    }

    private suspend fun until(what: String, check: () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(8_000) { while (!check()) delay(20) }
        } catch (e: Throwable) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    private fun assertCancelled(outcome: HostedProofOutcome) {
        assertEquals(ProofFailure.NotStarted(PROOF_CANCELLED_DETAIL), assertIs<HostedProofOutcome.Failed>(outcome).failure)
    }

    @Test
    fun size_4_with_20_requests_never_has_more_than_4_prover_processes_idle_included_and_all_prove() = runTest {
        val pool = pool(size = 4, proofsPerChild = 3)
        withContext(Dispatchers.Default) {
            val all = (1..20).map { n -> async { pool.prove("acct-${n % 5}", 1_000L + n, proof("deal-$n", "acct-${n % 5}"), upgrade) } }
            val sampler = async {
                while (all.any { !it.isCompleted }) {
                    sampled += pids().count { alive(it) }
                    delay(5)
                }
            }
            all.forEach { assertIs<HostedProofOutcome.Proved>(withTimeout(20_000) { it.await() }) }
            sampler.await()
        }
        assertTrue(sampled.isNotEmpty())
        assertTrue(sampled.max() <= 4, "prover processes alive at once: ${sampled.max()}")
        assertTrue(pool.liveChildren <= 4)
    }

    @Test
    fun two_axes_of_one_deal_and_kind_are_two_requests_each_asked_at_grant_and_withdrawn_alone() = runTest {
        val pool = pool(size = 1)
        withContext(Dispatchers.Default) {
            val first = async { pool.prove("acct-a", 1_000, proof("mid-0"), upgrade) }
            until("the first proof to hold the slot") { "mid-0" in order() }
            // Two Status requests of one deal on the two axes, queued behind it: one is refused at grant, one withdrawn.
            val refused = ProofFailure.NotStarted("refused at grant")
            val offer = async { pool.prove("acct-a", 2_000, proof("deal-1", refuseAtGrant = { refused }), upgrade) }
            val history = async { pool.prove("acct-a", 3_000, proof("deal-1", read = ProvenReadKind.TRADE_STATUS), upgrade) }
            val withdrawn = async { pool.prove("acct-a", 4_000, proof("deal-1", read = ProvenReadKind.PLAYER_SUMMARIES), upgrade) }
            until("the three to be queued") { pool.requests().count { it.dealId == "deal-1" } == 3 }
            withdrawn.cancel()

            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { first.await() })
            assertEquals(refused, assertIs<HostedProofOutcome.Failed>(withTimeout(10_000) { offer.await() }).failure)
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { history.await() }, "the other axis is its own request")
        }
        assertEquals(listOf("mid-0", "deal-1"), order(), "only the history proof of deal-1 ran")
    }

    @Test
    fun a_request_its_scheduler_withdraws_at_grant_starts_no_prover_and_reaches_the_host_as_no_failure() = runTest {
        val pool = pool(size = 1)
        val heard = mutableListOf<Pair<String, ProofFailure?>>()
        val host = PooledProofHost(pool, "acct-a", onOutcome = { deal, failure -> heard += deal to failure })
        val withdrawn = proofWithdrawn()
        val scheduled = ProofRequestContext.refusingAtGrant(ProofRequestKind.Status, deadlineMs = 1_000, refuseAtGrant = { withdrawn })
        val outcome = withContext(Dispatchers.Default + scheduled) {
            withTimeout(10_000) { host.prove(proof("deal-1", refuseAtGrant = { scheduled.refuseAtGrant() }), upgrade) }
        }

        assertEquals(withdrawn, assertIs<HostedProofOutcome.Failed>(outcome).failure)
        assertTrue(heard.isEmpty(), "the host's onProofOutcome hears no failure: $heard")
        assertTrue(pids().isEmpty(), "no prover process was started")
    }

    @Test
    fun the_loops_scheduler_withdraws_one_request_through_the_pooled_host_and_the_pool_leaves_its_sibling() = runTest {
        val pool = pool(size = 1)
        val host = PooledProofHost(pool, "acct-a")
        val told = mutableMapOf<String, MutableList<ProofOutcome>>()

        /** A loop session whose proof goes to the pooled host, as HostedNotaryProver hands it over. */
        fun session(name: String, read: ProvenReadKind) = object : ProofSession {
            override suspend fun prove(): ProofSubmission = when (val outcome = host.prove(proof("deal-1", read = read), upgrade)) {
                is HostedProofOutcome.Proved -> ProofSubmission(DealId("deal-1"), outcome.presentation)
                is HostedProofOutcome.Failed -> error(outcome.failure.summary)
            }

            override fun onOutcome(outcome: ProofOutcome) {
                told.getOrPut(name) { mutableListOf() } += outcome
            }
        }
        withContext(Dispatchers.Default) {
            val blocker = async { pool.prove("acct-a", 1_000, proof("mid-0"), upgrade) }
            until("the slot to be taken") { "mid-0" in order() }
            val scheduler = PoolProofScheduler(this, queued = { 0 })
            val offer = session("offer", ProvenReadKind.TRADE_OFFER)
            scheduler.request(DealId("deal-1"), ProofRequestKind.Status, 2_000, offer)
            scheduler.request(DealId("deal-1"), ProofRequestKind.Status, 3_000, session("history", ProvenReadKind.TRADE_STATUS))
            until("both requests to be queued") { pool.requests().count { it.dealId == "deal-1" } == 2 }

            assertFalse(scheduler.withdraw(DealId("deal-1"), offer), "one request dropped, not the deal")
            until("the withdrawn request to leave the pool") { pool.requests().count { it.dealId == "deal-1" } == 1 }
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { blocker.await() })
            until("the history proof to be told") { told["history"] != null }
        }
        assertEquals(null, told["offer"], "a withdrawn request is never told")
        assertIs<ProofOutcome.Proved>(told.getValue("history").single())
        assertEquals(listOf("mid-0", "deal-1"), order(), "deal-1 was proved once, for history")
    }

    @Test
    fun slots_go_out_in_the_order_of_the_deals_deadlines() = runTest {
        val pool = pool(size = 1)
        withContext(Dispatchers.Default) {
            val first = async { pool.prove("acct-a", 10_000, proof("mid-0"), upgrade) }
            until("the first proof to hold the slot") { "mid-0" in order() }
            val late = async { pool.prove("acct-a", 3_000, proof("deal-3000"), upgrade) }
            val early = async { pool.prove("acct-a", 1_000, proof("deal-1000"), upgrade) }
            val middle = async { pool.prove("acct-a", 2_000, proof("deal-2000"), upgrade) }
            listOf(first, late, early, middle).forEach { assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { it.await() }) }
        }
        assertEquals(listOf("mid-0", "deal-1000", "deal-2000", "deal-3000"), order())
    }

    @Test
    fun time_waiting_for_a_slot_never_fails_a_request_even_past_both_deadlines() = runTest {
        // connect 500 + session 500 = 1 s; the fourth request waits about 1.2 s for its slot.
        val pool = pool(size = 1, connectMs = 500, sessionMs = 500)
        val outcomes = withContext(Dispatchers.Default) {
            (1..4).map { n -> async { pool.prove("acct-a", 1_000L + n, proof("mid-$n"), upgrade) } }
                .map { withTimeout(15_000) { it.await() } }
        }
        outcomes.forEach { assertIs<HostedProofOutcome.Proved>(it, "a wait for a slot failed a proof: $it") }
    }

    @Test
    fun cancelling_an_account_kills_its_running_child_frees_the_slot_and_cancels_its_queued_requests() = runTest {
        val pool = pool(size = 1)
        withContext(Dispatchers.Default) {
            val running = async { pool.prove("acct-a", 1_000, proof("slow-1", "acct-a"), upgrade) }
            until("the slow proof to start") { pids().isNotEmpty() && "slow-1" in order() }
            val victim = pids().single()
            val queuedSame = async { pool.prove("acct-a", 2_000, proof("deal-a2", "acct-a"), upgrade) }
            val other = async { pool.prove("acct-b", 5_000, proof("deal-b1", "acct-b"), upgrade) }
            delay(100)

            withTimeout(5_000) { pool.cancelAccount("acct-a") }

            assertCancelled(withTimeout(5_000) { running.await() })
            assertCancelled(withTimeout(5_000) { queuedSame.await() })
            assertFalse(alive(victim), "the cancelled account's prover process is still running")
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { other.await() }, "the freed slot goes to the next account")
        }
    }

    @Test
    fun one_deal_asked_for_status_and_hold_expiry_is_two_requests_each_with_its_own_kind_and_outcome() = runTest {
        val pool = pool(size = 1)
        withContext(Dispatchers.Default) {
            val running = async { pool.prove("acct-a", 1_000, proof("slow-1", "acct-a"), upgrade) }
            until("the slow proof to start") { "slow-1" in order() }
            val status = async { pool.prove("acct-b", 5_000, proof("deal-b1", "acct-b"), upgrade, ProofKind.Status) }
            val hold = async { pool.prove("acct-b", 3_000, proof("deal-b1", "acct-b"), upgrade, ProofKind.HoldExpiry) }
            val again = async { pool.prove("acct-b", 3_000, proof("deal-b1", "acct-b"), upgrade, ProofKind.HoldExpiry) }
            delay(100)

            val queued = pool.requests().filter { it.accountLabel == "acct-b" }
            assertEquals(listOf(ProofKind.HoldExpiry, ProofKind.Status), queued.map { it.kind }, "two requests, earliest deadline first")
            assertEquals(listOf(3_000L, 5_000L), queued.map { it.deadlineMs })

            pool.cancelAccount("acct-a")
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { hold.await() })
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { again.await() }, "the repeated request shares the outcome")
            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { status.await() })
            running.await()
        }
    }

    @Test
    fun cancelling_an_account_with_nothing_queued_resolves_at_once() = runTest {
        pool().cancelAccount("nobody")
    }

    @Test
    fun a_notary_refusal_backs_the_pool_off_once_and_the_requests_stay_queued() = runTest {
        val pool = pool(mode = "refuse-503", size = 1)
        val results = withContext(Dispatchers.Default) {
            var attemptsFailed = 0
            val three = (1..3).map { n ->
                async { pool.prove("acct-$n", 1_000L + n, proof("deal-$n", "acct-$n"), upgrade, onAttemptFailed = { attemptsFailed++ }) }
            }
            delay(1_000)
            assertEquals(1, pool.forks, "three trackers' requests meet one backoff window, not three refusals")
            assertEquals(1, attemptsFailed, "the notary's refusal is a failed attempt for the request it refused")
            assertTrue(three.none { it.isCompleted }, "a refused request stays queued and is retried, not dropped")
            pool.close()
            three.map { withTimeout(5_000) { it.await() } }
        }
        results.forEach { assertCancelled(it) }
    }

    @Test
    fun a_deal_that_leaves_active_tracking_leaves_the_queue() = runTest {
        val pool = pool(size = 1)
        withContext(Dispatchers.Default) {
            val running = async { pool.prove("acct-a", 1_000, proof("slow-1"), upgrade) }
            delay(300)
            val queued = async { pool.prove("acct-a", 2_000, proof("deal-gone"), upgrade) }
            delay(100)

            pool.dropDeal("acct-a", "deal-gone")

            assertCancelled(withTimeout(5_000) { queued.await() })
            assertTrue(running.isActive)
        }
    }

    @Test
    fun an_idle_child_killed_externally_is_gone_from_the_live_table_before_the_next_grant() = runTest {
        val pool = pool(size = 1, proofsPerChild = 3)
        withContext(Dispatchers.Default) {
            assertIs<HostedProofOutcome.Proved>(pool.prove("acct-a", 1_000, proof("deal-1"), upgrade))
            assertEquals(1, pool.liveChildren)
            nodeProcess.kill(pids().single().toInt(), "SIGKILL")
            until("the dead idle child to leave the live table") { pool.liveChildren == 0 }

            assertIs<HostedProofOutcome.Proved>(withTimeout(10_000) { pool.prove("acct-a", 1_000, proof("deal-2"), upgrade) })
            assertEquals(2, pool.forks)
        }
    }

    @Test
    fun a_child_serves_one_account_only_and_the_process_count_stays_within_size() = runTest {
        val pool = pool(size = 2, proofsPerChild = 3)
        withContext(Dispatchers.Default) {
            for ((n, account) in listOf("acct-a", "acct-b", "acct-a", "acct-b", "acct-a").withIndex()) {
                assertIs<HostedProofOutcome.Proved>(pool.prove(account, 1_000L + n, proof("deal-$n", account), upgrade))
                assertTrue(pool.liveChildren <= 2)
            }
        }
        val served = pids().map(::served)
        assertTrue(served.isNotEmpty())
        assertTrue(served.all { it.size == 1 }, "a prover child served two accounts: $served")
    }

    @Test
    fun the_child_env_carries_no_proxy_variable_while_the_parent_has_all_of_them() = runTest {
        val names = listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NODE_USE_ENV_PROXY", "http_proxy", "https_proxy", "all_proxy")
        names.forEach { nodeProcess.env[it] = "http://203.0.113.9:3128" }
        try {
            val pool = pool()
            withContext(Dispatchers.Default) { assertIs<HostedProofOutcome.Proved>(pool.prove("acct-a", 1_000, proof("deal-1"), upgrade)) }
        } finally {
            names.forEach { js("delete process.env[it]") }
        }
        val seen = seen("env")
        assertTrue(seen.isNotEmpty(), "the child reported no environment")
        names.forEach { assertFalse(it in seen, "the child env carries $it: $seen") }
    }

    @Test
    fun a_child_is_spawned_under_the_permission_model_reading_only_the_assets_and_writing_nothing() = runTest {
        // Real paths, as the grant is: on macOS tmp is /var -> /private/var, and a read by the unresolved path would be
        // refused whatever the grant says, so the test would check nothing there that it checks on Linux.
        val dir = realPath(tempDir())
        val assets = realPath(tempDir())
        nodeFs.writeFileSync(join(dir, "secret"), "the SDK's config")
        nodeFs.writeFileSync(join(assets, "glue.js"), "// the prover's glue")
        val pool = pool(dir = dir, assetsDir = assets)
        withContext(Dispatchers.Default) { assertIs<HostedProofOutcome.Proved>(pool.prove("acct-a", 1_000, proof("deal-1"), upgrade)) }
        val flags = JSON.parse<Array<String>>(seen("execArgv")).toList()
        assertTrue("--permission" in flags || "--experimental-permission" in flags, "no permission model: $flags")
        assertTrue(flags.any { it.startsWith("--allow-fs-read=") && assets in it }, "assets not readable: $flags")
        assertTrue(flags.none { it.startsWith("--allow-fs-write") }, "a child may write: $flags")
        assertTrue(flags.none { it.startsWith("--allow-child-process") }, "a child may spawn processes: $flags")
        assertFalse(nodeFs.existsSync(join(dir, "forbidden-write")) == true, "the child wrote a file")
        assertTrue(seen("write").startsWith("refused:ERR_ACCESS_DENIED"), "the write was not refused: ${seen("write")}")
        assertTrue(seen("read").startsWith("refused:ERR_ACCESS_DENIED"), "a file outside the assets was read: ${seen("read")}")
        assertEquals("read", seen("assets"), "the assets were not readable")
    }

    @Test
    fun a_call_after_close_is_refused_as_an_unknown_pool() = runTest {
        val pool = pool()
        pool.close()
        val refused = runCatching { pool.prove("acct-a", 1_000, proof("deal-1"), upgrade) }
        assertTrue(refused.exceptionOrNull()?.message == "unknown prover pool", "got $refused")
    }

    /** A signer that numbers each account's signatures (`X-Sign-Date`) and records when each was made. */
    private class RecordingSigner {
        val signedAtMs = mutableListOf<Pair<String, Double>>()

        fun forAccount(account: String) = NotaryUpgradeSigner {
            signedAtMs += account to (js("performance.now()") as Double)
            val count = signedAtMs.count { it.first == account }
            NotaryUpgradeHeaders(mapOf("X-Api-Key" to account, "X-Sign-Date" to count.toString(), "X-Request-Sign" to "s"))
        }

        fun of(account: String): List<Double> = signedAtMs.filter { it.first == account }.map { it.second }
    }

    @Test
    fun one_account_with_four_slots_signs_its_upgrades_at_least_2_1_s_apart_and_another_account_is_not_held_by_it() = runTest {
        val pool = pool(size = 4, pacing = UpgradePacing())
        val signer = RecordingSigner()
        val outcomes = withContext(Dispatchers.Default) {
            val a = (1..4).map { n -> async { pool.prove("acct-a", 1_000L + n, proof("deal-$n", "acct-a"), signer.forAccount("acct-a")) } }
            delay(300)
            val b = async { pool.prove("acct-b", 1_000L, proof("deal-b", "acct-b"), signer.forAccount("acct-b")) }
            withTimeout(20_000) { (a + b).map { it.await() } }
        }
        outcomes.forEach { assertIs<HostedProofOutcome.Proved>(it) }
        val a = signer.of("acct-a")
        assertEquals(4, a.size)
        a.zipWithNext().forEach { (x, y) -> assertTrue(y - x >= 2_050, "acct-a's upgrades ${a.map { it.toLong() }} are under 2.1 s apart") }
        // Kong's windows: at most 3 in any second, at most 30 in any minute.
        for (start in a) {
            assertTrue(a.count { it >= start && it < start + 1_000 } <= 3)
            assertTrue(a.count { it >= start && it < start + 60_000 } <= 30)
        }
        val b = signer.of("acct-b").single()
        assertTrue(b < a.last(), "acct-b signed without waiting behind acct-a's pacing")
    }

    @Test
    fun an_upgrade_refused_429_waits_for_its_account_then_longer_when_repeated_and_never_backs_the_pool_off() = runTest {
        val pacing = UpgradePacing(spacing = 0.milliseconds, refusedWait = 1_000.milliseconds, repeatedRefusedWait = 3_000.milliseconds)
        val pool = pool(mode = "refuse-429-twice", size = 2, pacing = pacing)
        val signer = RecordingSigner()
        var attemptsFailed = 0
        val outcome = withContext(Dispatchers.Default) {
            val a = async {
                pool.prove("acct-a", 1_000L, proof("deal-a", "acct-a"), signer.forAccount("acct-a"), onAttemptFailed = { attemptsFailed++ })
            }
            until("the first 429") { signer.of("acct-a").size >= 1 && reported("asked").size >= 1 }
            delay(200)
            assertEquals(null, pool.notaryBackoffUntilMs(), "a 429 is the account's wait, not the pool's")
            assertEquals(1, reported("asked").size, "the slot was not granted again at once")
            // Another account is not held by acct-a's wait.
            val b = async { pool.prove("acct-b", 2_000L, proof("deal-b", "acct-b"), signer.forAccount("acct-b")) }
            assertIs<HostedProofOutcome.Proved>(withTimeout(5_000) { b.await() })
            withTimeout(15_000) { a.await() }
        }
        // Retried by the pool, not answered as a failure: the tracker's notary breaker never hears of it.
        assertIs<HostedProofOutcome.Proved>(outcome)
        val a = signer.of("acct-a")
        assertEquals(3, a.size, "two refused, the third proved: ${a.map { it.toLong() }}")
        assertTrue(a[1] - a[0] >= 950, "the first 429 waits 1 s: ${a.map { it.toLong() }}")
        assertTrue(a[2] - a[1] >= 2_950, "a 429 again within a minute waits longer: ${a.map { it.toLong() }}")
        assertEquals(0, attemptsFailed, "a 429 is a wait, not a failed attempt: the report keeps waiting for the proof")
    }

    /** A signer for one account whose key may be swapped, as a key push does; the key's name goes as `X-Api-Key`. */
    private class SwappableKey(var key: String) {
        var signed = 0
        val signer = NotaryUpgradeSigner {
            signed++
            NotaryUpgradeHeaders(mapOf("X-Api-Key" to key, "X-Sign-Date" to "1", "X-Request-Sign" to "s"))
        }
    }

    @Test
    fun one_accounts_revoked_key_holds_back_only_that_account_and_a_new_key_lets_it_prove() = runTest {
        val pool = pool(mode = "refuse-401-revoked", size = 1)
        val a = SwappableKey("revoked-a")
        val b = SwappableKey("key-b")
        withContext(Dispatchers.Default) {
            // A is overdue, so it sorts first every time; B's deal is due later.
            var attemptsFailed = 0
            val proofA = async { pool.prove("acct-a", 0L, proof("deal-a", "acct-a"), a.signer, onAttemptFailed = { attemptsFailed++ }) }
            until("A's first 401") { a.signed >= 1 }
            val proofB = async { pool.prove("acct-b", 60_000L, proof("deal-b", "acct-b"), b.signer) }
            assertIs<HostedProofOutcome.Proved>(withTimeout(5_000) { proofB.await() }, "B proves while A's key is refused")
            assertEquals(null, pool.notaryBackoffUntilMs(), "one account's 401 is not the pool's backoff")
            assertFalse(proofA.isCompleted, "A's request waits, it is not dropped")
            delay(1_000)
            assertEquals(1, a.signed, "A is not granted again inside its own wait")
            assertEquals(0, attemptsFailed, "the key's wait is not a failed attempt")

            // A new key for A: its wait is lifted and it proves.
            a.key = "key-a"
            pool.keyChanged("acct-a")
            assertIs<HostedProofOutcome.Proved>(withTimeout(5_000) { proofA.await() })
        }
    }

    @Test
    fun a_401_on_two_accounts_before_any_proof_comes_back_is_the_pools_backoff() = runTest {
        // A skewed host clock fails every account's signature alike: not one account's key, so the whole pool waits.
        val pool = pool(mode = "refuse-401-revoked", size = 1)
        val a = SwappableKey("revoked-a")
        val b = SwappableKey("revoked-b")
        withContext(Dispatchers.Default) {
            val proofA = async { pool.prove("acct-a", 0L, proof("deal-a", "acct-a"), a.signer) }
            val proofB = async { pool.prove("acct-b", 1L, proof("deal-b", "acct-b"), b.signer) }
            until("both refused") { a.signed >= 1 && b.signed >= 1 }
            delay(200)
            assertTrue(pool.notaryBackoffUntilMs() != null, "a 401 on every account backs the pool off")
            pool.close()
            listOf(proofA, proofB).forEach { assertCancelled(withTimeout(5_000) { it.await() }) }
        }
    }

    private companion object {
        const val FAKE_CHILD = """
            const fs = require('fs');
            const path = require('path');
            const [mode, dir] = process.argv.slice(2);
            const observe = (kind, value) => process.send(JSON.stringify({ type: 'observe', kind, value }));
            const attempt = (what) => { try { what(); return 'done'; } catch (e) { return 'refused:' + e.code; } };
            observe('started', String(process.pid));
            observe('env', JSON.stringify(Object.keys(process.env)));
            observe('execArgv', JSON.stringify(process.execArgv));
            observe('write', attempt(() => fs.writeFileSync(path.join(dir, 'forbidden-write'), 'x')));
            observe('read', attempt(() => fs.readFileSync(path.join(dir, 'secret'))));
            process.on('message', (raw) => {
              const msg = JSON.parse(raw);
              if (msg.type === 'prove') {
                const deal = msg.request.dealId;
                observe('assets', attempt(() => fs.readFileSync(path.join(msg.settings.assetsDir, 'glue.js'))) === 'done' ? 'read' : 'refused');
                observe('served', deal + ' ' + msg.steamSessionId);
                if (mode === 'refuse-429-twice') observe('asked', deal);
                if (mode === 'refuse-503') {
                  process.send(JSON.stringify({ type: 'failed', id: msg.id, failure: { type: 'upgrade_refused', status: 503 } }));
                  return;
                }
                if (deal.startsWith('slow-')) return;
                const delay = deal.startsWith('mid-') ? 400 : 50;
                setTimeout(() => process.send(JSON.stringify({ type: 'headers_wanted', id: msg.id })), delay);
              } else if (msg.type === 'headers') {
                // A revoked key: the notary refuses every upgrade signed with the key named 'revoked'.
                if (mode === 'refuse-401-revoked' && String(msg.headers['X-Api-Key']).startsWith('revoked')) {
                  process.send(JSON.stringify({ type: 'failed', id: msg.id, failure: { type: 'upgrade_refused', status: 401 } }));
                  return;
                }
                // The signer numbers each account's signatures: Kong answers acct-a's first two upgrades 429.
                if (mode === 'refuse-429-twice' && msg.headers['X-Api-Key'] === 'acct-a' && Number(msg.headers['X-Sign-Date']) <= 2) {
                  process.send(JSON.stringify({ type: 'failed', id: msg.id, failure: { type: 'upgrade_refused', status: 429 } }));
                  return;
                }
                process.send(JSON.stringify({ type: 'proved', id: msg.id, presentation: 'cHJvb2Y=:' + process.pid }));
              }
            });
            process.on('disconnect', () => process.exit(0));
        """
    }
}
