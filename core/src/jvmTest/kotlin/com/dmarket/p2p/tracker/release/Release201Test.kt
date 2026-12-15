package com.dmarket.p2p.tracker.release

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * DMA-1083: the 2.0.1-beta release of the library is described in CHANGELOG. `VERSION_NAME` is not pinned here: the
 * release branch and the publish job check it against the branch.
 */
class Release201Test {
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
    fun the_2_0_1_entry_is_dated_between_unreleased_and_2_0_0() {
        assertTrue(Regex("""## \[2\.0\.1-beta] - \d{4}-\d{2}-\d{2}""").containsMatchIn(changelog), "dated 2.0.1-beta heading")
        val unreleased = changelog.indexOf("## [Unreleased]")
        val release = changelog.indexOf("## [2.0.1-beta]")
        assertTrue(unreleased in 0 until release, "[Unreleased] sits above 2.0.1-beta")
        assertTrue(release < changelog.indexOf("## [2.0.0-beta]"), "2.0.1-beta sits above 2.0.0-beta")
    }

    @Test
    fun the_2_0_1_entry_names_its_public_api_and_links_its_compare() {
        val s = section("2.0.1-beta")
        // Only the identifiers, in backticks: the prose around them is free to change.
        val required = listOf(
            "trackerState().trackedDeals",
            "TrackedDealRef",
            "HeadlessTracker.trackedDeals()",
            "steamOfferId",
            "ProofScheduler.withdraw(",
            "ProofSession.refuseAtGrant()",
            "ProofRequestContext.refusingAtGrant(",
            "ProofFailure.NotStarted",
            "LifecycleEvent.DirectiveDropped",
            "LifecycleEvent.SteamWriteDeferred",
        )
        val missing = required.filterNot { s.contains("`$it") }
        assertTrue(missing.isEmpty(), "2.0.1-beta entry does not name: $missing")
        assertTrue(changelog.contains("[2.0.1-beta]: https://github.com/dmarket/p2p-tracker-core/compare/v2.0.0-beta...v2.0.1-beta"))
    }
}
