package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.node.nodeChildProcess
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.nodeModule
import com.dmarket.p2p.headless.node.nodePath
import com.dmarket.p2p.headless.node.nodeProcess
import com.dmarket.p2p.tracker.notary.IssuanceMode
import com.dmarket.p2p.tracker.notary.ProverCapabilities

/**
 * Check once when a host is built, before a deal can start a prover. MPC retains its existing lazy loading.
 * The synchronous headless factory cannot await ESM imports. A bounded Node probe imports only the JS glue,
 * without compiling WASM, creating workers, or connecting. This also works on Node 22 before require(ESM).
 * Public for the SDK in this repository; not exported to the JS facade.
 */
fun checkProverAssets(assetsDir: String, mode: IssuanceMode, transport: String) {
    if (mode == IssuanceMode.MPC && transport == "direct") return
    val options: dynamic = js("({encoding: 'utf8', timeout: 10000, killSignal: 'SIGKILL', maxBuffer: 16384})")
    val env: dynamic = js("({})")
    minimalProverEnv().forEach { (key, value) -> env[key] = value }
    options.env = env
    val capabilities = runCatching {
        val result = nodeChildProcess.spawnSync(nodeProcess.execPath, arrayOf("--input-type=module", "-e", PROBE, assetsDir), options)
        check(result.status == 0)
        val exports: dynamic = js("JSON.parse")(result.stdout)
        ProverCapabilities(proxy = exports.proxy == true, egress = exports.egress == true)
    }.getOrElse { error("prover assets could not be inspected: check the installed JS modules") }
    capabilities.requireSupport(mode, transport)
}

private const val PROBE = """
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = process.argv[1];
try {
    const wasm = await import(pathToFileURL(resolve(root, 'pkg/client_wasm.js')).href);
    const transport = await import(pathToFileURL(resolve(root, 'transport/dist/index.js')).href);
    process.stdout.write(JSON.stringify({
        proxy: typeof wasm.proveProxy === 'function' && typeof transport.createProxyProver === 'function',
        egress: typeof transport.connectEgressNotary === 'function',
    }));
} catch {
    process.exitCode = 1;
}
"""

/**
 * The flags that confine a prover child under Node's permission model: it reads only the directory of [script] (its
 * package: sibling bundle and `node_modules`), [assetsDir] (the prover's glue and WASM) and the package root of each
 * runtime dependency the child imports ([proverDependencyRoots]), wherever the installer put it; it writes nothing and
 * spawns no process; credentials and the Steam session reach it over IPC, never through the files it may read.
 * Workers stay allowed: the prover's threads need them. Where the running Node has a network permission scope
 * (`--allow-net`, Node 26 and later), the child is granted it: its notary and tunnel connections need it. Older
 * Nodes have no such scope and refuse the flag, so it is passed only where the Node lists it.
 *
 * Throws "prover files not found" when a dependency the child imports is not installed.
 *
 * Node 22 before the flag was stabilised names it `--experimental-permission`.
 */
internal fun proverPermissionArgs(script: String, assetsDir: String): List<String> {
    val stable = nodeProcess.allowedNodeEnvironmentFlags?.has("--permission") == true
    val reads = listOf(nodePath.dirname(realPath(script)) as String, realPath(assetsDir)) + proverDependencyRoots(script)
    val network = nodeProcess.allowedNodeEnvironmentFlags?.has("--allow-net") == true
    return listOf(if (stable) "--permission" else "--experimental-permission") +
        reads.distinct().map { "--allow-fs-read=$it" } +
        "--allow-worker" +
        listOfNotNull("--allow-net".takeIf { network })
}

/**
 * The paths to grant for each runtime dependency [script] imports: its real package root, resolved from the script the
 * way the child will import it and followed through symlinks (a pnpm store, a linked workspace); and, when the
 * installer reached it through a link, that link too, because Node's resolver reads the dependency's `package.json`
 * by the link's own path before it follows it. The dependencies are the bare imports of the script and of the files it
 * imports or requires by relative path, read from the files themselves (ESM `import` and `export … from` as well as
 * CommonJS `require`): what the build ships is what is granted, with no list to keep in step. A package is found
 * through its entry point, so one whose `exports` hide `package.json` is found too. Throws "prover files not found", naming the dependency and no path.
 */
