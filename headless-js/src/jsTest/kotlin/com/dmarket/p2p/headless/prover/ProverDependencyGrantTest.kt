package com.dmarket.p2p.headless.prover

import com.dmarket.p2p.headless.TestClock
import com.dmarket.p2p.headless.node.join
import com.dmarket.p2p.headless.node.nodeFs
import com.dmarket.p2p.headless.node.tempDir
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a pool does with the dependencies its child script imports: it grants the ones installed, and refuses to start without the rest. */
class ProverDependencyGrantTest {
    private suspend fun script(source: String): String {
        val dir = nodeFs.realpathSync(tempDir()) as String
        return join(dir, "child.mjs").also { nodeFs.writeFileSync(it, source) }
    }

    private suspend fun pool(script: String) = ProverPoolHost(
        script = script,
        args = emptyList(),
        settings = ProverSettings(notaryUrl = "wss://notary.test/provenance/v1/", threadCount = 1, assetsDir = tempDir()),
        clock = TestClock(),
        size = 1,
    )

    @Test
    fun a_pool_whose_child_imports_a_missing_dependency_is_refused_without_naming_a_path() = runTest {
        val child = script("import { WebSocket } from 'no-such-dependency';\nimport os from 'node:os';\n")
        val error = runCatching { pool(child) }.exceptionOrNull()
        assertEquals("prover files not found: the dependency no-such-dependency cannot be resolved", error?.message)
        assertTrue(!error?.message.orEmpty().contains(child))
    }

    @Test
    fun a_missing_dependency_is_found_in_a_file_the_child_imports_by_relative_path() = runTest {
        val child = script("import './bundle.mjs';\n")
        nodeFs.writeFileSync(
            join(nodeFs.realpathSync(join(child, "..")) as String, "bundle.mjs"),
            "import x from\n  'no-such-dependency/sub.js';\n",
        )
        val error = runCatching { pool(child) }.exceptionOrNull()
        assertEquals("prover files not found: the dependency no-such-dependency cannot be resolved", error?.message)
    }

    @Test
    fun node_builtins_are_not_dependencies() = runTest {
        val child = script("import os from 'node:os';\nimport fs from 'fs';\n")
        assertEquals(emptyList(), proverDependencyRoots(child))
    }
}
