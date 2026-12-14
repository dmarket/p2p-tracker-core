package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.tracker.net.STEAM_PROXY_MISSING_DETAIL
import com.dmarket.p2p.tracker.net.SteamProxy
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Bounds on a prover process.
 *
 * @property connectDeadline from the proof's start (the fork, for a fresh child) to the child asking for its upgrade
 *   headers: catches a child that wedges before it connects.
 * @property sessionDeadline from that ask to the answer: the notary's queue wait plus the session. A wait for the
 *   account's turn to sign (the prover pool's upgrade pacing) comes before it.
 * @property proofsPerChild proofs one child serves before it is ended; 1 means a fresh process per proof.
 * @property exitGrace how long an ended child, or one whose IPC channel closed, gets to exit before it is killed.
 */
class ProverLimits(
    val connectDeadline: Duration = 30.seconds,
    val sessionDeadline: Duration = 240.seconds,
    val proofsPerChild: Int = 1,
    val exitGrace: Duration = 5.seconds,
) {
    init {
        require(proofsPerChild in 1..MAX_PROOFS_PER_CHILD) { "proofsPerChild must be 1..$MAX_PROOFS_PER_CHILD, was $proofsPerChild" }
    }

    companion object {
        /** The extension recycles its prover after this many proofs; a child never serves more. */
        const val MAX_PROOFS_PER_CHILD: Int = ProverSettings.MAX_PROOFS_PER_CHILD
    }
}

/**
 * Runs each proof in a forked Node process ([script] with [args]), the Node counterpart of the extension's
 * offscreen document. A process, not a worker thread: where the kernel kills by process, an out-of-memory kill takes
 * the child and the SDK lives on.
 *
 * Per proof: the request and the Steam token go to the child over IPC; when the child asks, the upgrade is signed
 * ([NotaryUpgradeSigner]) and the headers go back the same way; the child answers a presentation or a
 * [ProofFailure]. A child that does not ask within [ProverLimits.connectDeadline], or does not answer within
 * [ProverLimits.sessionDeadline] of asking, is killed: [KillCause.CONNECT_DEADLINE] / [KillCause.SESSION_DEADLINE].
 * One killed by a signal the SDK did not send died for memory ([KillCause.OUT_OF_MEMORY]). One whose IPC channel
 * closed and that has not exited within [ProverLimits.exitGrace] is killed by the SDK ([KillCause.EXITED]).
 *
 * The child is forked with [env] only (no secret, no config path), no inherited `execArgv`, and nothing secret in
 * its argv. Its stdout and stderr go to [onLine] line by line, redacted ([ProverOutput]), with the child's pid and
 * the stream; the host's own lines (a proof started, made or failed, a child exited) go to [onNotice], with whether
 * each is a warning and its fields. Nothing the IPC carries is ever passed to either.
 *
 * A failure [ProverBackoff.waitAfter] makes wait holds the next proofs back ([backoff]) without forking: they fail at
 * once as [ProofFailure.NotStarted]. Every finished proof is reported to [onOutcome] (`null`: proved).
 */
