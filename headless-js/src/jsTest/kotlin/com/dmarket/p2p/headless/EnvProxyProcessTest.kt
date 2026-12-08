package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.LoopbackServer
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.headless.node.tempDir
import com.dmarket.p2p.headless.prover.ProverPoolHost
import com.dmarket.p2p.headless.prover.ProverSettings
import com.dmarket.p2p.headless.proxy.steamHttpEngine
import com.dmarket.p2p.tracker.adapter.host.SystemClock
import com.dmarket.p2p.tracker.client.createSteamHttpClient
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.NotaryUpgradeSigner
import com.dmarket.p2p.tracker.runtime.SteamRoute
import io.ktor.client.request.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@JsModule("node:http")
private external val envProxyHttp: dynamic

/**
 * AC-11 (T89): no request of the library honours a process-wide proxy setting, `NODE_USE_ENV_PROXY`
 * included. Node reads that variable once, at start-up, and then sends every request of its global `fetch` through
 * `HTTP_PROXY`/`HTTPS_PROXY`/`ALL_PROXY`: setting it in a running process changes nothing, so this test re-runs its own
 * mocha command in a child Node started with `NODE_USE_ENV_PROXY=1` and the three variables naming a recording proxy.
 *
 * In the child ([in_a_node_started_with_node_use_env_proxy_the_child_steps]) the library sends, on its production
 * transports: a DMarket key check (`checkTradingApiKey`), a tracker's heartbeat (its own DMarket client), a Steam request
 * of an account without a proxy, and a proof whose prover process sends its Steam leg on its own global `fetch` (the
 * worst a leg could do). Last, the host's own `fetch`: it must still reach the proxy, which shows that the child really
 * ran under the setting and that the library left the host's global dispatcher alone.
 *
 * The recording proxy sees only the host's request; the DMarket and Steam stand-ins see the library's directly.
 *
 * Mutation check (run by hand, not in CI): send `SteamHttpTransport`'s direct path or the DMarket engine on
 * `globalThis.fetch` again; the proxy then records their `CONNECT` and this test fails.
 */
class EnvProxyProcessTest {
    @Test
    fun under_node_use_env_proxy_no_library_request_reaches_the_process_wide_proxy() = runTest(timeout = 90.seconds) {
        val proxy = RecordingProxy.start()
        // A lease with nothing to track: the cycle sends no Steam request to a real Steam host.
        val dmarket = LoopbackServer.start { request ->
            if ("heartbeat" in request.url) {
                200 to """{"activeTracking":[],"directives":[],"ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}"""
            } else {
                200 to """{"publicKey":"$PUBLIC_KEY"}"""
            }
        }
        val steam = LoopbackServer.start { 200 to """{"response":{}}""" }
        val hostApp = LoopbackServer.start { 200 to "{}" }
        val dir = tempDir()
        val report = join(dir, "report.json")
        try {
            val exit = runChild(
                mapOf(
                    "NODE_USE_ENV_PROXY" to "1",
                    "HTTP_PROXY" to proxy.url,
                    "HTTPS_PROXY" to proxy.url,
                    "ALL_PROXY" to proxy.url,
                    CHILD_REPORT to report,
                    CHILD_DMARKET to dmarket.base,
                    CHILD_STEAM to steam.base,
                    CHILD_HOST_APP to hostApp.base,
                ),
                mochaReport = join(dir, "mocha.json"),
            )
            val steps = if (nodeFs.existsSync(report) as Boolean) nodeFs.readFileSync(report, "utf8") as String else "none"
            assertEquals(0, exit.first, "the child run failed; its steps: $steps\n${exit.second}")
            val ran = js("JSON.parse")(steps)
            for (step in STEPS) assertTrue(ran[step] != undefined, "the child never ran $step: $steps")

            val hostPort = hostApp.base.substringAfterLast(':')
            assertTrue(
                proxy.seen.isNotEmpty(),
                "the host's own fetch never reached the proxy: the child did not run under NODE_USE_ENV_PROXY",
            )
            assertEquals(
                listOf("127.0.0.1:$hostPort"),
                proxy.seen.distinct(),
                "only the host's own fetch may reach the process-wide proxy; steps: $steps",
            )
            val dmarketPaths = dmarket.seen.map { it.url }
            assertTrue(
                dmarketPaths.any { it.startsWith("/account/v1/user") },
                "the key check reached DMarket directly: $dmarketPaths; steps: $steps",
            )
            assertTrue(
                dmarketPaths.any { "heartbeat" in it },
                "the tracker's heartbeat reached DMarket directly: $dmarketPaths; steps: $steps",
            )
            val steamPaths = steam.seen.map { it.url }
            assertTrue("/steam-direct" in steamPaths, "the proxy-less account's Steam request went direct: $steamPaths; steps: $steps")
            assertTrue("/proof-leg" in steamPaths, "the proof's Steam leg went direct: $steamPaths; steps: $steps")
        } finally {
            proxy.close()
            dmarket.close()
            steam.close()
            hostApp.close()
        }
    }

