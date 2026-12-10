package com.dmarket.p2p.headless

import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeNet
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.headless.node.tempDir
import com.dmarket.p2p.headless.prover.ProverPoolHost
import com.dmarket.p2p.headless.prover.ProverSettings
import com.dmarket.p2p.headless.proxy.allowLoopbackSteamProxy
import com.dmarket.p2p.headless.proxy.directFetchHook
import com.dmarket.p2p.headless.proxy.openSteamTunnel
import com.dmarket.p2p.tracker.adapter.host.SystemClock
import com.dmarket.p2p.tracker.net.STEAM_PROXY_UNREACHABLE_CODE
import com.dmarket.p2p.tracker.net.SteamProxy
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.NotaryUpgradeSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// An ES module has no `require`: the CONNECT stubs take Node's `http` by import, as `LoopbackProxy` does.
@JsModule("node:http")
private external val nodeHttp: dynamic

/**
 * AC-10 / AC-11 (T7): every Seller account reaches Steam only through its own Steam proxy, proofs included, and no
 * process-wide proxy variable moves a Steam byte. Three CONNECT stubs record each tunnel (target and the account's
 * `Proxy-Authorization`, which stands for its Steam identity: a TLS-wrapped cookie is not visible to a proxy): A, B and
 * an «env» stub that `HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY` and `NODE_USE_ENV_PROXY` name for the whole test.
 * Node reads `NODE_USE_ENV_PROXY` only at start-up, so setting it here moves no `fetch`: [EnvProxyProcessTest] runs a
 * Node started with it.
 *
 * Steam reads run on the production Steam transport with the library's direct sender ([directFetchHook]) replaced by
 * a recorder that refuses (so a direct request is seen and never leaves the machine); proofs run in a fake prover child that tunnels its Steam leg
 * through the proxy the host handed it and reports what it was given.
 *
 * Mutation check (run by hand, not in CI): make `SteamHttpTransport` or the prover child use an engine that honours
 * the proxy variables (an undici `EnvHttpProxyAgent`, or `NODE_USE_ENV_PROXY`); `no_process_wide_proxy_...` and
 * `two_accounts_...` must fail on «env» having seen a connection.
 *
 * The CONNECT stubs listen on 127.0.0.1, which the library refuses as a proxy host (S9); they run through the
 * internal [allowLoopbackSteamProxy] switch, absent from the public API.
 */
class ProxyIsolationTest {
    private val stubs = mutableListOf<ConnectStub>()
    private val handles = mutableListOf<Any>()
    private val pools = mutableListOf<ProverPoolHost>()
    private val sockets = mutableListOf<dynamic>()
    private val savedEnv = mutableMapOf<String, String?>()
    private val directFetches: dynamic = js("[]")

    private val steamHosts = setOf("steamcommunity.com:443", "api.steampowered.com:443")

    @BeforeTest
    fun isolate() {
        for (name in ENV_PROXY_VARIABLES) savedEnv[name] = nodeProcess.env[name] as String?
        val seen = directFetches
        directFetchHook = { input, _, _ ->
            seen.push(input)
            Promise.reject(js("new TypeError('no direct Steam request in a test')"))
        }
    }

    @AfterTest
    fun restore() {
        directFetchHook = null
        allowLoopbackSteamProxy = false
        for ((name, value) in savedEnv) if (value == null) js("delete process.env[name]") else nodeProcess.env[name] = value
        handles.forEach { runCatching { stop(it) } }
        pools.forEach { runCatching { it.close() } }
        stubs.forEach { it.close() }
        sockets.forEach { runCatching { it.close() } }
    }

    private suspend fun stub(account: String): ConnectStub = ConnectStub.start(account).also { stubs += it }

    private fun pointEnvAt(env: ConnectStub) {
        for (name in ENV_PROXY_VARIABLES) nodeProcess.env[name] = if (name == "NODE_USE_ENV_PROXY") "1" else "http://127.0.0.1:${env.port}"
    }

    private fun basic(account: String): String = "Basic " + js("Buffer").from("$account:pw").toString("base64") as String

    private fun proxyOption(url: String?): dynamic {
        val o: dynamic = js("({})")
        o.proxy = url
        return o
    }

    private val createLease = """
        {"activeTracking":[{"dealId":"deal-1","watch":["GetTradeOffer"],"role":"seller"}],
         "directives":[{"directiveId":"dir-1","action":"create_offer","dealId":"deal-1","partnerSteamId":"$OTHER_STEAM_ID",
           "assetIds":["asset-7"],"tradeToken":"tok","contextId":2}],
         "ttlSeconds":100,"linkedSteamId":"$STEAM_ID"}
    """.trimIndent()

