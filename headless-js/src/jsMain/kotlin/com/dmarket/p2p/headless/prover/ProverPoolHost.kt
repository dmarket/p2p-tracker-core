package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.loop.ProofRequestKind
import com.dmarket.p2p.tracker.net.STEAM_PROXY_MISSING_DETAIL
import com.dmarket.p2p.tracker.notary.HostedProofOutcome
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.IssuanceMode
import com.dmarket.p2p.tracker.notary.KillCause
import com.dmarket.p2p.tracker.notary.NotaryUpgradeSigner
import com.dmarket.p2p.tracker.notary.ProofFailure
import com.dmarket.p2p.tracker.notary.isWithdrawal
import com.dmarket.p2p.tracker.port.host.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** The detail of the [ProofFailure.NotStarted] a cancelled request ends with: its account was removed, its deal dropped, or the pool closed. */
const val PROOF_CANCELLED_DETAIL: String = "the proof was cancelled"

/**
 * What the pool tells its host about a request, for the host to put in its events. Carries no credential.
 *
 * @property accountLabel the account the request is for.
 */
sealed interface PoolEvent {
    val accountLabel: String
    val dealId: String

    /** The request entered the queue at [position] (1-based). */
    data class Queued(
        override val accountLabel: String,
        override val dealId: String,
        val kind: ProofKind,
        val deadlineMs: Long?,
        val position: Int?,
    ) : PoolEvent

    /** The request was granted a slot after waiting [waitedMs]. */
    data class Started(override val accountLabel: String, override val dealId: String, val waitedMs: Long) : PoolEvent

    /** The request was dropped ([running]: its proof was running and its prover process was killed). */
    data class Cancelled(override val accountLabel: String, override val dealId: String, val running: Boolean) : PoolEvent
}

/** What a call on a closed pool is refused with. */
internal const val UNKNOWN_PROVER_POOL: String = "unknown prover pool"

/**
 * The one place that spawns prover processes for a process: every tracker's proofs go through one pool of [size] slots.
 *
 * - **P1** never more than [size] prover processes exist, idle ones and ones still ending included: a process is
 *   spawned only when fewer than [size] live, and a slot taken back from an idle child is free once that child is gone.
 * - **P3** a request waits in a [ProofQueue] (earliest deadline first); waiting never fails, kills or times it out.
 *   [ProverLimits.connectDeadline] and [ProverLimits.sessionDeadline] start when the slot is granted.
 * - **P5** a notary refusal or a killed prover backs the notary off once for the whole pool ([ProverBackoff]); the
 *   request stays queued and is tried again when the wait is over. A request leaves the queue only by its proof, a
 *   failure that retrying cannot mend, [cancelAccount], [dropDeal] (its deal left active tracking, so no request stays
 *   for good) or [close].
 * - **S8** a child is bound to one account: an idle child serves only the account its last proof was for; a grant for
 *   another account ends it and spawns a fresh one within [size]. Nothing of one account reaches another's proof.
 * - **P8** the child's environment is [env] (see [minimalProverEnv]): never a proxy variable.
 *
 * A request carries its own Steam token, session and proxy; the host hands each proof those of the requesting tracker
 * only. [HostedProofRequest.refuseAtGrant] is asked when a slot is granted, before any process is started or reused.
 *
 * Single-threaded like the rest of the Node runtime: nothing here suspends between reading and changing its tables.
 *
 * @param confineChildren spawn each child under Node's permission model ([proverPermissionArgs]): it reads only its
 *   script's directory, [ProverSettings.assetsDir] and the package root of each dependency the script imports, writes
 *   nothing and spawns no process. The grant is worked out here, once: a dependency that is not installed throws
 *   "prover files not found". No production path turns it off.
 */