class ForkedProofHost(
    private val script: String,
    private val args: List<String>,
    private val settings: ProverSettings,
    private val clock: Clock,
    private val limits: ProverLimits = ProverLimits(),
    private val env: Map<String, String> = minimalProverEnv(),
    private val backoff: ProverBackoff = ProverBackoff(),
    private val onLine: (pid: String, stream: String, line: String) -> Unit = { _, _, _ -> },
    private val onNotice: (message: String, warning: Boolean, fields: List<Pair<String, String?>>) -> Unit = { _, _, _ -> },
    private val onOutcome: (dealId: String, failure: ProofFailure?) -> Unit = { _, _ -> },
) : NodeProofHost {
    private val lock = Mutex()
    private val idle = ArrayDeque<ForkedChild>()
    private val live = mutableSetOf<ForkedChild>()
    private var nextProofId = 1

    /** Children forked so far; for tests and diagnostics. */
    var forks: Int = 0
        private set

    override suspend fun prove(proof: HostedProofRequest, upgrade: NotaryUpgradeSigner): HostedProofOutcome {
        val dealId = proof.request.dealId
        // A tracker that requires the Steam proxy (by its option, or pinned by one held) never forks a child that could
        // dial Steam without one.
        val proxyRequired = settings.requireSteamProxy || proof.steamProxyRequired
        if (proxyRequired && proof.steamProxy == null) {
            val refused = ProofFailure.NotStarted(STEAM_PROXY_MISSING_DETAIL)
            onOutcome(dealId, refused)
            return HostedProofOutcome.Failed(refused)
        }
        backoff.blocked(clock.now())?.let { reason ->
            val held = ProofFailure.NotStarted(reason)
            onOutcome(dealId, held)
            return HostedProofOutcome.Failed(held)
        }
        // In proxy issuance the notary dials Steam itself: the account's proxy cannot carry the proof's Steam leg, and
        // the token would reach Steam from the notary's address. Refused rather than proved around the proxy.
        if (proof.steamProxy != null && settings.mode == IssuanceMode.PROXY) {
            val refused = ProofFailure.NotStarted(PROXY_ISSUANCE_BYPASSES_STEAM_PROXY)
            onOutcome(dealId, refused)
            return HostedProofOutcome.Failed(refused)
        }
        proof.refuseAtGrant?.invoke()?.let { refused ->
            // A request its scheduler withdrew is no failure: the host hears nothing of it.
            if (!refused.isWithdrawal()) onOutcome(dealId, refused)
            return HostedProofOutcome.Failed(refused)
        }
        val (child, id) = lock.withLock { (takeIdle() ?: fork()) to nextProofId++ }
        onNotice("proof started", false, listOf("dealId" to dealId, "pid" to child.pid))
        val outcome = try {
            runProofOnChild(child, id, proof, upgrade, proxyRequired, settings, limits).scrubbed(proof.steamProxy)
        } catch (e: CancellationException) {
            child.kill()
            throw e
        }
        lock.withLock { release(child, outcome) }
        when (outcome) {
            is HostedProofOutcome.Proved -> {
                backoff.succeeded()
                onNotice("proof made", false, listOf("dealId" to dealId, "pid" to child.pid))
                onOutcome(dealId, null)
            }
            is HostedProofOutcome.Failed -> {
                backoff.failed(outcome.failure, clock.now())
                onNotice(
                    "proof failed",
                    true,
                    listOf("dealId" to dealId, "pid" to child.pid, "reason" to ProverOutput.redact(outcome.failure.summary)),
                )
                onOutcome(dealId, outcome.failure)
            }
        }
        return outcome
    }

    /** A newly held key may answer a notary 401: the next proof need not wait for the old one's backoff. */
    override fun keyChanged() = backoff.keyChanged()

    /**
     * Another proxy, or none, may answer: the next proof need not wait for the old failure's backoff. A proof still
     * running without a proxy — started before the account's first one — is cut: its Steam leg would go direct after
     * the account was pinned to a proxy. It fails as killed ([KillCause.PROXY_PINNED]), which the loop's notary breaker
     * does not count, and runs again through the proxy.
     */
    override fun steamProxyChanged() {
        backoff.proxyChanged()
        live.filter { it.provingDirect && !it.gone }.forEach { child ->
            child.cutForProxy = true
            child.kill()
        }
    }

    /** The same proxy got the tracker's reads through again: the next proof may start, once per run of failures. */
    override fun steamProxyRecovered() = backoff.proxyRecovered()

    /** Kills every prover process, idle or proving: the SDK is stopping. */
    override fun close() {
        live.forEach { it.kill() }
        live.clear()
        idle.clear()
    }

    private fun takeIdle(): ForkedChild? {
        while (true) {
            val child = idle.removeFirstOrNull() ?: return null
            if (!child.gone) return child
        }
    }

    private fun release(child: ForkedChild, outcome: HostedProofOutcome) {
        child.provingDirect = false
        val killed = outcome is HostedProofOutcome.Failed && outcome.failure is ProofFailure.ProverKilled
        if (killed || child.gone || child.served >= limits.proofsPerChild) {
            live.remove(child)
            child.end(limits.exitGrace)
        } else {
            idle.addLast(child)
        }
    }

    private fun fork(): ForkedChild =
        forkProverChild(script, args, env, onLine = onLine, onNotice = onNotice, onExit = ::gone, exitGrace = limits.exitGrace)
            .also {
                forks++
                live += it
            }

    /** A child that ended leaves the table at once, idle or not: it is never kept or counted. */
    private fun gone(child: ForkedChild) {
        live.remove(child)
        idle.remove(child)
    }
}

/**
 * Forks one prover process: [script] with [args] and [env] only (no secret, no config path), no inherited
 * `execArgv` but [execArgv], stdout and stderr piped to [onLine], IPC as JSON. [onExit] hears when it is gone;
 * [onMessage] hears every IPC message it sends (tests only: never wired to a log). A child whose IPC channel closes
 * and that is still there after [exitGrace] is killed.
 */
