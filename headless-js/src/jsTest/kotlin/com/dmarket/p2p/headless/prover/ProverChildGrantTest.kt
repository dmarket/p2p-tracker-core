package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.distributedDir
import com.dmarket.p2p.headless.golden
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

/**
 * The real packed `prover-child.mjs` and the real bundle, started under the flags the pool gives every child, from
 * an npm layout whose dependency (`ws`) sits outside the package: hoisted to the root `node_modules`, or reached
 * through a symlink into a store as pnpm lays it out. Nothing here is a fake child: the child must reach its IPC
 * and answer, and what it was not granted (a data file, a write) stays refused.
 */
class ProverChildGrantTest {
    @Test
    fun a_confined_child_starts_when_its_dependency_is_hoisted_outside_the_package() = runTest {
        val layout = layout(symlinked = false)
        assertChildReachesIpc(layout)
    }

    @Test
    fun a_confined_child_starts_when_its_dependency_is_reached_through_a_symlink() = runTest {
        val layout = layout(symlinked = true)
        assertChildReachesIpc(layout)
    }

    @Test
    fun a_confined_child_still_cannot_read_the_data_dir_or_write() = runTest {
        val layout = layout(symlinked = false)
        val flags = proverPermissionArgs(layout.script, layout.assets)
        val secret = join(layout.dataDir, "state.json")
        nodeFs.writeFileSync(secret, "secret")
        val read =
            confinedRun(
                flags,
                "import fs from 'node:fs'; try { fs.readFileSync(process.argv[1]); console.log('READ'); } catch (e) { console.log(e.code); }",
                secret,
            )
        assertEquals("ERR_ACCESS_DENIED", read.trim(), "a data file must stay unreadable")
        val target = join(layout.dataDir, "written.txt")
        val write =
            confinedRun(
                flags,
                "import fs from 'node:fs'; try { fs.writeFileSync(process.argv[1], 'x'); console.log('WROTE'); } catch (e) { console.log(e.code); }",
                target,
            )
        assertEquals("ERR_ACCESS_DENIED", write.trim(), "a write must stay refused")
        assertTrue(!(nodeFs.existsSync(target) as Boolean))
    }

    private class Layout(val script: String, val assets: String, val dataDir: String)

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
        val wsRoot = nodePath.dirname(resolver.resolve("ws/package.json") as String) as String
        val plain: dynamic = js("({recursive: true})")
        if (symlinked) {
            val store = join(root, ".store", "ws@8")
            nodeFs.cpSync(wsRoot, store, plain)
            nodeFs.symlinkSync(store, join(modules, "ws"), "dir")
        } else {
            nodeFs.cpSync(wsRoot, join(modules, "ws"), plain)
        }
        val assets = join(root, "assets")
        val dataDir = join(root, "data")
        val mk: dynamic = js("({recursive: true})")
        nodeFs.mkdirSync(assets, mk)
        nodeFs.mkdirSync(dataDir, mk)
        return Layout(script = join(pkg, "prover-child.mjs"), assets = assets, dataDir = dataDir)
    }

    private suspend fun assertChildReachesIpc(layout: Layout) {
        val flags = proverPermissionArgs(layout.script, layout.assets)
        val env: dynamic = js("({})")
        minimalProverEnv().forEach { (key, value) -> env[key] = value }
        val options: dynamic = js("({stdio: ['ignore', 'pipe', 'pipe', 'ipc'], serialization: 'json'})")
        options.execArgv = flags.toTypedArray()
        options.env = env
        val child = nodeChildProcess.fork(realPath(layout.script), emptyArray<String>(), options)
        val output = StringBuilder()
        child.stdout.on("data") { data: dynamic -> output.append(data.toString() as String) }
        child.stderr.on("data") { data: dynamic -> output.append(data.toString() as String) }
        val prove = JSON.parse<dynamic>(golden("prover-ipc-prove.json"))
        prove.settings.assetsDir = realPath(layout.assets)
        val first = Promise<String> { resolve, _ ->
            child.on("exit") { code: dynamic, signal: dynamic -> resolve("exited ${code ?: signal}: $output") }
            child.on("message") { _: dynamic -> resolve("ipc") }
            child.send(JSON.stringify(prove))
        }.await()
        child.removeAllListeners("exit")
        child.kill("SIGKILL")
        assertEquals("ipc", first)
    }

    private suspend fun confinedRun(flags: List<String>, code: String, argument: String): String {
        val args = flags.toTypedArray() + arrayOf("--input-type=module", "-e", code, argument)
        val options: dynamic = js("({encoding: 'utf8', timeout: 20000})")
        val result = nodeChildProcess.spawnSync(nodeProcess.execPath, args, options)
        return result.stdout as String
    }
}