class ProverPoolHost(
    private val script: String,
    private val args: List<String>,
    private val settings: ProverSettings,
    private val clock: Clock,
    val size: Int,
    private val limits: ProverLimits = ProverLimits(),
    private val env: Map<String, String> = minimalProverEnv(),
    private val confineChildren: Boolean = true,
    private val onLine: (pid: String, stream: String, line: String) -> Unit = { _, _, _ -> },
    private val onNotice: (message: String, warning: Boolean, fields: List<Pair<String, String?>>) -> Unit = { _, _, _ -> },
    private val onEvent: (PoolEvent) -> Unit = {},
    private val pacing: UpgradePacing = UpgradePacing(),
) {
    init {
        require(size in 1..MAX_SIZE) { "the prover pool size must be 1..$MAX_SIZE, was $size" }
    }

    private class Waiter(
        val label: String,
        val kind: ProofKind,
        val deadlineMs: Long?,
        val proof: HostedProofRequest,
        val upgrade: NotaryUpgradeSigner,
        val onStarted: () -> Unit,
        val onFailing: (ProofFailure) -> Unit,
        val onAttemptFailed: () -> Unit,
    ) {
        /** Retries kept failing past the deadline: said once, the request stays held. */
        var failing = false
        val dealId: String get() = proof.request.dealId

        /** The Steam read the proof is of: its axis, so two axes of one deal and kind are two requests. */
        val read: String get() = proof.request.kind
        val key: WaiterKey get() = WaiterKey(label, dealId, kind, read)
        val result = CompletableDeferred<HostedProofOutcome>()
        var child: PoolChild? = null
    }

    /** One request's identity: account, deal, kind and the Steam read it proves. */
    private data class WaiterKey(val label: String, val dealId: String, val kind: ProofKind, val read: String)

    private class PoolChild(val process: ForkedChild) {
        /** The account of the proof it last served: it serves no other. */
        var label: String? = null
        var running: Waiter? = null
        var retiring = false
        val idle: Boolean get() = running == null && !retiring && !process.gone
    }

    /** The flags every child starts with, resolved when the pool is made so a broken install fails here, not on a proof. */
    private val execArgv = if (confineChildren) proverPermissionArgs(script, settings.assetsDir) else emptyList()

    /** What a child is told: a confined one reads its assets by their resolved path, the only one it was granted. */
    private val childSettings = if (confineChildren) settings.copy(assetsDir = realPath(settings.assetsDir)) else settings

    private val queue = ProofQueue(size) { clock.now().toEpochMilliseconds() }
    private val waiters = mutableMapOf<WaiterKey, Waiter>()
    private val children = mutableListOf<PoolChild>()
    private val backoff = ProverBackoff()
    private val started = TimeSource.Monotonic.markNow()
    private val pacer = UpgradePacer(pacing) { started.elapsedNow() }

    /** A Steam proxy's own wait is one account's: another account's proxy is not at fault. */
    private val proxyBackoffs = mutableMapOf<String, ProverBackoff>()

    /**
     * Per account, the wait after the notary refused its signature (`401`): its key, revoked or rotated, is the likely
     * cause, so the other accounts go on. A `401` on a second account before any proof comes back is the pool's
     * instead ([unauthorizedSinceSuccess]): a skewed host clock fails every account's signature alike.
     */
    private val keyBackoffs = mutableMapOf<String, ProverBackoff>()

    /** The accounts refused `401` since the last proof that came back. */
    private val unauthorizedSinceSuccess = mutableSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var retryTimer: Job? = null
    private var nextProofId = 1
    private var closed = false

    /** Prover processes forked so far; for tests and diagnostics. */
    var forks: Int = 0
        private set

    /** Prover processes that exist now, idle and ending ones included: never above [size]. */
    val liveChildren: Int get() = children.size

    /** The issuance protocol the pool proves with. */
    val mode: IssuanceMode get() = settings.mode

    /** Every request queued, running or failing, in grant order, as the queue sees them now. */
    fun requests(): List<ProofRequest> = queue.requests()

    /** Median duration of the pool's recent proofs; `null` before the first. */
    val recentProofDurationMs: Long? get() = queue.recentProofDurationMs

    /** When the notary's backoff in force ends; `null` when none is. */
    fun notaryBackoffUntilMs(): Long? = backoff.until(clock.now())?.toEpochMilliseconds()

    /** Hears every IPC message a child sends, with its pid: for tests only, never wired to a log. */
    internal var onChildMessage: (pid: String, text: String) -> Unit = { _, _ -> }

    /**
     * Proves [proof] for [accountLabel]: waits for a slot in the order of [deadlineMs] (`null`: last), then runs it.
     * One request stands per ([accountLabel], deal, [kind], the Steam read): a repeated one is answered with the existing
     * request's outcome.
     * A cancelled request ends as [ProofFailure.NotStarted] with [PROOF_CANCELLED_DETAIL]. Cancelling the caller
     * stops the proof and frees the slot. [onStarted] is called each time the request is granted a slot; [onFailing],
     * once, when a retryable failure comes back at or after [deadlineMs]: the request turns [ProofState.Failing], stays
     * queued and keeps being retried; [onAttemptFailed], each time a retryable failure other than a `429` or a `401` comes
     * back and the request is queued again.
     */
    suspend fun prove(
        accountLabel: String,
        deadlineMs: Long?,
        proof: HostedProofRequest,
        upgrade: NotaryUpgradeSigner,
        kind: ProofKind = ProofKind.Status,
        onStarted: () -> Unit = {},
        onFailing: (ProofFailure) -> Unit = {},
        onAttemptFailed: () -> Unit = {},
    ): HostedProofOutcome {
        check(!closed) { UNKNOWN_PROVER_POOL }
        notStarted(accountLabel, proof)?.let { return HostedProofOutcome.Failed(it) }
        val key = WaiterKey(accountLabel, proof.request.dealId, kind, proof.request.kind)
        val waiter = waiters.getOrPut(key) {
            Waiter(accountLabel, kind, deadlineMs, proof, upgrade, onStarted, onFailing, onAttemptFailed).also {
                enqueue(it)
                val queued = queue.requests().firstOrNull { r -> it.key == keyOf(r) }
                onEvent(PoolEvent.Queued(accountLabel, it.dealId, kind, deadlineMs, queued?.position))
            }
        }
        pump()
        try {
            return waiter.result.await()
        } catch (e: CancellationException) {
            abandon(waiter)
            throw e
        }
    }

    /** The reason a proof for [label] cannot be started at all, or `null`. */
    private fun notStarted(label: String, proof: HostedProofRequest): ProofFailure? {
        // A tracker that requires the Steam proxy never has a child dial Steam without one.
        if ((settings.requireSteamProxy || proof.steamProxyRequired) && proof.steamProxy == null) {
            return ProofFailure.NotStarted(STEAM_PROXY_MISSING_DETAIL)
        }
        // The notary dials Steam itself in proxy issuance: the account's proxy cannot carry the proof's Steam leg.
        if (proof.steamProxy != null && settings.mode == IssuanceMode.PROXY) {
            return ProofFailure.NotStarted(PROXY_ISSUANCE_BYPASSES_STEAM_PROXY)
        }
        return proxyBackoffs[label]?.blocked(clock.now())?.let { ProofFailure.NotStarted(it) }
    }

    /**
     * Stops every proof of [accountLabel]: the running child is killed, its queued requests end cancelled, its idle
     * child is ended (its Steam session leaves memory). Resolves when those processes are gone, so the slot is free.
     */
    suspend fun cancelAccount(accountLabel: String) {
        cancelAccountNow(accountLabel).forEach { it.exited.await() }
    }

    /** [cancelAccount] without waiting for the processes to go: returns the processes it killed. */
    internal fun cancelAccountNow(accountLabel: String): List<ForkedChild> {
        val killed = mutableListOf<ForkedChild>()
        waiters.values.filter { it.label == accountLabel }.forEach { waiter ->
            waiter.child?.let { killed += stop(it) }
            drop(waiter)
        }
        children.filter { it.label == accountLabel && it.running == null }.forEach { killed += stop(it) }
        queue.requests().filter { it.accountLabel == accountLabel }.forEach { queue.remove(it.accountLabel, it.dealId) }
        pacer.forget(accountLabel)
        keyBackoffs.remove(accountLabel)
        unauthorizedSinceSuccess.remove(accountLabel)
        pump()
        return killed
    }

    /**
     * The deal left the tracker's active tracking: its request, queued or failing, is dropped as cancelled. A proof
     * already running is left to end.
     */
    fun dropDeal(accountLabel: String, dealId: String) {
        waiters.values.filter { it.label == accountLabel && it.dealId == dealId && it.child == null }.forEach(::drop)
        queue.remove(accountLabel, dealId)
    }

    /** A new key may answer the notary's 401: the next proof may try it. */
    /** [accountLabel] holds a new key: its own `401` wait ends, and so does a pool-wide one a refused key may explain. */
    fun keyChanged(accountLabel: String) {
        keyBackoffs.remove(accountLabel)
        unauthorizedSinceSuccess.remove(accountLabel)
        backoff.keyChanged()
        pump()
    }

    /**
     * [accountLabel] has another Steam proxy, or none: its next proof need not wait for the old one's backoff. A proof
     * of it still running without a proxy is cut: its Steam leg would go direct after the account was pinned to one.
     */
    fun steamProxyChanged(accountLabel: String) {
        proxyBackoffs[accountLabel]?.proxyChanged()
        children.filter { it.label == accountLabel && it.process.provingDirect && !it.process.gone }.forEach {
            it.process.cutForProxy = true
            it.process.kill()
        }
    }

    /** The same proxy got [accountLabel]'s reads through again: its next proof may start, once per run of failures. */
    fun steamProxyRecovered(accountLabel: String) {
        proxyBackoffs[accountLabel]?.proxyRecovered()
    }

    /** Kills every prover process, fails every queued request as cancelled, and refuses later calls. */
    fun close() {
        if (closed) return
        closed = true
        retryTimer?.cancel()
        waiters.values.toList().forEach { drop(it) }
        children.toList().forEach { it.process.kill() }
        children.clear()
        scope.coroutineContext[Job]?.cancel()
    }

    /** Grants slots to queued requests, earliest deadline first, until none is free or the notary's wait is on. */
    private fun pump() {
        if (closed) return
        while (true) {
            // An account waiting out a 429 is passed over; the others are not held back by it.
            val now = clock.now()
            val next = queue.nextToGrant { label -> pacer.refusedFor(label) != null || keyBackoffs[label]?.blocked(now) != null }
            if (next == null) {
                if (queue.nextToGrant() != null) scheduleRetry()
                return
            }
            if (backoff.blocked(clock.now()) != null) {
                scheduleRetry()
                return
            }
            val waiter = waiters[keyOf(next)]
            if (waiter == null) {
                queue.remove(next.accountLabel, next.dealId, next.kind, next.read)
                continue
            }
            val reusable = children.firstOrNull { it.idle && it.label == waiter.label }
            if (reusable == null && children.size >= size) {
                // Full: make room by ending an idle child of another account; its exit pumps again.
                children.firstOrNull { it.idle }?.let(::retire)
                return
            }
            // Checked now that a slot is there: a request may have waited minutes for it.
            waiter.proof.refuseAtGrant?.invoke()?.let { refused ->
                finish(waiter, HostedProofOutcome.Failed(refused))
                continue
            }
            val child = reusable ?: spawn(waiter) ?: continue
            grant(waiter, child)
        }
    }

    private fun spawn(waiter: Waiter): PoolChild? {
        val entry = if (confineChildren) realPath(script) else script
        val process = try {
            forkProverChild(entry, args, env, execArgv, onLine, onNotice, onExit = ::exited, exitGrace = limits.exitGrace) { pid, text ->
                onChildMessage(pid, text)
            }
        } catch (e: Throwable) {
            finish(waiter, HostedProofOutcome.Failed(ProofFailure.Other("the prover could not be started: ${e.message ?: "no detail"}")))
            return null
        }
        forks++
        return PoolChild(process).also { children += it }
    }

    private fun exited(process: ForkedChild) {
        children.removeAll { it.process === process }
        pump()
    }

    private fun enqueue(waiter: Waiter) {
        queue.remove(waiter.label, waiter.dealId, waiter.kind, waiter.read)
        queue.enqueue(waiter.label, waiter.dealId, waiter.kind, waiter.deadlineMs, waiter.read)
    }

    private fun grant(waiter: Waiter, child: PoolChild) {
        val waitedMs =
            queue.requests().firstOrNull { keyOf(it) == waiter.key }
                ?.let { clock.now().toEpochMilliseconds() - it.sinceMs } ?: 0L
        queue.markProving(waiter.label, waiter.dealId, waiter.kind, waiter.read)
        child.label = waiter.label
        child.running = waiter
        waiter.child = child
        onEvent(PoolEvent.Started(waiter.label, waiter.dealId, waitedMs))
        waiter.onStarted()
        scope.launch { run(waiter, child, nextProofId++) }
    }

    private suspend fun run(waiter: Waiter, child: PoolChild, id: Int) {
        val proof = waiter.proof
        val started = TimeSource.Monotonic.markNow()
        val pid = child.process.pid
        onNotice("proof started", false, listOf("dealId" to waiter.dealId, "pid" to pid))
        val outcome = try {
            val proxyRequired = settings.requireSteamProxy || proof.steamProxyRequired
            runProofOnChild(
                child.process,
                id,
                proof,
                waiter.upgrade,
                proxyRequired,
                childSettings,
                limits,
                START_ALLOWANCE,
                beforeSign = { awaitUpgradeTurn(waiter.label) },
            ).scrubbed(proof.steamProxy)
        } catch (e: CancellationException) {
            child.process.kill()
            throw e
        }
        child.running = null
        waiter.child = null
        child.process.provingDirect = false
        val failure = (outcome as? HostedProofOutcome.Failed)?.failure
        if (failure.isRateLimited()) pacer.refused(waiter.label)
        if (failure is ProofFailure.ProverKilled || child.process.gone || child.process.served >= limits.proofsPerChild) retire(child)
        // Cancelled meanwhile: its waiter is already answered and out of the tables.
        if (closed || waiters[waiter.key] !== waiter) {
            pump()
            return
        }
        if (failure == null) {
            backoff.succeeded()
            keyBackoffs.remove(waiter.label)
            unauthorizedSinceSuccess.clear()
            proxyBackoffs[waiter.label]?.succeeded()
            queue.complete(waiter.label, waiter.dealId, waiter.kind, started.elapsedNow().inWholeMilliseconds, waiter.read)
            onNotice("proof made", false, listOf("dealId" to waiter.dealId, "pid" to pid))
            finish(waiter, outcome)
        } else {
            onNotice(
                "proof failed",
                true,
                listOf("dealId" to waiter.dealId, "pid" to pid, "reason" to ProverOutput.redact(failure.summary)),
            )
            backOff(waiter.label, failure, child.process.endedBySdk)
            if (retryable(failure)) retry(waiter, failure) else finish(waiter, outcome)
        }
        pump()
    }

    /**
     * Back in the queue; a failure at or after the deadline turns the request failing, once, and it is retried all the same.
     * A `429` (DMarket's per-account limit) and a `401` (the key's or the clock's wait) are waits, not a failed attempt:
     * the request's report keeps waiting for the proof. Any other retried failure tells the request ([Waiter.onAttemptFailed]).
     */
    private fun retry(waiter: Waiter, failure: ProofFailure) {
        if (!failure.isRateLimited() && !failure.isUnauthorized()) waiter.onAttemptFailed()
        enqueue(waiter)
        val deadline = waiter.deadlineMs
        if (!waiter.failing && deadline != null && clock.now().toEpochMilliseconds() >= deadline) {
            waiter.failing = true
            waiter.onFailing(failure)
        }
        if (waiter.failing) queue.markFailing(waiter.label, waiter.dealId, waiter.kind, waiter.read)
    }

    /**
     * One window for the whole pool: the failures of requests that ran together are one. A proxy's is its account's.
     * A prover the SDK itself ended ([sdkEnded]: after its `error`, a closed channel, a fork that never started) backs
     * nothing off: one child's trouble does not pause every account.
     */
    private fun backOff(label: String, failure: ProofFailure, sdkEnded: Boolean) {
        val now = clock.now()
        when {
            failure is ProofFailure.ProxyUnreachable -> proxyBackoffs.getOrPut(label) { ProverBackoff() }.failed(failure, now)
            failure.isUnauthorized() -> unauthorized(label, failure, now)
            backoff.blocked(now) != null -> Unit
            failure is ProofFailure.ProverKilled && failure.cause == KillCause.EXITED && sdkEnded -> Unit
            failure is ProofFailure.ProverKilled -> if (failure.cause != KillCause.PROXY_PINNED) backoff.proverKilled(failure, now)
            else -> backoff.failed(failure, now)
        }
    }

    /**
     * A `401`: the notary refused the signature. The library has no reason beyond the status, so who it belongs to is
     * told by its spread: on one account it is that account's key, and only that account waits (a request of its past
     * its deadline keeps sorting first, so a pool-wide window would hold every account behind it); on a second account
     * before any proof has come back it is the host's clock or the notary's, and the whole pool waits.
     */
    private fun unauthorized(label: String, failure: ProofFailure, now: Instant) {
        keyBackoffs.getOrPut(label) { ProverBackoff() }.failed(failure, now)
        unauthorizedSinceSuccess += label
        if (unauthorizedSinceSuccess.size >= 2 && backoff.blocked(now) == null) backoff.failed(failure, now)
    }

    /**
     * A failure the notary's or the machine's trouble caused, not this proof's: the request waits and runs again. A
     * prover killed for memory is one; a wedged one (a deadline passed) or one cut for a proxy answers its tracker.
     */
    private fun retryable(failure: ProofFailure): Boolean = when {
        // Kong's per-account limit, not the notary's trouble: the request waits for its account and runs again.
        failure.isRateLimited() -> true
        else -> retryableOtherwise(failure)
    }

    private fun retryableOtherwise(failure: ProofFailure): Boolean = when (failure) {
        is ProofFailure.ProverKilled -> failure.cause == KillCause.OUT_OF_MEMORY
        is ProofFailure.UpgradeRefused, is ProofFailure.SessionClosed, is ProofFailure.NotaryUnreachable ->
            ProverBackoff.waitAfter(failure, 0).let { it != null && it != Duration.INFINITE }
        else -> false
    }

    private fun finish(waiter: Waiter, outcome: HostedProofOutcome) {
        waiters.remove(waiter.key)
        queue.remove(waiter.label, waiter.dealId, waiter.kind, waiter.read)
        waiter.result.complete(outcome)
    }

    /** Ends the request as cancelled and takes it out of the queue; a running child is [stop]ped by the caller. */
    private fun drop(waiter: Waiter) {
        if (!waiter.result.isCompleted) onEvent(PoolEvent.Cancelled(waiter.label, waiter.dealId, running = waiter.child != null))
        finish(waiter, HostedProofOutcome.Failed(ProofFailure.NotStarted(PROOF_CANCELLED_DETAIL)))
    }

    /** The caller gave up on [waiter]: its proof is stopped, its place in the queue freed. */
    private fun abandon(waiter: Waiter) {
        if (waiter.result.isCompleted) return
        waiter.child?.let { stop(it) }
        drop(waiter)
        pump()
    }

    private fun keyOf(request: ProofRequest) = WaiterKey(request.accountLabel, request.dealId, request.kind, request.read)

    private fun stop(child: PoolChild): ForkedChild {
        child.retiring = true
        child.process.kill()
        return child.process
    }

    /** Ends an idle (or finished) child: it leaves the table, and so frees its slot, once it is gone. */
    private fun retire(child: PoolChild) {
        if (child.retiring) return
        child.retiring = true
        child.process.end(limits.exitGrace)
    }

    /** Waits until [label] may sign an upgrade: its spacing since the last, and any 429 it is waiting out. */
    private suspend fun awaitUpgradeTurn(label: String) {
        while (true) delay(pacer.take(label) ?: return)
    }

    private fun scheduleRetry() {
        if (retryTimer?.isActive == true) return
        retryTimer = scope.launch {
            delay(RETRY_POLL_MS)
            // Done waiting: a pump that finds the wait still on must be able to arm the next poll.
            retryTimer = null
            pump()
        }
    }

    private companion object {
        const val MAX_SIZE = 16
        const val RETRY_POLL_MS = 1_000L

        /**
         * Added to the connect deadline of a child's first proof: the process is still starting (Node boots in 100-300 ms,
         * a loaded machine takes longer), which is not the notary's wait the deadline bounds.
         */
        val START_ALLOWANCE = 2.seconds
    }
}