internal fun forkProverChild(
    script: String,
    args: List<String>,
    env: Map<String, String>,
    execArgv: List<String> = emptyList(),
    onLine: (pid: String, stream: String, line: String) -> Unit,
    onNotice: (message: String, warning: Boolean, fields: List<Pair<String, String?>>) -> Unit,
    onExit: (ForkedChild) -> Unit = {},
    exitGrace: Duration = ProverLimits().exitGrace,
    onMessage: (pid: String, text: String) -> Unit = { _, _ -> },
): ForkedChild {
    val options: dynamic = js("({})")
    options.env = env.toJsObject()
    options.execArgv = execArgv.toTypedArray()
    options.stdio = arrayOf("ignore", "pipe", "pipe", "ipc")
    options.serialization = "json"
    val process = nodeChildProcess.fork(script, args.toTypedArray(), options)
    return ForkedChild(process, onLine, onNotice, onExit, onMessage, exitGrace = exitGrace)
}

/**
 * Runs one proof on [child] to its end: sends the request, signs the upgrade when the child asks, and answers what the
 * child answered, or how it was killed. [ProverLimits.connectDeadline] starts here, at the call (plus [startAllowance]
 * for a child that has served no proof), so a caller that waited for a slot before calling spends none of it. The per-child primitive [ForkedProofHost] and
 * [ProverPoolHost] share.
 */
internal suspend fun runProofOnChild(
    child: ForkedChild,
    id: Int,
    proof: HostedProofRequest,
    upgrade: NotaryUpgradeSigner,
    proxyRequired: Boolean,
    settings: ProverSettings,
    limits: ProverLimits,
    startAllowance: Duration = Duration.ZERO,
    beforeSign: suspend () -> Unit = {},
): HostedProofOutcome {
    val started = TimeSource.Monotonic.markNow()
    // A fresh child is still starting when the proof reaches it: that time is the allowance, not the notary's.
    val connectDeadline = if (child.served == 0) limits.connectDeadline + startAllowance else limits.connectDeadline
    var connected: TimeMark? = null
    // The child's lines are scrubbed of this proof's proxy too, whatever printed it.
    proof.steamProxy?.let { child.proxies += it }
    // No suspension between the proxy read (in the caller) and here, so a first proxy pushed meanwhile cannot slip
    // past steamProxyChanged(). Should fork() or this path ever suspend, guard it with a proxy-change generation.
    child.provingDirect = proof.steamProxy == null
    // Past the checks above a required proxy is held and the mode is MPC: the child refuses to dial Steam without it.
    val proofSettings = if (proxyRequired && !settings.requireSteamProxy) settings.copy(requireSteamProxy = true) else settings
    val prove = ToChild.Prove(id, proof.request, proof.steamAccessToken, proof.steamSessionId, proofSettings, proof.steamProxy?.url())
    if (!child.send(ProverIpc.encode(prove))) return channelClosed(child)
    child.served++
    while (true) {
        val left = connected?.let { limits.sessionDeadline - it.elapsedNow() } ?: (connectDeadline - started.elapsedNow())
        val event = withTimeoutOrNull(left.coerceAtLeast(Duration.ZERO)) { child.events.receive() }
        if (event == null) {
            child.kill()
            return killed(if (connected == null) KillCause.CONNECT_DEADLINE else KillCause.SESSION_DEADLINE, null)
        }
        when (event) {
            is ChildEvent.Exited ->
                return if (child.cutForProxy) {
                    killed(
                        KillCause.PROXY_PINNED,
                        PROOF_CUT_FOR_PROXY,
                    )
                } else {
                    killed(event.cause(), event.detail())
                }
            is ChildEvent.Message -> {
                val message = runCatching { ProverIpc.fromChild(event.text) }.getOrNull()?.takeIf { it.id == id } ?: continue
                when (message) {
                    is FromChild.HeadersWanted -> {
                        // The account's turn to open a notary session (the pool's pacing); the slot is held meanwhile,
                        // and the session deadline counts from the turn, not from the ask.
                        beforeSign()
                        if (connected == null) connected = TimeSource.Monotonic.markNow()
                        val reply = try {
                            ToChild.Headers(id, headers = upgrade.sign().values)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            ToChild.Headers(id, error = "the upgrade could not be signed: ${e.message ?: "no detail"}")
                        }
                        if (!child.send(ProverIpc.encode(reply))) return channelClosed(child)
                    }
                    is FromChild.Proved -> return HostedProofOutcome.Proved(message.presentation)
                    is FromChild.Failed -> return HostedProofOutcome.Failed(message.failure)
                }
            }
        }
    }
}

