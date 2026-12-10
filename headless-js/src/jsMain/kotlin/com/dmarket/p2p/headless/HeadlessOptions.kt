package com.dmarket.p2p.headless

import com.dmarket.p2p.tracker.config.NotaryConfig
import com.dmarket.p2p.tracker.config.TrackerConfig
import com.dmarket.p2p.tracker.model.LifecycleEvent
import com.dmarket.p2p.tracker.model.toWireJson
import com.dmarket.p2p.tracker.port.host.Clock
import com.dmarket.p2p.tracker.port.host.EventObserver
import kotlin.time.Instant

/**
 * The options of [createHeadlessTracker], read off the host's plain object.
 *
 * Every refusal names the option and never its value: a host that put a secret in the wrong field must not find
 * it again in an error message or a stack trace.
 */
internal class HeadlessOptions(
    val dataDir: String,
    val baseUrl: String,
    val steamWrites: Boolean,
    val notaryUrl: String,
    val onEvent: ((String) -> Unit)?,
    val nowMs: (() -> Double)?,
    val onProofOutcome: ((dynamic) -> Unit)?,
    val requireSteamProxy: Boolean = false,
    /** The prover pool's handle, as given; the facade looks it up. `null`: the tracker makes no proof. */
    val proverPool: Any? = null,
    val accountLabel: String = DEFAULT_ACCOUNT_LABEL,
    val startDelayMs: Long = 0,
    /** The process's rate guard's handle, as given; the facade looks it up. */
    val rateGuard: Any? = null,
) {
    /** The host's clock hook, or `null` for the system clock. */
    fun clock(): Clock? = nowMs?.let { now ->
        object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(now().toLong())
        }
    }

    /** Each event as its wire JSON, with this tracker's [label] as its `accountLabel`, to the host's callback; `null` without one. */
    fun eventObserver(label: String): EventObserver? = onEvent?.let { callback ->
        object : EventObserver {
            // The label is of `A-Za-z0-9._-` only: it needs no escaping. Every event's JSON is one object.
            override suspend fun onEvent(event: LifecycleEvent) = callback(
                event.toWireJson().removeSuffix("}") + ",\"accountLabel\":\"$label\"}",
            )
        }
    }

    companion object {
        private val KNOWN = setOf(
            "dataDir",
            "baseUrl",
            "steamWrites",
            "notaryUrl",
            "onEvent",
            "nowMs",
            "onProofOutcome",
            "requireSteamProxy",
            "proverPool",
            "accountLabel",
            "startDelayMs",
            "rateGuard",
        )

        /** The options that moved to `createProverPool`: refused by name, with where they went. */
        private val MOVED = listOf("prover", "onProverLine")

        /** What a tracker's `accountLabel` is when unset. */
        const val DEFAULT_ACCOUNT_LABEL = "default"
        private val ACCOUNT_LABEL = Regex("^[A-Za-z0-9._-]{1,64}$")

        fun parse(options: dynamic): HeadlessOptions {
            require(jsTypeOf(options) == "object" && options != null) { "options must be an object" }
            MOVED.firstOrNull { options[it] !== undefined }?.let { throw IllegalArgumentException("$it moved to createProverPool") }
            refuseUnknown(options, KNOWN, prefix = "")

            val dataDir = options.dataDir
            require(jsTypeOf(dataDir) == "string" && (dataDir as String).isNotBlank()) { "dataDir must be a non-empty string" }
            val baseUrl = optional<String>(options.baseUrl, "baseUrl", "string") ?: TrackerConfig.DEFAULT_DMARKET_BASE_URL
            require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) { "baseUrl must be an http:// or https:// URL" }
            val notaryUrl = optional<String>(options.notaryUrl, "notaryUrl", "string") ?: NotaryConfig.PRODUCTION_NOTARY_URL
            require(notaryUrl.startsWith("wss://") || notaryUrl.startsWith("ws://")) { "notaryUrl must be a ws:// or wss:// URL" }
            val steamWrites = optional<Boolean>(options.steamWrites, "steamWrites", "boolean") ?: true
            val onEvent = optional<(String) -> Unit>(options.onEvent, "onEvent", "function")
            val nowMs = optional<() -> Double>(options.nowMs, "nowMs", "function")
            val onProofOutcome = optional<(dynamic) -> Unit>(options.onProofOutcome, "onProofOutcome", "function")
            val requireSteamProxy = optional<Boolean>(options.requireSteamProxy, "requireSteamProxy", "boolean") ?: false
            val proverPool = optional<Any>(options.proverPool, "proverPool", "object")
            val accountLabel = optional<String>(options.accountLabel, "accountLabel", "string") ?: DEFAULT_ACCOUNT_LABEL
            require(ACCOUNT_LABEL.matches(accountLabel)) { "accountLabel must be 1 to 64 of A-Z a-z 0-9 . _ -" }
            val startDelayMs = optional<Double>(options.startDelayMs, "startDelayMs", "number") ?: 0.0
            require(js("Number.isSafeInteger")(startDelayMs) as Boolean && startDelayMs >= 0) {
                "startDelayMs must be a non-negative whole number"
            }
            val rateGuard = optional<Any>(options.rateGuard, "rateGuard", "object")
            return HeadlessOptions(
                dataDir,
                baseUrl,
                steamWrites,
                notaryUrl,
                onEvent,
                nowMs,
                onProofOutcome,
                requireSteamProxy,
                proverPool,
                accountLabel,
                startDelayMs.toLong(),
                rateGuard,
            )
        }

        /** Refuses the first own key of [o] not in [known], by its name under [prefix]. */
        internal fun refuseUnknown(o: dynamic, known: Set<String>, prefix: String) {
            val keys = js("Object.keys")(o).unsafeCast<Array<String>>()
            keys.firstOrNull { it !in known }?.let { throw IllegalArgumentException("unknown option: $prefix${safeName(it)}") }
        }

        /** [value] when it is of JS type [type], `null` when absent; anything else is refused by [name]. */
        internal fun <T> optional(value: dynamic, name: String, type: String): T? {
            if (value == null) return null
            require(jsTypeOf(value) == type) { "$name must be ${if (type == "object") "an" else "a"} $type" }
            return value.unsafeCast<T>()
        }

        /** An unknown key, quoted only while it looks like an option name rather than data. */
        private fun safeName(key: String): String = if (OPTION_NAME.matches(key)) key else "(a key that is not an option name)"

        private val OPTION_NAME = Regex("^[A-Za-z][A-Za-z0-9]{0,39}$")
    }
}
