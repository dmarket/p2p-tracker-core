package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.STEAM_ID
import com.dmarket.p2p.headless.TestClock
import com.dmarket.p2p.headless.distributedDir
import com.dmarket.p2p.headless.golden
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeModule
import com.dmarket.p2p.headless.node.nodePath
import com.dmarket.p2p.headless.node.tempDir
import com.dmarket.p2p.headless.steamToken
import com.dmarket.p2p.tracker.notary.HostedProofRequest
import com.dmarket.p2p.tracker.notary.NotaryProofRequest
import com.dmarket.p2p.tracker.notary.NotaryUpgradeHeaders
import com.dmarket.p2p.tracker.notary.ProofFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@JsModule("node:net")
@JsNonModule
private external val nodeNet: dynamic

/**
 * The exact set of paths a confined prover child may read, and what it may reach on the network, for the real packed
 * child script in a hoisted and in a symlinked (pnpm-style) layout; and how the dependencies are found: in a
 * CommonJS executable, and when a package's `exports` hides its `package.json`.
 */
class ProverGrantSetTest {
    private class Layout(val script: String, val assets: String, val pkgDir: String, val wsRoot: String, val wsLink: String?)

    private suspend fun layout(symlinked: Boolean): Layout {
        val root = nodeFs.realpathSync(tempDir()) as String
        val modules = join(root, "node_modules")
        val pkg = join(modules, "@dmarket", "p2p-tracker-headless")
        val skip = setOf("pkg", "transport")
        val copyOptions: dynamic = js("({recursive: true})")
        copyOptions.filter = { source: String, _: String ->
            val name = nodePath.basename(source) as String
            name !in skip && !name.endsWith(".tgz") && !name.endsWith(".map")
        }
        nodeFs.cpSync(distributedDir(), pkg, copyOptions)
        val resolver = nodeModule.createRequire(join(distributedDir(), "p2p-tracker-headless.mjs"))
        val source = nodePath.dirname(resolver.resolve("ws/package.json") as String) as String
        val plain: dynamic = js("({recursive: true})")
        val link = join(modules, "ws")
        val real: String
        if (symlinked) {
            real = join(root, ".store", "ws@8")
            nodeFs.cpSync(source, real, plain)
            nodeFs.symlinkSync(real, link, "dir")
        } else {
            real = link
            nodeFs.cpSync(source, link, plain)
        }
        val assets = join(root, "assets")
        nodeFs.mkdirSync(assets, plain)
        return Layout(join(pkg, "prover-child.mjs"), assets, nodeFs.realpathSync(pkg) as String, real, if (symlinked) link else null)
    }

    private fun reads(flags: List<String>): Set<String> =
        flags.filter { it.startsWith("--allow-fs-read=") }.map { it.removePrefix("--allow-fs-read=") }.toSet()

    @Test
    fun the_hoisted_layout_grants_exactly_the_package_the_assets_and_the_dependency_root() = runTest {
        val layout = layout(symlinked = false)
        val flags = proverPermissionArgs(layout.script, layout.assets)
        assertEquals(setOf(layout.pkgDir, realPath(layout.assets), layout.wsRoot), reads(flags))
    }

    @Test
    fun the_symlinked_layout_grants_exactly_the_package_the_assets_the_link_and_the_real_root() = runTest {
        val layout = layout(symlinked = true)
        val flags = proverPermissionArgs(layout.script, layout.assets)
        assertEquals(setOf(layout.pkgDir, realPath(layout.assets), layout.wsLink!!, layout.wsRoot), reads(flags))
    }

    @Test
    fun a_commonjs_executable_gets_the_dependency_grant_of_the_esm_child() = runTest {
        val root = nodeFs.realpathSync(tempDir()) as String
        val ws = join(root, "node_modules", "ws")
        val plain: dynamic = js("({recursive: true})")
        nodeFs.mkdirSync(ws, plain)
        nodeFs.writeFileSync(join(ws, "package.json"), """{"name":"ws","version":"1.0.0","main":"index.js"}""")
        nodeFs.writeFileSync(join(ws, "index.js"), "module.exports = {};")
        nodeFs.writeFileSync(join(root, "lib.js"), "const x = require(\"ws\");\nmodule.exports = x;\n")
        val script = join(root, "app.js")
        nodeFs.writeFileSync(script, "const os = require('node:os');\nconst lib = require('./lib.js');\n")
        assertEquals(listOf(ws), proverDependencyRoots(script).distinct())
    }

    @Test
    fun a_commonjs_executable_with_a_missing_dependency_is_refused_naming_the_package() = runTest {
        val root = nodeFs.realpathSync(tempDir()) as String
        val script = join(root, "app.js")
        nodeFs.writeFileSync(script, "const x = require('no-such-dependency');\n")
        val error = runCatching { proverDependencyRoots(script) }.exceptionOrNull()
        assertEquals("prover files not found: the dependency no-such-dependency cannot be resolved", error?.message)
    }

    @Test
    fun a_dependency_whose_exports_hide_its_package_json_is_found() = runTest {
        val root = nodeFs.realpathSync(tempDir()) as String
        val dep = join(root, "node_modules", "sealed")
        val plain: dynamic = js("({recursive: true})")
        nodeFs.mkdirSync(dep, plain)
        nodeFs.writeFileSync(join(dep, "package.json"), """{"name":"sealed","version":"1.0.0","exports":{".":"./index.js"}}""")
        nodeFs.writeFileSync(join(dep, "index.js"), "module.exports = {};")
        val script = join(root, "child.mjs")
        nodeFs.writeFileSync(script, "import sealed from 'sealed';\n")
        assertEquals(listOf(dep), proverDependencyRoots(script).distinct())
    }