/** A child whose channel is gone can neither hear nor answer: the SDK ends it, so this failure backs nothing off. */
private fun channelClosed(child: ForkedChild): HostedProofOutcome {
    child.kill()
    return killed(KillCause.EXITED, PROVER_CHANNEL_CLOSED)
}

/** Why the SDK killed a prover whose IPC channel closed: the failure's detail, in place of the signal it sent. */
internal const val PROVER_CHANNEL_CLOSED: String = "the prover's channel was closed"

private fun killed(cause: KillCause, detail: String?) = HostedProofOutcome.Failed(ProofFailure.ProverKilled(cause, detail))

/**
 * [this] with [proxy] taken out of every text of its failure: the child words a proxy failure without the proxy, and a
 * text it did not write itself (the prover's, Node's) is scrubbed here before the host sees it.
 */
internal fun HostedProofOutcome.scrubbed(proxy: SteamProxy?): HostedProofOutcome =
    if (this is HostedProofOutcome.Failed && proxy != null) HostedProofOutcome.Failed(failure.mapTexts(proxy::redact)) else this

/** Why a proof with a Steam proxy does not start in proxy issuance mode. */
internal const val PROXY_ISSUANCE_BYPASSES_STEAM_PROXY =
    "the notary dials Steam in proxy issuance mode, so a proof cannot go through the account's Steam proxy"

/**
 * The environment a prover process gets: the few variables a Node process and its locale need, never the SDK's own
 * (no management secret, no config path, no `NODE_OPTIONS`).
 */
internal fun minimalProverEnv(from: dynamic = nodeProcess.env): Map<String, String> =
    PROVER_ENV_ALLOWED.mapNotNull { name -> (from[name] as? String)?.let { name to it } }.toMap()

private val PROVER_ENV_ALLOWED = listOf("PATH", "TZ", "LANG", "LC_ALL", "TMPDIR", "SYSTEMROOT")

private fun Map<String, String>.toJsObject(): dynamic {
    val target: dynamic = js("({})")
    forEach { (key, value) -> target[key] = value }
    return target
}

internal sealed interface ChildEvent {
    data class Message(val text: String) : ChildEvent

    /** [reason]: why the SDK killed it, when it says more than the signal it sent. */
    data class Exited(
        val code: Int?,
        val signal: String?,
        val error: String? = null,
        val killedBySdk: Boolean = false,
        val reason: String? = null,
    ) : ChildEvent {
        /** A `SIGKILL` the SDK did not send is the kernel's out-of-memory kill; anything else ended it otherwise. */
        fun cause(): KillCause = if (signal == "SIGKILL" && !killedBySdk) KillCause.OUT_OF_MEMORY else KillCause.EXITED

        fun detail(): String = error ?: reason ?: signal?.let { "signal $it" } ?: "exit code $code"
    }
}

/** Why a proof running without a proxy was cut when the account's first proxy was pushed. */
internal const val PROOF_CUT_FOR_PROXY: String =
    "a Steam proxy was pushed while this proof could still reach Steam directly; it runs again through the proxy"

