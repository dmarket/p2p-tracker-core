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
            "answers + inFlight", // the rate guard's bound
            "start(", // start's startDelayMs option
            "runtime dependenc", // the prover child's dependency read grant
        )
        val missing = required.filterNot { s.contains(it) }
        assertTrue(missing.isEmpty(), "2.0.0 entry does not mention: $missing")
        assertTrue(Regex("""accountLabel[^\n]*unique""", RegexOption.IGNORE_CASE).containsMatchIn(s), "accountLabel unique per pool")
        assertTrue(s.contains("Proxy pin", ignoreCase = true), "the 1.1.0-beta Proxy pin replacement is named")
    }

    /** What the SDK does (secret strength, container health) is the SDK's to announce; neither package built here does it. */
    @Test
    fun the_2_0_0_entry_lists_only_this_packages_behaviour() {
        val s = section("2.0.0")
        for (sdkOnly in listOf("256 bits", "openssl rand", "unhealthy", "Management secret")) {
            assertTrue(!s.contains(sdkOnly, ignoreCase = true), "2.0.0 entry names SDK-only behaviour: $sdkOnly")
        }
    }

    private val declarations get() = File(repoFile("CHANGELOG.md").parentFile, "headless-js/npm/index.d.ts").readText()

    private fun commentBefore(declaration: String): String {
        val at = declarations.indexOf(declaration)
        assertTrue(at >= 0, "index.d.ts has no `$declaration`")
        return declarations.substring(declarations.lastIndexOf("/**", at), at)
    }

    @Test
    fun the_shipped_declarations_state_the_contract_not_the_old_wording() {
        val guard = commentBefore("export declare function createRateGuard")
        assertTrue(guard.contains("answers + inFlight"), "createRateGuard states answers + inFlight <= 40")
        assertTrue(!guard.contains("never lets the window exceed 40"), "createRateGuard keeps the old wording")

        val label = commentBefore("accountLabel?: string")
        assertTrue(label.contains("unique", ignoreCase = true), "accountLabel says it is unique per pool")

        val next = commentBefore("readonly nextCycleDueAtMs")
        assertTrue(next.contains("startDelayMs"), "nextCycleDueAtMs counts the first cycle's start delay")
        assertTrue(next.contains("tracker stopped"), "nextCycleDueAtMs: trackerState throws after stop")

        val outcome = commentBefore("onProofOutcome?:")
        assertTrue(outcome.contains("failing"), "onProofOutcome also hears a failing request's failures")

        val create = commentBefore("export declare function createHeadlessTracker")
        for (refusal in listOf("accountLabel", "notaryUrl", "rateGuard")) {
            assertTrue(create.contains(refusal), "createHeadlessTracker's refusals name $refusal")
        }
        assertTrue(create.contains("open", ignoreCase = true), "a label held by an open tracker is refused")
    }

    @Test
    fun the_2_0_0_entry_lists_the_changes_a_1x_host_sees_and_every_line_has_its_ticket() {
        val s = section("2.0.0")
        val changed = s.substringAfter("### Changed", "")
        assertTrue(changed.isNotEmpty(), "2.0.0 has no Changed section for the 1.x-visible moves")
        val skew = changed.lines().firstOrNull { it.contains("maxClockSkewMs") }
        assertTrue(skew != null, "Changed names maxClockSkewMs")
        for (word in listOf("120", "clockSkewed", "CLOCK_SKEW")) {
            assertTrue(skew!!.contains(word), "the skew line names $word")
        }
        assertTrue(
            changed.lines().any { it.contains("before `start`") && it.contains("cycle", ignoreCase = true) },
            "Changed says no cycle runs before start",
        )
        val bullets = s.lines().filter { it.startsWith("- ") }
        val untagged = bullets.filterNot { Regex("""\(DMA-\d+(, DMA-\d+)*\)\.?$""").containsMatchIn(it) }
        assertTrue(untagged.isEmpty(), "2.0.0 lines without a ticket id: ${untagged.map { it.take(60) }}")
    }

    @Test
    fun the_skew_threshold_is_said_as_two_minutes_wherever_it_is_named() {
        val root = repoFile("CHANGELOG.md").parentFile
        val tracker = File(root, "core/src/commonMain/kotlin/com/dmarket/p2p/tracker/runtime/HeadlessTracker.kt").readText()
        val reason = tracker.lines().first { it.contains("val CLOCK_SKEWED") }
        assertTrue(reason.contains("two minutes") && !reason.contains("a minute"), "push refusal reason: $reason")
        val health = File(root, "sdk-node/src/commonMain/kotlin/com/dmarket/p2p/sdk/health/Health.kt").readText()
        val doc = health.lines().first { it.contains("clock is off DMarket's") }
        assertTrue(doc.contains("two minutes") && !doc.contains("a minute"), "CLOCK_SKEW doc: $doc")
        assertTrue(commentBefore("export declare function maxClockSkewMs").contains("120 000"), "maxClockSkewMs doc says 120 000")
    }

    @Test
    fun cycle_doc_says_when_it_runs_before_and_after_start() {
        val doc = commentBefore("export declare function cycle(")
        assertTrue(doc.contains("before `start`"), "cycle doc covers before start")
        assertTrue(doc.contains("after `start`"), "cycle doc covers after start")
        assertTrue(doc.contains("first-cycle slot") || doc.contains("first cycle slot"), "after start it waits for the first-cycle slot")
        assertTrue(doc.contains("never calls", ignoreCase = true), "the SDK never calls it")
    }
}