/**
 * One tracker's view of a [ProverPoolHost]: its proofs go to the pool as those of [accountLabel], and the pool's
 * answers are reported to [onOutcome] (`null`: proved), as a [ForkedProofHost] reports its own.
 *
 * @param ownsPool [close] closes the whole pool (the only tracker of a process); otherwise it only stops this account.
 */
class PooledProofHost(
    private val pool: ProverPoolHost,
    private val accountLabel: String,
    private val ownsPool: Boolean = false,
    private val onOutcome: (dealId: String, failure: ProofFailure?) -> Unit = { _, _ -> },
) : NodeProofHost {
    override suspend fun prove(proof: HostedProofRequest, upgrade: NotaryUpgradeSigner): HostedProofOutcome {
        val dealId = proof.request.dealId
        // The scheduler that asked for the proof names its kind and its deal's deadline; without one: a status proof, no deadline.
        val request = coroutineContext[ProofRequestContext]
        val kind = if (request?.kind == ProofRequestKind.HoldExpiry) ProofKind.HoldExpiry else ProofKind.Status
        val outcome = pool.prove(
            accountLabel,
            request?.deadlineMs,
            proof,
            upgrade,
            kind,
            onStarted = { request?.onStarted?.invoke() },
            // Still held: the tracker says so and the host hears the failure, while the request goes on.
            onFailing = { failure ->
                request?.onFailing?.invoke()
                onOutcome(dealId, failure)
            },
            onAttemptFailed = { request?.onAttemptFailed?.invoke() },
        )
        val failure = (outcome as? HostedProofOutcome.Failed)?.failure
        // A request its scheduler withdrew at grant is no failure: the host hears nothing of it.
        if (failure?.isWithdrawal() != true) onOutcome(dealId, failure)
        return outcome
    }

    override fun keyChanged() = pool.keyChanged(accountLabel)

    override fun steamProxyChanged() = pool.steamProxyChanged(accountLabel)

    override fun steamProxyRecovered() = pool.steamProxyRecovered(accountLabel)

    override fun close() {
        if (ownsPool) pool.close() else pool.cancelAccountNow(accountLabel)
    }
}

/** An upgrade Kong refused for the account's rate (`429`): the account waits, the pool and the breaker do not. */
private fun ProofFailure?.isRateLimited(): Boolean = this is ProofFailure.UpgradeRefused && status == TOO_MANY_REQUESTS

private const val TOO_MANY_REQUESTS = 429

/** An upgrade the notary refused for its signature (`401`): an account's key, unless every account gets it. */
private fun ProofFailure.isUnauthorized(): Boolean = this is ProofFailure.UpgradeRefused && status == UNAUTHORIZED

private const val UNAUTHORIZED = 401