    /**
     * The child's half: a no-op unless the parent started this process with [CHILD_REPORT]. Writes which steps ran and
     * how each ended to that file; the parent judges what reached where.
     */
    @Test
    fun in_a_node_started_with_node_use_env_proxy_the_child_steps() = runTest(timeout = 60.seconds) {
        val env: dynamic = nodeProcess.env
        val reportPath = env[CHILD_REPORT] as? String ?: return@runTest
        val dmarket = env[CHILD_DMARKET] as String
        val steam = env[CHILD_STEAM] as String
        val hostApp = env[CHILD_HOST_APP] as String
        val ran: dynamic = js("({})")
        suspend fun step(name: String, block: suspend () -> Any?) {
            ran[name] = try {
                withContext(Dispatchers.Default) { withTimeout(15.seconds) { block() } }
                "ok"
            } catch (e: Throwable) {
                "failed: ${e.message}"
            }
            nodeFs.writeFileSync(reportPath, js("JSON.stringify")(ran) as String)
        }

        step("dmarketKeyCheck") {
            val options: dynamic = js("({})")
            options.baseUrl = dmarket
            checkTradingApiKey(PUBLIC_KEY, SECRET_SEED, options).await()
        }
        step("trackerHeartbeat") {
            val options: dynamic = js("({})")
            options.dataDir = tempDir()
            options.baseUrl = dmarket
            val handle = createHeadlessTracker(options)
            try {
                pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
                val pushed = pushSteamToken(handle, steamToken(exp = Clock.System.now() + 24.hours)).await()
                check(pushed.type == "held") { "the token was not held: ${JSON.stringify(pushed)}" }
                cycle(handle).await()
            } finally {
                stop(handle).await()
            }
        }
        step("steamDirect") {
            val client = createSteamHttpClient(steamHttpEngine(SteamRoute(SystemClock()) { null }), describeTransportCauses = true)
            try {
                client.get("$steam/steam-direct").status.value
            } finally {
                client.close()
            }
        }
        step("proofLeg") { proveOnce(steam) }
        step("hostFetch") {
            js("globalThis.fetch")("$hostApp/host").unsafeCast<Promise<dynamic>>().await()
        }
    }