/** One forked prover process: its IPC messages and its end as [events], its output to [onLine]. */
internal class ForkedChild(
    private val process: dynamic,
    private val onLine: (pid: String, stream: String, line: String) -> Unit,
    private val onNotice: (message: String, warning: Boolean, fields: List<Pair<String, String?>>) -> Unit,
    private val onExit: (ForkedChild) -> Unit = {},
    private val onMessage: (pid: String, text: String) -> Unit = { _, _ -> },
    private val exitGrace: Duration = ProverLimits().exitGrace,
) {
    val events = Channel<ChildEvent>(Channel.UNLIMITED)

    /** Completes when the process is gone: the memory it held is free. */
    val exited = CompletableDeferred<Unit>()
    val pid: String = (process.pid as? Number)?.toString() ?: "?"
    var served = 0
    var gone = false
        private set

    /** The proxies of the proofs this child has served: taken out of every line it prints. */
    val proxies = mutableSetOf<SteamProxy>()

    /** Whether the proof it is running has no proxy: its Steam leg would go direct. */
    var provingDirect = false

    /** Killed because a first proxy was pushed while it proved directly ([ForkedProofHost.steamProxyChanged]). */
    var cutForProxy = false
    private var killedBySdk = false
    private var failedToStart = false
    private var killScheduled = false
    private var killReason: String? = null

    /**
     * Whether the SDK, not the child, ended it: it killed the child (after an `error`, a closed channel, a stop or a
     * cancel) or the process never started. Such an end says nothing about the notary or the machine, so it backs no
     * proof off.
     */
    val endedBySdk: Boolean get() = killedBySdk || failedToStart

    init {
        process.on("message") { message: dynamic ->
            if (jsTypeOf(message) == "string") {
                val text = message.unsafeCast<String>()
                onMessage(pid, text)
                events.trySend(ChildEvent.Message(text))
            }
        }
        process.on("exit") { code: dynamic, signal: dynamic ->
            finish((code as? Number)?.toInt(), signal as? String, error = null)
        }
        process.on("error") { error: dynamic ->
            val detail = error?.message?.toString() ?: "no detail"
            if (gone) return@on
            onNotice("prover failed", true, listOf("pid" to pid, "error" to detail))
            if (process.pid == null || process.exitCode != null || process.signalCode != null) {
                // A fork that failed to start (or is already over) emits `error` and no `exit`: it is gone now.
                failedToStart = process.pid == null
                finish((process.exitCode as? Number)?.toInt(), process.signalCode as? String, error = detail)
            } else {
                // `exit` follows an `error` on a live process only once it is killed: kill it now.
                killedBySdk = true
                runCatching { process.kill("SIGKILL") }
            }
        }
        process.on("disconnect") {
            // A closed channel can neither carry the SDK's answer nor the child's: a child still there after the grace
            // is killed by the SDK. One that exits within it (a crash closes its channel too) ends on its own.
            if (!gone && !killedBySdk) killAfter(exitGrace, PROVER_CHANNEL_CLOSED)
        }
        pipe(process.stdout, "stdout")
        pipe(process.stderr, "stderr")
    }

    /** Ends the child once, whichever of `exit` and `error` says so first: frees its slot, tells its proof, calls `onExit`. */
    private fun finish(code: Int?, signal: String?, error: String?) {
        if (gone) return
        gone = true
        val exit = ChildEvent.Exited(code, signal, error, killedBySdk, killReason)
        onNotice(
            "prover exited",
            false,
            listOf(
                "pid" to pid,
                "code" to exit.code?.toString(),
                "signal" to exit.signal,
                "killedBySdk" to killedBySdk.toString(),
            ),
        )
        events.trySend(exit)
        exited.complete(Unit)
        onExit(this)
    }

    /** Sends [text] over IPC; `false` when the channel is gone. */
    fun send(text: String): Boolean = try {
        if (gone || process.connected != true) {
            false
        } else {
            process.send(text)
            true
        }
    } catch (_: Throwable) {
        false
    }

    fun kill() {
        if (gone) return
        killedBySdk = true
        runCatching { process.kill("SIGKILL") }
    }

    /** Closes the IPC channel, which ends the child; kills it if it is still there after [grace]. */
    fun end(grace: Duration) {
        if (gone) return
        runCatching { if (process.connected == true) process.disconnect() }
        killAfter(grace)
    }

    /** Kills the child if it is still there after [grace], for [reason] when given; once, whoever asks first. */
    private fun killAfter(grace: Duration, reason: String? = null) {
        if (killScheduled) return
        killScheduled = true
        val timer = js("setTimeout")(
            {
                if (!gone) {
                    killReason = reason
                    kill()
                }
            },
            grace.inWholeMilliseconds.toDouble(),
        )
        runCatching { timer.unref() }
    }

    private fun pipe(stream: dynamic, name: String) {
        if (stream == null) return
        var pending = ""
        stream.setEncoding("utf8")
        stream.on("data") { chunk: String ->
            val lines = (pending + chunk).split('\n')
            pending = lines.last()
            lines.dropLast(1).forEach { emit(name, it) }
        }
        stream.on("end") {
            if (pending.isNotEmpty()) emit(name, pending)
            pending = ""
        }
    }

    private fun emit(stream: String, line: String) {
        val text = line.trimEnd('\r')
        if (text.isBlank()) return
        onLine(pid, stream, ProverOutput.redact(proxies.fold(text) { acc, proxy -> proxy.redact(acc) }))
    }
}