    /** A tracker whose Steam calls go out on the production transport; [proxy] is pushed with its token. */
    private suspend fun readTracker(host: TestHost, label: String, proxy: ConnectStub?, requireProxy: Boolean = false): Any {
        val options = host.options(tempDir())
        options.accountLabel = label
        if (requireProxy) options.requireSteamProxy = true
        val handle = createHeadlessTrackerForTest(options, host.backend.engine, idleScope(), realSteam = true).also { handles += it }
        pushTradingApiKey(handle, PUBLIC_KEY, SECRET_SEED).await()
        pushSteamToken(handle, steamToken(), proxyOption(proxy?.let { "http://${it.account}:pw@127.0.0.1:${it.port}" })).await()
        return handle
    }

    private suspend fun drive(handle: Any) = withContext(Dispatchers.Default) { cycle(handle).await() }

    // ---- proofs: a fake child that tunnels through the proxy it is given ---------------------------------

    private suspend fun proverPackage(): Pair<String, String> {
        val root = fakeProverPackage("prove")
        val report = join(root, "report.jsonl")
        nodeFs.writeFileSync(join(root, "prover-child.mjs"), PROXY_CHILD)
        return root to report
    }

    /**
     * The one prover pool (size 1, the package's own settings, confined as the library's pool is) the proofs of both
     * accounts run on. A proof is handed to it as a tracker hands one: with the account's Steam proxy. A mock-Steam
     * tracker cannot hold a proxy, and a real-Steam one never sees a decisive offer read through a stub proxy, so the
     * proofs enter at the pool, where the proxy is passed to the child.
     */
    private fun proverPool(root: String): ProverPoolHost = ProverPoolHost(
        script = join(root, "prover-child.mjs"),
        args = emptyList(),
        settings = ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 1, assetsDir = root),
        clock = SystemClock(),
        size = 1,
        // A confined child writes no file: it prints its report, and the host files it.
        onLine = { _, _, line ->
            if (line.startsWith("proxy-report ")) {
                val report = js("JSON.parse")(line.removePrefix("proxy-report "))
                val hex = report.proxyUser as String?
                if (hex != null) report.proxyUser = js("Buffer").from(hex, "hex").toString("utf8")
                nodeFs.appendFileSync(reportPath(root), (js("JSON.stringify")(report) as String) + "\n")
            }
        },
    ).also { pools += it }

    private fun reportPath(root: String) = join(root, "report.jsonl")

    private val upgrade =
        NotaryUpgradeSigner { NotaryUpgradeHeaders(mapOf("X-Api-Key" to "k", "X-Sign-Date" to "1", "X-Request-Sign" to "s")) }

    /** One proof of [stub]'s account on [pool], through that account's own proxy. */
    private suspend fun prove(pool: ProverPoolHost, stub: ConnectStub, dealId: String) = withContext(Dispatchers.Default) {
        val request = NotaryProofRequest(dealId = dealId, subjectSteamId = STEAM_ID, steamOfferId = "555", kind = "TRADE_OFFER")
        val proof = HostedProofRequest(
            request,
            steamAccessToken = steamToken(),
            steamSessionId = stub.account,
            steamProxy = SteamProxy.parse("http://${stub.account}:pw@127.0.0.1:${stub.port}"),
        )
        pool.prove(stub.account, null, proof, upgrade)
    }

    private fun reports(path: String): List<dynamic> {
        if (!(nodeFs.existsSync(path) as Boolean)) return emptyList()
        return (nodeFs.readFileSync(path, "utf8") as String).lines().filter { it.isNotBlank() }.map { js("JSON.parse")(it) }
    }

    /** A proof runs in a child process on its own clock: wait, in real time, until [count] legs have reported and tunnelled. */
    private suspend fun awaitLegs(path: String, count: Int) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        while (reports(path).size < count) {
            check(started.elapsedNow() < 10.seconds) { "timed out waiting for $count proof legs: ${reports(path).size}" }
            delay(20.milliseconds)
        }
        delay(200.milliseconds)
    }

    private fun connectsOf(stub: ConnectStub) = stub.connects.map { it.first to it.second }

    private fun assertOnlyOwn(stub: ConnectStub) {
        assertTrue(stub.connects.isNotEmpty(), "${stub.account}'s proxy saw nothing")
        assertTrue(
            stub.connects.all {
                it.second == basic(stub.account)
            },
            "${stub.account}'s proxy saw another account: ${connectsOf(stub)}",
        )
        assertTrue(stub.connects.all { it.first in steamHosts }, "only Steam is tunnelled: ${connectsOf(stub)}")
    }

    // ---- AC-10 / AC-11 -----------------------------------------------------------------------------------

    @Test
    fun two_accounts_each_reach_steam_only_through_their_own_proxy_proofs_included_and_a_dead_proxy_falls_back_nowhere() = runTest {
        allowLoopbackSteamProxy = true
        val a = stub("acct-a")
        val b = stub("acct-b")
        val env = stub("acct-env")
        pointEnvAt(env)
        val (root, report) = proverPackage()
        val pool = proverPool(root)

        // Steam reads, one per account.
        val hostA = TestHost().apply { backend.heartbeatBody = createLease }
        val hostB = TestHost().apply { backend.heartbeatBody = createLease }
        val readA = readTracker(hostA, "acct-a", a)
        val readB = readTracker(hostB, "acct-b", b)
        drive(readA)
        drive(readB)

        // One proof per account on the one pool.
        prove(pool, a, "deal-a")
        prove(pool, b, "deal-b")
        awaitLegs(report, 2)

        val legs = reports(report)
        assertEquals(setOf(a.account, b.account), legs.map { it.proxyUser as String }.toSet(), "each proof tunnelled: $legs")
        assertOnlyOwn(a)
        assertOnlyOwn(b)
        assertTrue(a.connects.size >= 2 && b.connects.size >= 2, "reads and proofs both: ${connectsOf(a)} / ${connectsOf(b)}")
        assertEquals(emptyList(), env.connects, "the process-wide proxy saw a Steam connection")
        assertEquals(0, (directFetches.length as Number).toInt(), "a Steam read went direct: ${JSON.stringify(directFetches)}")

        // A's proxy dies; both go again.
        a.close()
        val sentToB = b.connects.size
        drive(readA)
        drive(readB)
        assertEquals(true, trackerState(readA).steamProxyUnreachable)
        assertEquals(false, trackerState(readB).steamProxyUnreachable, "B is unaffected")
        assertTrue(b.connects.size > sentToB && b.connects.all { it.second == basic(b.account) })
        assertEquals(0, (directFetches.length as Number).toInt(), "the dead proxy's account sent from the machine's own address")
        assertEquals(emptyList(), env.connects)
    }

    @Test
    fun no_process_wide_proxy_carries_a_steam_request_or_reaches_the_prover_child() = runTest {
        allowLoopbackSteamProxy = true
        val own = stub("acct-a")
        val env = stub("acct-env")
        pointEnvAt(env)
        val (root, report) = proverPackage()
        val pool = proverPool(root)

        val readHost = TestHost().apply { backend.heartbeatBody = createLease }
        drive(readTracker(readHost, "acct-a", own))
        prove(pool, own, "deal-1")
        awaitLegs(report, 1)

        assertOnlyOwn(own)
        assertEquals(emptyList(), env.connects, "the process-wide proxy carried a Steam request")
        val child = reports(report).single()
        assertEquals(
            emptyList(),
            (child.proxyVariables as Array<String>).toList(),
            "the prover child's environment carries proxy variables",
        )
    }

    @Test
    fun an_account_without_a_proxy_and_without_proxy_required_goes_direct_never_via_the_env_proxy() = runTest {
        allowLoopbackSteamProxy = true
        val env = stub("acct-env")
        pointEnvAt(env)
        val host = TestHost().apply { backend.heartbeatBody = createLease }

        drive(readTracker(host, "acct-c", proxy = null, requireProxy = false))

        assertEquals(emptyList(), env.connects, "the process-wide proxy carried a Steam request")
        val direct = (directFetches.unsafeCast<Array<String>>()).toList()
        assertTrue(direct.isNotEmpty() && direct.all { "steamcommunity.com" in it || "api.steampowered.com" in it }, "went direct: $direct")
    }

    @Test
    fun the_sent_offers_read_before_a_create_goes_through_the_accounts_own_proxy_and_a_dead_proxy_ends_the_create_not_sent() = runTest {
        allowLoopbackSteamProxy = true
        val live = stub("acct-a")
        val env = stub("acct-env")
        pointEnvAt(env)
        val liveHost = TestHost().apply { backend.heartbeatBody = createLease }
        drive(readTracker(liveHost, "acct-a", live))
        assertTrue(
            live.connects.any {
                it.first == "api.steampowered.com:443"
            },
            "the sent-offers read used the account's proxy: ${connectsOf(live)}",
        )
        assertOnlyOwn(live)

        val dead = stub("acct-b")
        dead.close()
        val deadHost = TestHost().apply { backend.heartbeatBody = createLease }
        val handle = readTracker(deadHost, "acct-b", dead)
        drive(handle)

        assertTrue(deadHost.backend.requested.none { it.endsWith("/p2p/ext/trade-actions") }, "the create was not reported failed")
        val deferred = deadHost.events.map { js("JSON.parse")(it) }.filter { it.event == "SteamWriteDeferred" }
        assertEquals(listOf(reasons().steamProxyUnreachable), deferred.map { it.reason as String })
        assertEquals(0, (directFetches.length as Number).toInt(), "nothing went direct: ${JSON.stringify(directFetches)}")
        assertEquals(emptyList(), env.connects)
        assertEquals(true, trackerState(handle).steamProxyUnreachable)
    }

    // ---- S9: where the proxy is, and what a failure says -------------------------------------------------

    @Test
    fun a_proxy_host_that_is_loopback_link_local_or_metadata_is_refused_before_any_connection() = runTest {
        withContext(Dispatchers.Default) {
            allowLoopbackSteamProxy = false
            val listener = Listener.start().also { sockets.add(it.server) }
            val hosts = listOf(
                "127.0.0.1",
                "127.0.0.2",
                "localhost", // a name that resolves to 127.0.0.1
                "[::1]",
                "169.254.169.254",
                "169.254.1.1",
                "[fe80::1]",
                "[fd00:ec2::254]",
                "100.100.100.200", // Alibaba Cloud's metadata
                "[::ffff:100.100.100.200]",
                "168.63.129.16", // Azure's host endpoint
            )
            for (host in hosts) {
                val error: dynamic = runCatching {
                    openSteamTunnel(SteamProxy.parse("http://u:p@$host:${listener.port}"), "steamcommunity.com", 443)
                        .unsafeCast<Promise<Any?>>().await()
                }.exceptionOrNull()
                assertEquals(STEAM_PROXY_UNREACHABLE_CODE, error?.code, host)
                assertEquals(FIXED_MESSAGE, error.message, host)
            }
            assertEquals(0, listener.accepted(), "a refused proxy host was connected to")
        }
    }

    @Test
    fun every_tunnel_failure_is_one_code_with_one_fixed_message() = runTest {
        withContext(Dispatchers.Default) {
            allowLoopbackSteamProxy = true
            val refusing407 = stub("acct-a").also { it.close() }
            val refused = LoopbackPorts.closed()
            val hangingUp: dynamic = nodeNet.createServer { socket: dynamic -> socket.end() }
            sockets.add(hangingUp)
            Promise<Unit> { resolve, _ -> hangingUp.listen(0, "127.0.0.1") { resolve(Unit) } }.await()
            val hangingPort = (hangingUp.address().port as Number).toInt()
            val answering407 = com.dmarket.p2p.headless.node.LoopbackProxy.start(refuseWith = 407)
            val answering502 = com.dmarket.p2p.headless.node.LoopbackProxy.start(refuseWith = 502)
            try {
                val urls = listOf(
                    "http://u:p@127.0.0.1:$refused",
                    "http://u:p@127.0.0.1:${refusing407.port}",
                    "http://u:p@127.0.0.1:$hangingPort",
                    answering407.url,
                    answering502.url,
                )
                val messages = urls.map { url ->
                    val error: dynamic = runCatching {
                        openSteamTunnel(SteamProxy.parse(url), "steamcommunity.com", 443, 2_000).unsafeCast<Promise<Any?>>().await()
                    }.exceptionOrNull()
                    assertEquals(STEAM_PROXY_UNREACHABLE_CODE, error?.code, url)
                    error.message as String
                }
                assertEquals(setOf(FIXED_MESSAGE), messages.toSet(), "the causes are told apart: $messages")
                for (word in listOf("ECONNREFUSED", "407", "502", "HTTP", "closed", "127.0.0.1")) {
                    assertFalse(word in FIXED_MESSAGE, "the fixed message names a cause: $word")
                }
            } finally {
                answering407.close()
                answering502.close()
            }
        }
    }

    /** A raw TCP listener that only counts the connections it took. */
    private class Listener(val server: dynamic, val accepted: () -> Int) {
        val port: Int get() = (server.address().port as Number).toInt()

        companion object {
            suspend fun start(): Listener {
                var count = 0
                val server: dynamic = nodeNet.createServer { socket: dynamic ->
                    count++
                    socket.on("error") { _: dynamic -> }
                    socket.destroy()
                }
                suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
                return Listener(server) { count }
            }
        }
    }

    private object LoopbackPorts {
        suspend fun closed(): Int = com.dmarket.p2p.headless.node.LoopbackProxy.closedPort()
    }

    /**
     * A CONNECT proxy on 127.0.0.1 for [account]: records `target to Proxy-Authorization`, answers `200` and hangs up
     * (so nothing reaches Steam and a TLS handshake over it fails, which is not "the proxy is unreachable").
     */
    class ConnectStub private constructor(
        private val server: dynamic,
        val account: String,
        val connects: MutableList<Pair<String, String?>>,
        /** Read once at start: a closed server has no address, and a dead proxy's URL must still name its port. */
        val port: Int,
    ) {
        fun close() {
            runCatching { server.close() }
            runCatching { server.closeAllConnections() }
        }

        companion object {
            suspend fun start(account: String): ConnectStub {
                val connects = mutableListOf<Pair<String, String?>>()
                val server = create(nodeHttp) { target: String, auth: String? -> connects += target to auth }
                suspendCancellableCoroutine { continuation -> server.listen(0, "127.0.0.1") { continuation.resume(Unit) } }
                return ConnectStub(server, account, connects, (server.address().port as Number).toInt())
            }

            private val create: dynamic = js(
                """
                (function (http, onConnect) {
                  const server = http.createServer((req, res) => { res.statusCode = 405; res.end(); });
                  server.on('connect', (req, socket) => {
                    onConnect(req.url, req.headers['proxy-authorization'] || null);
                    socket.on('error', () => {});
                    socket.end('HTTP/1.1 200 Connection Established\r\n\r\n');
                  });
                  return server;
                })
                """,
            )
        }
    }

    private companion object {
        val ENV_PROXY_VARIABLES = listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NODE_USE_ENV_PROXY")

        /** The one message every tunnel failure carries: not an errno, not an HTTP status, not an address. */
        const val FIXED_MESSAGE = "the Steam proxy is unreachable"

        /** Tunnels the Steam leg through the proxy the host handed it; reports who it tunnelled for and its proxy variables. */
        const val PROXY_CHILD = """
import net from 'node:net';
function tunnel(url) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const s = net.connect(Number(u.port), u.hostname, () => {
      const auth = Buffer.from(decodeURIComponent(u.username) + ':' + decodeURIComponent(u.password)).toString('base64');
      s.write('CONNECT steamcommunity.com:443 HTTP/1.1\r\nHost: steamcommunity.com:443\r\nProxy-Authorization: Basic ' + auth + '\r\n\r\n');
    });
    s.once('data', (d) => { s.destroy(); /^HTTP\/1\.1 2/.test(d.toString()) ? resolve() : reject(new Error('refused')); });
    s.on('error', reject);
  });
}
process.on('message', async (raw) => {
  const msg = JSON.parse(raw);
  if (msg.type === 'prove') {
    const proxyVariables = Object.keys(process.env).filter((k) => /^(HTTP|HTTPS|ALL)_PROXY$|^NODE_USE_ENV_PROXY$/i.test(k));
    const user = msg.steamProxy ? decodeURIComponent(new URL(msg.steamProxy).username) : null;
    // The host redacts a proxy's credentials from every line a child prints: the user goes out hex-encoded.
    console.log('proxy-report ' + JSON.stringify({ proxyUser: user && Buffer.from(user).toString('hex'), proxyVariables }));
    if (msg.steamProxy) {
      try { await tunnel(msg.steamProxy); } catch (e) {
        process.send(JSON.stringify({ type: 'failed', id: msg.id, failure: { type: 'other', detail: 'tunnel failed' } }));
        return;
      }
    }
    process.send(JSON.stringify({ type: 'headers_wanted', id: msg.id }));
  } else if (msg.type === 'headers') {
    process.send(JSON.stringify({ type: 'proved', id: msg.id, presentation: 'cHJvb2Y=' }));
  }
});
process.on('disconnect', () => process.exit(0));
"""
    }
}
