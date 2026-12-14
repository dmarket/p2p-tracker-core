package com.dmarket.p2p.tracker.notary

import com.dmarket.p2p.tracker.loop.ProofRequestContext
import com.dmarket.p2p.tracker.model.marketplace.ProofSubmission
import com.dmarket.p2p.tracker.model.steam.SteamCredential
import com.dmarket.p2p.tracker.net.STEAM_PROXY_MISSING_DETAIL
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.notary.NotaryProver
import com.dmarket.p2p.tracker.runtime.SteamRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Duration

/**
 * The prover's reason when the Steam token has too little life left to start a proof. A host that maps the loop's
 * `ProofFailed` events to problems reads it to tell this deferral from a failure.
 */
const val PROOF_TOKEN_EXPIRING_REASON: String = "the Steam token is too close to its expiry to start a proof"

/**
 * A [NotaryProver] for a host that runs the prover itself: each proof goes to [host] with the Steam token and a
 * way to sign the notary upgrade ([upgrade]), and comes back as a presentation or a [ProofFailure].
 *
 * The extension's [DelegatingNotaryProver] does the same across an MV3 boundary with a DMarket session token. A
 * headless host has none: the notary authenticates the upgrade by headers signed with the Trading API key, and
 * the key stays with the tracker. The host asks [upgrade] right before its prover connects, so a slow start does
 * not use up the signature's window, and a retried connect gets a fresh signature.
 *
 * Two rules on top of the host's:
 *  - no proof starts on a token with less than [minTokenLifetime] left, the same bar a create meets: the proof
 *    fails with [ProofFailure.NotStarted] and [PROOF_TOKEN_EXPIRING_REASON], before any process starts. It is checked
 *    here, and again by the host when it grants the proof a slot ([HostedProofRequest.refuseAtGrant]): a pool's
 *    queue can hold a proof for minutes. The scheduler that asked for the proof ([ProofRequestContext.refuseAtGrant])
 *    is asked then too, so a request its loop no longer wants starts no prover;
 *  - when [gated], at most [maxConcurrency] of this tracker's proofs are with the host at once; a process-wide pool
 *    bounds the processes (up to ~700 MB each) across trackers, and needs no gate in front of it: every request must
 *    reach its queue at once, to be ordered by deadline and seen by pool health.
 *
 * A failure is thrown as [HostedProofException], so the loop sees it like any prover's: a `ProofFailed` event
 * whose reason is [ProofFailure.summary], an unproven report, a retry on a later cycle. The summary keeps the
 * prover's own text, so a refusal that names the online budget it needed still teaches the loop that budget.
 *
 * @param steamSessionId the `sessionid` value the tracker's Steam writes send; handed to the host for
 *   cookie-authenticated reads.
 * @param route where the account's Steam traffic goes: each proof is handed the proxy it names, so its Steam leg is a
 *   tunnel through it, and tells it how that went. `null`: every proof dials Steam directly. A route that requires a
 *   proxy ([SteamRoute.proxyRequired]) and holds none fails the proof at once with [ProofFailure.NotStarted] and
 *   [STEAM_PROXY_MISSING_DETAIL], before the host is asked: no proof dials Steam directly.
 */
class HostedNotaryProver(
    private val host: ProofHost,
    private val upgrade: NotaryUpgradeSigner,
    private val clock: Clock,
    private val steamSessionId: String,
    override val maxConcurrency: Int = 1,
    private val minTokenLifetime: Duration = Duration.ZERO,
    private val route: SteamRoute? = null,
    gated: Boolean = true,
) : NotaryProver {
    init {
        require(maxConcurrency in 1..MAX_CONCURRENCY) { "maxConcurrency must be 1..$MAX_CONCURRENCY, was $maxConcurrency" }
    }

    /** Stated, not inherited: a real prover runs behind the host. */
    override val id: String = "tlsn"

    private val gate = Semaphore(if (gated) maxConcurrency else Int.MAX_VALUE)

    override suspend fun proveRead(binding: ProvenReadBinding, kind: ProvenReadKind, credential: SteamCredential): ProofSubmission {
        val request = notaryProofRequest(binding, kind, credential.subjectSteamId)
        // The scheduler that asked for the proof, if any, has its own say when the slot is granted.
        val scheduled = currentCoroutineContext()[ProofRequestContext]
        return gate.withPermit {
            // A token already short of life is refused before the host is asked; the host asks again when the proof
            // is granted a slot ([HostedProofRequest.refuseAtGrant]), for the time it spent waiting.
            tokenExpiringFailure(credential)?.let { throw HostedProofException(it) }
            // Read with the token: the proof goes out from the address the account's other Steam traffic does.
            val proxy = route?.proxy
            val proxyRequired = route?.proxyRequired == true
            if (proxyRequired && proxy == null) {
                throw HostedProofException(ProofFailure.NotStarted(STEAM_PROXY_MISSING_DETAIL))
            }
            val outcome = try {
                host.prove(
                    HostedProofRequest(request, credential.token, steamSessionId, proxy, proxyRequired, {
                        // The scheduler first: a withdrawn request is no failure, however short the token.
                        scheduled?.refuseAtGrant?.invoke() ?: tokenExpiringFailure(credential)
                    }),
                    upgrade,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                HostedProofOutcome.Failed(ProofFailure.Other(e.message ?: e::class.simpleName ?: "the proof host failed"))
            }
            if (route != null && proxy != null) {
                when (val failure = (outcome as? HostedProofOutcome.Failed)?.failure) {
                    is ProofFailure.ProxyUnreachable -> route.unreachable(proxy, failure.detail)
                    null -> route.tunnelled(proxy)
                    else -> Unit
                }
            }
            when (outcome) {
                is HostedProofOutcome.Proved -> ProofSubmission(dealId = binding.dealId, proofPayload = outcome.presentation)
                is HostedProofOutcome.Failed -> throw HostedProofException(outcome.failure)
            }
        }
    }

    private fun tokenExpiringFailure(credential: SteamCredential): ProofFailure? =
        if (credential.expiresAt - clock.now() < minTokenLifetime) ProofFailure.NotStarted(PROOF_TOKEN_EXPIRING_REASON) else null

    companion object {
        /** A host runs up to two proofs at once; each one is a prover process with its own memory peak. */
        const val MAX_CONCURRENCY: Int = 2
    }
}