internal fun proverDependencyRoots(script: String): List<String> {
    val entry = realPath(script)
    val resolver = nodeModule.createRequire(entry)
    return bareImports(entry).flatMap { name ->
        val root = packageRoot(resolver, entry, name)
            ?: error("prover files not found: the dependency $name cannot be resolved")
        listOfNotNull(installedAt(entry, name), root)
    }
}

/**
 * The real package root of [name]: the directory of the nearest `package.json` named [name] above the file the
 * resolver reaches for it, or, when the package has no entry for `require`, where it is installed.
 */
private fun packageRoot(resolver: dynamic, entry: String, name: String): String? {
    val resolved = runCatching { realPath(resolver.resolve(name) as String) }.getOrNull()
        ?: return installedAt(entry, name)?.let(::realPath)
    var dir = nodePath.dirname(resolved) as String
    while (true) {
        val manifest = nodePath.join(dir, "package.json") as String
        val declared = runCatching { js("JSON.parse")(nodeFs.readFileSync(manifest, "utf8")).name as? String }.getOrNull()
        if (declared == name) return dir
        val parent = nodePath.dirname(dir) as String
        if (parent == dir) return null
        dir = parent
    }
}

/** Where [name] sits in the `node_modules` of [entry]'s directory or the first of its parents that has it, link or not. */
private fun installedAt(entry: String, name: String): String? {
    var dir = nodePath.dirname(entry) as String
    while (true) {
        val candidate = nodePath.join(dir, "node_modules", name) as String
        if (nodeFs.existsSync(nodePath.join(candidate, "package.json")) as Boolean) return candidate
        val parent = nodePath.dirname(dir) as String
        if (parent == dir) return null
        dir = parent
    }
}

/** The package names imported by bare specifier from [entry] and, transitively, from the files it imports by relative path. */
private fun bareImports(entry: String): List<String> {
    val builtins = (nodeModule.builtinModules as Array<String>).toSet()
    val visited = mutableSetOf<String>()
    val names = linkedSetOf<String>()
    val pending = ArrayDeque(listOf(entry))
    while (pending.isNotEmpty()) {
        val file = pending.removeFirst()
        if (!visited.add(file)) continue
        val source = runCatching { nodeFs.readFileSync(file, "utf8") as String }.getOrNull() ?: continue
        (IMPORT_SPECIFIER.findAll(source) + REQUIRE_SPECIFIER.findAll(source)).map { it.groupValues[1] }.forEach { specifier ->
            when {
                specifier.startsWith("./") || specifier.startsWith("../") -> {
                    val target = nodePath.resolve(nodePath.dirname(file) as String, specifier) as String
                    // `require('./lib')` leaves the extension out; take the file `require` would.
                    pending.addLast(
                        listOf(target, "$target.js", nodePath.join(target, "index.js") as String).firstOrNull(::isFile) ?: target,
                    )
                }
                specifier.startsWith("node:") -> Unit
                else -> packageName(specifier).takeIf { it !in builtins }?.let(names::add)
            }
        }
    }
    return names.toList()
}

/** `ws` for `ws` or `ws/lib/x.js`; `@scope/pkg` for `@scope/pkg/sub`. */
private fun packageName(specifier: String): String =
    specifier.split('/').let { if (specifier.startsWith("@")) it.take(2) else it.take(1) }.joinToString("/")

/** The specifier of a static `import … from '…'`, `import '…'` or `export … from '…'` statement that starts a line. */
private val IMPORT_SPECIFIER = Regex("""(?:^|\n)\s*(?:import|export)\b(?:[^;'"]*?\bfrom\b)?\s*['"]([^'"\n]+)['"]""")

/** The specifier of a `require('…')` call with a literal argument, anywhere in the source. */
private val REQUIRE_SPECIFIER = Regex("""\brequire\(\s*['"]([^'"\n]+)['"]\s*\)""")

private fun isFile(path: String): Boolean = runCatching { nodeFs.statSync(path).isFile() as Boolean }.getOrDefault(false)

/**
 * [path] with its symlinks resolved. Node checks permissions against resolved paths, so a grant through a symlink
 * (macOS `/var` temp dirs) would be denied, and a confined child is started by its resolved script path: resolving a
 * symlinked one would read the link's parent, which it may not.
 */
internal fun realPath(path: String): String = runCatching { nodeFs.realpathSync(path) as String }.getOrDefault(path)
