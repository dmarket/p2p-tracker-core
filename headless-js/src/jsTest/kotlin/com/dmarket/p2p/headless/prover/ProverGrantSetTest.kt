package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.distributedDir
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeModule
import com.dmarket.p2p.headless.node.nodePath
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.headless.node.tempDir
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
    fun a_confined_child_connects_to_a_loopback_server_in_both_layouts() = runTest {
        for (symlinked in listOf(false, true)) {
            val layout = layout(symlinked)
            assertEquals("connected", connectConfined(proverPermissionArgs(layout.script, layout.assets)), "symlinked=$symlinked")
        }
    }

    @Test
    fun the_network_grant_is_passed_exactly_where_the_node_has_a_network_scope() = runTest {
        val layout = layout(symlinked = false)
        val flags = proverPermissionArgs(layout.script, layout.assets)
        val scoped = nodeProcess.allowedNodeEnvironmentFlags?.has("--allow-net") == true
        assertEquals(scoped, "--allow-net" in flags)
        assertTrue(flags.none { it.startsWith("--allow-child-process") || it.startsWith("--allow-fs-write") })
    }

    /** A real confined process under [flags] opens a TCP connection to a server this test runs; what it printed. */
    private suspend fun connectConfined(flags: List<String>): String {
        val server = nodeNet.createServer { socket: dynamic -> socket.end() }
        val port = Promise<Int> { resolve, _ ->
            server.listen(0, "127.0.0.1") { resolve(server.address().port as Int) }
        }.await()
        try {
            val code = "const s = require('node:net').connect(Number(process.argv[1]), '127.0.0.1');" +
                "s.on('connect', () => { console.log('connected'); s.destroy(); });" +
                "s.on('error', (e) => { console.log(e.code + ' ' + e.message); });"
            val options: dynamic = js("({stdio: ['ignore', 'pipe', 'pipe']})")
            val child = nodeChildProcess.spawn(nodeProcess.execPath, flags.toTypedArray() + arrayOf("-e", code, port.toString()), options)
            val output = StringBuilder()
            child.stdout.on("data") { data: dynamic -> output.append(js("String")(data) as String) }
            child.stderr.on("data") { data: dynamic ->
                val text = js("String")(data) as String
                if (!text.contains("Warning")) output.append(text)
            }
            return Promise<String> { resolve, _ ->
                child.on("close") { _: dynamic -> resolve(output.toString().trim()) }
            }.await()
        } finally {
            server.close()
        }
    }
}