    @Test
    fun the_real_child_under_the_production_flags_connects_to_the_notary_in_both_layouts() = runTest {
        for (symlinked in listOf(false, true)) {
            val layout = layout(symlinked)
            val flags = proverPermissionArgs(layout.script, distributedDir())
            val run = runRealChild(layout, flags)
            assertEquals(1, run.connections, "symlinked=$symlinked flags=$flags answer=${run.answer}")
        }
    }

    @Test
    fun the_real_pool_child_reaches_the_loopback_notary() = runTest {
        val layout = layout(symlinked = false)
        val notary = LoopbackNotary.start()
        val pool = ProverPoolHost(
            layout.script,
            emptyList(),
            ProverSettings(notaryUrl = notary.url, threadCount = 1, assetsDir = distributedDir()),
            TestClock(),
            size = 1,
        )
        try {
            val proof = HostedProofRequest(
                NotaryProofRequest(dealId = "deal-1", subjectSteamId = STEAM_ID, steamOfferId = "555", kind = "TRADE_OFFER"),
                steamAccessToken = steamToken(exp = Clock.System.now() + 2.hours),
                steamSessionId = "acct-a",
            )
            // A refused connection is retried by the pool, so the proof is not awaited: the connection is what is awaited.
            val outcome = CoroutineScope(Dispatchers.Default).async {
                pool.prove("acct-a", null, proof, { NotaryUpgradeHeaders(mapOf("X-Api-Key" to "k")) })
            }
            val reached = withContext(Dispatchers.Default) {
                withTimeoutOrNull(20.seconds) {
                    while (notary.connections == 0 && !outcome.isCompleted) delay(50)
                    notary.connections
                }
            }
            assertEquals(
                1,
                reached,
                "the pool's child must open the notary connection: ${if (outcome.isCompleted) outcome.getCompleted() else "no answer"}",
            )
        } finally {
            pool.close()
            notary.stop()
        }
    }

    @Test
    fun without_the_network_grant_the_real_child_opens_no_connection_and_answers_notary_unreachable() = runTest {
        val layout = layout(symlinked = false)
        val flags = proverPermissionArgs(layout.script, distributedDir())
        if ("--allow-net" !in flags) {
            println("skipped: this Node has no network permission scope, so the child is not confined on the network")
            return@runTest
        }
        val run = runRealChild(layout, flags - "--allow-net")
        assertEquals(0, run.connections, "without --allow-net the child must not reach the notary: ${run.answer}")
        val failure = (run.answer as? FromChild.Failed)?.failure
        assertTrue(failure is ProofFailure.NotaryUnreachable, "expected notary_unreachable, got ${run.answer}")
    }

    @Test
    fun the_network_grant_is_never_accompanied_by_a_write_or_child_process_grant() = runTest {
        val layout = layout(symlinked = false)
        val flags = proverPermissionArgs(layout.script, layout.assets)
        assertTrue(flags.none { it.startsWith("--allow-child-process") || it.startsWith("--allow-fs-write") })
    }

    private class LoopbackNotary(private val server: dynamic, val url: String) {
        var connections = 0

        fun stop() {
            server.close()
        }

        companion object {
            /** A TCP server posing as the notary: counts connections and drops them. */
            suspend fun start(): LoopbackNotary {
                var self: LoopbackNotary? = null
                val server = nodeNet.createServer { socket: dynamic ->
                    self?.let { it.connections++ }
                    socket.on("error") { _: dynamic -> }
                    socket.destroy()
                }
                val port = Promise<Int> { resolve, _ ->
                    server.listen(0, "127.0.0.1") { resolve(server.address().port as Int) }
                }.await()
                return LoopbackNotary(server, "ws://127.0.0.1:$port/provenance/v1/").also { self = it }
            }
        }
    }

    private class RealRun(val connections: Int, val answer: FromChild?)

    /** The real packed child forked under [flags]: sent a proof, it asks for headers, gets them, and answers. */
    private suspend fun runRealChild(layout: Layout, flags: List<String>): RealRun {
        val notary = LoopbackNotary.start()
        // Killed in `finally`: a child that hangs past `runTest`'s 60 s timeout, which cancels the test and so runs the
        // `finally`, would otherwise keep the test process alive.
        var child: dynamic = null
        try {
            val env: dynamic = js("({})")
            minimalProverEnv().forEach { (key, value) -> env[key] = value }
            val options: dynamic = js("({stdio: ['ignore', 'pipe', 'pipe', 'ipc'], serialization: 'json'})")
            options.execArgv = flags.toTypedArray()
            options.env = env
            child = nodeChildProcess.fork(realPath(layout.script), emptyArray<String>(), options)
            val output = StringBuilder()
            child.stdout.on("data") { data: dynamic -> output.append(data.toString() as String) }
            child.stderr.on("data") { data: dynamic -> output.append(data.toString() as String) }
            val prove = JSON.parse<dynamic>(golden("prover-ipc-prove.json"))
            prove.settings.assetsDir = realPath(distributedDir())
            prove.settings.notaryUrl = notary.url
            val answer = Promise<FromChild?> { resolve, _ ->
                child.on("exit") { _: dynamic, _: dynamic -> resolve(null) }
                child.on("message") { raw: dynamic ->
                    val message = ProverIpc.fromChild(raw as String)
                    if (message is FromChild.HeadersWanted) {
                        child.send(ProverIpc.encode(ToChild.Headers(message.id, mapOf("X-Api-Key" to "k"))))
                    } else {
                        resolve(message)
                    }
                }
                child.send(JSON.stringify(prove))
            }.await()
            return RealRun(notary.connections, answer)
        } finally {
            child?.removeAllListeners("exit")
            child?.kill("SIGKILL")
            notary.stop()
        }
    }
}