    /** One proof on a pool of one whose child sends its Steam leg on its own global `fetch`, then answers proved. */
    private suspend fun proveOnce(steam: String) {
        val root = fakeProverPackage("prove")
        nodeFs.writeFileSync(join(root, "prover-child.mjs"), LEG_CHILD.replace("__STEAM__", "$steam/proof-leg"))
        val legs = mutableListOf<String>()
        val pool = ProverPoolHost(
            script = join(root, "prover-child.mjs"),
            args = emptyList(),
            settings = ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 1, assetsDir = root),
            clock = SystemClock(),
            size = 1,
            onLine = { _, _, line -> if (line.startsWith("leg ")) legs += line.removePrefix("leg ") },
        )
        try {
            val request = NotaryProofRequest(dealId = "deal-1", subjectSteamId = STEAM_ID, steamOfferId = "555", kind = "TRADE_OFFER")
            val headers = mapOf("X-Api-Key" to "k", "X-Sign-Date" to "1", "X-Request-Sign" to "s")
            val upgrade = NotaryUpgradeSigner { NotaryUpgradeHeaders(headers) }
            val proof = HostedProofRequest(request, steamAccessToken = steamToken(), steamSessionId = "s", steamProxy = null)
            pool.prove("acct", null, proof, upgrade)
            val started = TimeSource.Monotonic.markNow()
            while (legs.isEmpty()) {
                check(started.elapsedNow() < 10.seconds) { "the prover child never reported its Steam leg" }
                delay(20.milliseconds)
            }
            check(legs.single() == "200") { "the proof's Steam leg did not reach Steam: ${legs.single()}" }
        } finally {
            pool.close()
        }
    }

    /** Re-runs this process's mocha command for [in_a_node_started_with_node_use_env_proxy_the_child_steps] alone. */
    private suspend fun runChild(extra: Map<String, String>, mochaReport: String): Pair<Int, String> {
        val env: dynamic = js("({})")
        val parent: dynamic = nodeProcess.env
        for (key in js("Object").keys(parent).unsafeCast<Array<String>>()) {
            if (!PROXY_NAME.matches(key)) env[key] = parent[key]
        }
        extra.forEach { (key, value) -> env[key] = value }
        // The runner empties `process.argv`: the mocha binary is the main module, the test bundle is this module.
        val mocha = js("process.mainModule.filename") as String
        val bundle = js("decodeURIComponent(new URL(import.meta.url).pathname)") as String
        val args = nodeProcess.execArgv.unsafeCast<Array<String>>().toList() +
            listOf(mocha, bundle, "--grep", "in_a_node_started_with_node_use_env_proxy", "--timeout", "120000") +
            listOf("--reporter", "json", "--reporter-option", "output=$mochaReport")
        val options: dynamic = js("({})")
        options.env = env
        options.cwd = nodeProcess.cwd()
        val child = nodeChildProcess.spawn(nodeProcess.execPath, args.toTypedArray(), options)
        val output = StringBuilder()
        child.stdout.on("data") { chunk: dynamic -> output.append(chunk.toString()) }
        child.stderr.on("data") { chunk: dynamic -> output.append(chunk.toString()) }
        val code = suspendCancellableCoroutine { continuation ->
            child.on("exit") { code: Int?, _: String? -> continuation.resume(code ?: -1) }
        }
        val failures = if (nodeFs.existsSync(mochaReport) as Boolean) {
            js("JSON.stringify")(js("JSON.parse")(nodeFs.readFileSync(mochaReport, "utf8")).failures) as String
        } else {
            "no mocha report"
        }
        return code to (failures + "\n" + output.toString().takeLast(2000))
    }

    /** An HTTP proxy on 127.0.0.1 that records each target (`CONNECT` or absolute-form) and refuses it. */
    private class RecordingProxy private constructor(private val server: dynamic, val seen: MutableList<String>) {
        val url: String get() = "http://127.0.0.1:${server.address().port}"

        fun close() {
            server.close()
            runCatching { server.closeAllConnections() }
        }

        companion object {
            suspend fun start(): RecordingProxy {
                val seen = mutableListOf<String>()
                val server = create(envProxyHttp) { target: String -> seen += target }
                suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
                return RecordingProxy(server, seen)
            }

            private val create: dynamic = js(
                """
                (function (http, onTarget) {
                  const server = http.createServer((req, res) => {
                    try { onTarget(new URL(req.url).host); } catch (e) { onTarget(req.url); }
                    res.statusCode = 403; res.end();
                  });
                  server.on('connect', (req, socket) => {
                    onTarget(req.url);
                    socket.on('error', () => {});
                    socket.end('HTTP/1.1 403 Refused\r\n\r\n');
                  });
                  return server;
                })
                """,
            )
        }
    }

    private companion object {
        const val CHILD_REPORT = "ENV_PROXY_CHILD_REPORT"
        const val CHILD_DMARKET = "ENV_PROXY_CHILD_DMARKET"
        const val CHILD_STEAM = "ENV_PROXY_CHILD_STEAM"
        const val CHILD_HOST_APP = "ENV_PROXY_CHILD_HOST_APP"
        val STEPS = listOf("dmarketKeyCheck", "trackerHeartbeat", "steamDirect", "proofLeg", "hostFetch")
        val PROXY_NAME = Regex("^(HTTP_PROXY|HTTPS_PROXY|ALL_PROXY|NO_PROXY|NODE_USE_ENV_PROXY)$", RegexOption.IGNORE_CASE)

        /** Sends its Steam leg on its own global `fetch` and prints the status; then proves. */
        const val LEG_CHILD = """
process.on('message', async (raw) => {
  const msg = JSON.parse(raw);
  if (msg.type === 'prove') {
    let leg;
    try { leg = String((await fetch('__STEAM__')).status); } catch (e) { leg = 'failed ' + (e.cause && e.cause.message || e.message); }
    console.log('leg ' + leg);
    process.send(JSON.stringify({ type: 'headers_wanted', id: msg.id }));
  } else if (msg.type === 'headers') {
    process.send(JSON.stringify({ type: 'proved', id: msg.id, presentation: 'cHJvb2Y=' }));
  }
});
process.on('disconnect', () => process.exit(0));
"""
    }
}
