package com.dmarket.p2p.tracker.release

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * DMA-1200 T8: the 2.0.0 release of the library is described in CHANGELOG. `VERSION_NAME=2.0.0` is set only on the
 * release branch the owner cuts, so it is not pinned here.
 */
class Release2Test {
    private fun repoFile(name: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, name)
            if (f.isFile && File(dir, "gradle.properties").isFile) return f
            dir = dir.parentFile
        }
        error("$name not found above ${File("").absolutePath}")
    }

    private val changelog get() = repoFile("CHANGELOG.md").readText()

    private fun section(heading: String): String {
        val start = changelog.indexOf("## [$heading]")
        assertTrue(start >= 0, "CHANGELOG has no `## [$heading]` section")
        val next = changelog.indexOf("\n## [", start + 1)
        return changelog.substring(start, if (next < 0) changelog.length else next)
    }

    @Test
    fun unreleased_is_turned_into_the_2_0_0_entry() {
        val unreleased = section("Unreleased")
        assertTrue(unreleased.lines().drop(1).all { it.isBlank() }, "[Unreleased] must be empty after the release")
        assertTrue(Regex("""## \[2\.0\.0] - \d{4}-\d{2}-\d{2}""").containsMatchIn(changelog), "dated 2.0.0 heading")
        assertTrue(changelog.indexOf("## [2.0.0]") < changelog.indexOf("## [1.6.0-beta]"), "2.0.0 sits above 1.6.0-beta")
    }

    @Test
    fun the_2_0_0_entry_lists_every_breaking_change_added_and_fixed_item() {
        val s = section("2.0.0")
        for (heading in listOf("### Breaking", "### Added", "### Fixed")) {
            assertTrue(s.contains(heading), "2.0.0 lacks $heading")
        }
        val required = listOf(
            "prover moved to createProverPool", // the 1.x consumer's error, named
            "createProverPool",
            "onProverLine",
            "stop", // cancels the tracker's proofs
            "setSteamWrites",
            "accountLabel",
            "startDelayMs",
            "TrackerState",
            "ProofQueued",
            "ProofStarted",
            "ProofFailing",
            "ProofCancelled",
            "tracker_reported",
            "tracker_handled_directives",
        )
        val missing = required.filterNot { s.contains(it) }
        assertTrue(missing.isEmpty(), "2.0.0 entry does not mention: $missing")
        assertTrue(s.contains("off the cycle", ignoreCase = true), "proofs run off the cycle is listed")
        assertTrue(s.contains("cancel", ignoreCase = true), "stop cancels proofs is listed")
    }

    @Test
    fun the_2_0_0_entry_lists_the_review_fix_surface_and_the_ac_22_notes() {
        val s = section("2.0.0")
        val required = listOf(
            "checkTradingApiKey",
            "options.checked",
            "pushSteamProxy",
            "createRateGuard",
            "rateGuardState",
            "rateGuard", // the createHeadlessTracker option
            "notaryUrl", // a tracker's must equal the pool's
            "steam.proxyRequired", // replaces 1.1.0-beta's per-account Proxy pin
            "256 bits", // weaker Management secret refuses the start
            "openssl rand -hex 32",
        )
        val missing = required.filterNot { s.contains(it) }
        assertTrue(missing.isEmpty(), "2.0.0 entry does not mention: $missing")
        assertTrue(Regex("""accountLabel[^\n]*unique""", RegexOption.IGNORE_CASE).containsMatchIn(s), "accountLabel unique per pool")
        assertTrue(s.contains("unhealthy", ignoreCase = true), "an offline account no longer reports the container unhealthy")
        assertTrue(s.contains("Proxy pin", ignoreCase = true), "the 1.1.0-beta Proxy pin replacement is named")
    }
}
