package com.dmarket.p2p.tracker.release

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * DMA-1200 T8: the 2.0.0-beta release of the library is described in CHANGELOG. `VERSION_NAME` is not pinned here: the
 * release branch and the publish job check it against the branch.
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
    fun the_2_0_0_entry_is_dated_and_follows_unreleased() {
        assertTrue(
            changelog.indexOf("## [Unreleased]") in 0 until changelog.indexOf("## [2.0.0-beta]"),
            "[Unreleased] sits above 2.0.0-beta",
        )
        assertTrue(Regex("""## \[2\.0\.0-beta] - \d{4}-\d{2}-\d{2}""").containsMatchIn(changelog), "dated 2.0.0-beta heading")
        assertTrue(changelog.indexOf("## [2.0.0-beta]") < changelog.indexOf("## [1.6.1-beta]"), "2.0.0-beta sits above 1.6.1-beta")
    }

    @Test
    fun the_2_0_0_entry_lists_every_breaking_change_added_and_fixed_item() {
        val s = section("2.0.0-beta")
        for (heading in listOf("### Added", "### Changed", "### Fixed")) {
            assertTrue(s.contains(heading), "2.0.0-beta lacks $heading")
        }
        // The repository's rule: a breaking entry sits under Changed or Removed, marked, not in a section of its own.
        assertTrue(!s.contains("### Breaking"), "2.0.0-beta has a Breaking section")
        assertTrue(s.contains("- **BREAKING (headless): "), "2.0.0-beta marks its breaking entries")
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
        )
        val missing = required.filterNot { s.contains(it) }
        assertTrue(missing.isEmpty(), "2.0.0-beta entry does not mention: $missing")
        assertTrue(s.contains("off the cycle", ignoreCase = true), "proofs run off the cycle is listed")
        assertTrue(s.contains("cancel", ignoreCase = true), "stop cancels proofs is listed")
    }

    @Test
    fun the_2_0_0_entry_lists_the_review_fix_surface_and_the_ac_22_notes() {
        val s = section("2.0.0-beta")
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
        assertTrue(missing.isEmpty(), "2.0.0-beta entry does not mention: $missing")
        assertTrue(Regex("""accountLabel[^\n]*unique""", RegexOption.IGNORE_CASE).containsMatchIn(s), "accountLabel unique per pool")
        assertTrue(s.contains("Proxy pin", ignoreCase = true), "the 1.1.0-beta Proxy pin replacement is named")
    }

    /** What the SDK does (secret strength, container health) is the SDK's to announce; neither package built here does it. */
    @Test
    fun the_2_0_0_entry_lists_only_this_packages_behaviour() {
        val s = section("2.0.0-beta")
        for (sdkOnly in listOf("256 bits", "openssl rand", "unhealthy", "Management secret")) {
            assertTrue(!s.contains(sdkOnly, ignoreCase = true), "2.0.0-beta entry names SDK-only behaviour: $sdkOnly")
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
        val s = section("2.0.0-beta")
        val changed = s.substringAfter("### Changed", "")
        assertTrue(changed.isNotEmpty(), "2.0.0-beta has no Changed section for the 1.x-visible moves")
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
        val untagged = bullets.filterNot { Regex("""\(DMA-\d+(, DMA-\d+)*\)""").containsMatchIn(it) }
        assertTrue(untagged.isEmpty(), "2.0.0-beta lines without a ticket id: ${untagged.map { it.take(60) }}")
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

    @Test
    fun the_2_0_0_entry_says_a_prover_the_library_killed_backs_nothing_off() {
        val s = section("2.0.0-beta")
        val line = s.lines().firstOrNull { it.startsWith("- ") && it.contains("DMA-1258") }
        assertTrue(line != null, "2.0.0-beta has no line for the prover the library killed itself")
        assertTrue(
            line!!.contains("backs nothing off", ignoreCase = true) || line.contains("no backoff", ignoreCase = true),
            "the line says nothing is backed off: $line",
        )
        for (cause in listOf("error", "stop", "cancel")) {
            assertTrue(line.contains(cause), "the line names the kill by `$cause`")
        }
    }

    @Test
    fun the_confinement_line_names_the_network_grant_on_nodes_with_a_network_scope() {
        val line = section("2.0.0-beta").lines().first { it.contains("file reads limited to the package") }
        assertTrue(line.contains("network", ignoreCase = true), "the confinement line names the network grant")
        assertTrue(line.contains("DMA-1267"), "the confinement line carries the network grant ticket")
    }

    @Test
    fun the_pruning_line_says_a_stale_handled_directive_id_is_settled_by_time() {
        val line = section("2.0.0-beta").lines().first { it.startsWith("- ") && it.contains("handled directive") }
        assertTrue(line.contains("DMA-1268"), "the pruning line carries the time-window ticket: $line")
        assertTrue(
            !line.contains("none of the deals tracked at the first heartbeat"),
            "the pruning line keeps the old tracked-at-load wording",
        )
        assertTrue(
            line.contains("time", ignoreCase = true) || line.contains("window", ignoreCase = true),
            "the pruning line says time settles it: $line",
        )
        assertTrue(line.contains("lease TTL"), "the pruning line names the window's length in directive lease TTLs: $line")
        assertTrue(line.contains("6 minutes"), "the pruning line names the default window: $line")
        assertTrue(line.contains("first heartbeat"), "the pruning line names when the window starts: $line")
        assertTrue(
            line.contains("per instance") || line.contains("each instance"),
            "the pruning line says the window is per instance: $line",
        )
        assertTrue(line.contains("DMA-1283"), "the pruning line carries the window-wording ticket: $line")
    }

    @Test
    fun every_fix_ticket_of_the_review_rounds_has_a_line_in_the_2_0_0_entry() {
        val s = section("2.0.0-beta")
        val missing = listOf("DMA-1258", "DMA-1267", "DMA-1268", "DMA-1283").filterNot { id ->
            s.lines().any { it.startsWith("- ") && it.contains(id) }
        }
        assertTrue(missing.isEmpty(), "2.0.0-beta has no line for: $missing")
    }

    @Test
    fun the_cycle_doc_comment_in_the_source_matches_the_declaration() {
        val root = repoFile("CHANGELOG.md").parentFile
        val src = File(root, "headless-js/src/jsMain/kotlin/com/dmarket/p2p/headless/HeadlessApi.kt").readLines()
        val at = src.indexOfFirst { it.startsWith("fun cycle(handle: Any)") }
        assertTrue(at > 0, "HeadlessApi.kt has no `fun cycle(handle: Any)`")
        val doc = src.subList(0, at).takeLastWhile { !it.startsWith("fun ") && it.isNotBlank() }.joinToString("\n")
        assertTrue(!doc.contains("behind any cycle in flight"), "cycle doc keeps the old wording: $doc")
        assertTrue(doc.contains("before `start`"), "cycle doc covers before start: $doc")
        assertTrue(doc.contains("first-cycle slot"), "after start it waits for the first-cycle slot: $doc")
    }
}
