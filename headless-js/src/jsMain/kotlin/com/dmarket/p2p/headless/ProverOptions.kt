package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.prover.ProverLimits
import com.dmarket.p2p.headless.prover.ProverSettings
import com.dmarket.p2p.tracker.notary.IssuanceMode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The options of [createProverPool]: the process's one pool of prover processes, which every tracker given its handle
 * proves through.
 *
 * Like every option, a refusal names the field and never its value.
 *
 * @property size proof slots, and the most prover processes that exist at once, idle ones included: 1 to 16.
 * @property transport `direct` (default) or `egress` (proxy only); use the Worker frontend as `notaryUrl`.
 * @property mode `mpc` (default) or `proxy`; proxy needs capable assets and an enabled, routed notary. No fallback.
 * @property notaryUrl the notary proofs go to; the default notary when unset. A tracker's own `notaryUrl` is the one
 *   its upgrades are signed for: the two are the same one.
 * @property proofsPerChild proofs one prover process serves before it is ended, 1 to 5.
 * @property threadCount the prover's MPC threads per process, 1 to 16.
 * @property assetsDir where the prover's `pkg/` and `transport/` are; the package's own directory when unset.
 * @property connectDeadline from a proof's start to its process asking for the upgrade headers.
 * @property sessionDeadline from that ask to the proof's answer.
 * @property onProverLine a prover process's output and the pool's own lines, each redacted; `null` for none.
 * @property nowMs the host's clock hook; `null` for the system clock.
 */
internal class ProverOptions(
    val notaryUrl: String?,
    val size: Int,
    val proofsPerChild: Int,
    val threadCount: Int,
    val assetsDir: String?,
    val connectDeadline: Duration,
    val sessionDeadline: Duration,
    val mode: IssuanceMode,
    val transport: String,
    val onProverLine: ((String, String) -> Unit)?,
    val nowMs: (() -> Double)?,
) {
    companion object {
        private val KNOWN = setOf(
            "notaryUrl",
            "mode",
            "transport",
            "size",
            "proofsPerChild",
            "threadCount",
            "assetsDir",
            "connectDeadlineMs",
            "sessionDeadlineMs",
            "onProverLine",
            "nowMs",
        )
        private val DEFAULTS = ProverLimits()

        /** The most proof slots a pool has. */
        const val MAX_SIZE = 16

        fun parse(prover: dynamic): ProverOptions {
            require(jsTypeOf(prover) == "object" && prover != null && !(js("Array.isArray")(prover) as Boolean)) {
                "options must be an object"
            }
            HeadlessOptions.refuseUnknown(prover, KNOWN, prefix = "")
            val notaryUrl = HeadlessOptions.optional<String>(prover.notaryUrl, "notaryUrl", "string")
            require(notaryUrl == null || notaryUrl.startsWith("wss://") || notaryUrl.startsWith("ws://")) {
                "notaryUrl must be a ws:// or wss:// URL"
            }
            val assetsDir = HeadlessOptions.optional<String>(prover.assetsDir, "assetsDir", "string")
            require(assetsDir == null || assetsDir.isNotBlank()) { "assetsDir must be a non-empty string" }
            val mode = IssuanceMode.fromWire(HeadlessOptions.optional<String>(prover.mode, "mode", "string") ?: "mpc")
            val transport = HeadlessOptions.optional<String>(prover.transport, "transport", "string") ?: "direct"
            require(transport == "direct" || transport == "egress") { "transport must be direct or egress" }
            require(transport != "egress" || mode == IssuanceMode.PROXY) { "transport egress requires mode proxy" }
            return ProverOptions(
                mode = mode,
                transport = transport,
                notaryUrl = notaryUrl,
                size = whole(prover.size, "size", 1..MAX_SIZE) ?: 1,
                proofsPerChild = whole(prover.proofsPerChild, "proofsPerChild", 1..ProverSettings.MAX_PROOFS_PER_CHILD) ?: 1,
                threadCount = whole(prover.threadCount, "threadCount", 1..ProverSettings.MAX_THREADS)
                    ?: ProverSettings.DEFAULT_THREADS,
                assetsDir = assetsDir,
                connectDeadline = milliseconds(prover.connectDeadlineMs, "connectDeadlineMs") ?: DEFAULTS.connectDeadline,
                sessionDeadline = milliseconds(prover.sessionDeadlineMs, "sessionDeadlineMs") ?: DEFAULTS.sessionDeadline,
                onProverLine = HeadlessOptions.optional<(String, String) -> Unit>(prover.onProverLine, "onProverLine", "function"),
                nowMs = HeadlessOptions.optional<() -> Double>(prover.nowMs, "nowMs", "function"),
            )
        }

        /** A whole number in [range], or `null` when absent. */
        private fun whole(value: dynamic, name: String, range: IntRange): Int? {
            val number = HeadlessOptions.optional<Double>(value, name, "number") ?: return null
            require(js("Number.isInteger")(number) as Boolean && number.toInt() in range) {
                "$name must be a whole number in ${range.first}..${range.last}"
            }
            return number.toInt()
        }

        /** A positive whole number of milliseconds, or `null` when absent. */
        private fun milliseconds(value: dynamic, name: String): Duration? {
            val number = HeadlessOptions.optional<Double>(value, name, "number") ?: return null
            require(js("Number.isSafeInteger")(number) as Boolean && number > 0) { "$name must be a positive whole number" }
            return number.toLong().milliseconds
        }
    }
}
