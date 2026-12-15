package com.runningcoach

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DomainDocTest {
    private val doc = RepoFiles.read("docs/DOMAIN.md")
    private val link = Regex("""\]\((/[^)\s]+)\)""")

    /** An allowed author, optionally a book abbreviation, then the chapter or page: one clause, as `Hudson RF ch. 7`. */
    private val citation = Regex("""\b(Daniels|Copeland|Pfitzinger|Fitzgerald|Hudson|Humphrey|Hansons)(?: [A-Z]{2,4})? (ch|p)\. \d+""")

    /** Each `### ` heading with the text up to the next heading of any level. */
    private val entries: List<Pair<String, String>> =
        Regex("""^### (.+)$""", RegexOption.MULTILINE)
            .findAll(doc)
            .map { heading ->
                val bodyStart = heading.range.last + 1
                val next = Regex("""^#{1,3} """, RegexOption.MULTILINE).find(doc, bodyStart)?.range?.first ?: doc.length
                heading.groupValues[1] to doc.substring(bodyStart, next)
            }.toList()

    @Test
    fun `AC 108 DOMAIN md has one entry per rule 0 to 9, five pace formulas and twelve traps, each linked to code and test`() {
        val titles = entries.map { it.first }
        assertEquals((0..9).map { "§6 rule $it" }, titles.filter { it.startsWith("§6 rule") }.map { it.substringBefore(":") })
        assertEquals(PACE_ENTRIES, titles.count { it.startsWith("Pace:") }, "$titles")
        assertEquals(TRAP_ENTRIES, titles.count { it.startsWith("Trap:") }, "$titles")
        assertEquals(RULE_ENTRIES + PACE_ENTRIES + TRAP_ENTRIES, entries.size, "$titles")

        fun sourcePaths(tests: Boolean) =
            RepoFiles
                .kotlinSources(tests = tests)
                .map { "/" + it.file.relativeTo(RepoFiles.root).invariantSeparatorsPath }
                .toSet()
        val mainSources = sourcePaths(tests = false)
        val testSources = sourcePaths(tests = true)
        entries.forEach { (title, body) ->
            val targets = link.findAll(body).map { it.groupValues[1] }.toList()
            assertTrue(targets.any { it in mainSources }, "$title links no main source: $targets")
            assertTrue(targets.any { it in testSources }, "$title links no test: $targets")
            targets.forEach { target ->
                assertTrue(RepoFiles.file(target.removePrefix("/")).isFile, "$title links missing $target")
            }
        }
    }

    @Test
    fun `AC 20 DOMAIN md gives every progression topic a book citation or the app default marker`() {
        assertTopics(PROGRESSION_HEADING, PROGRESSION_TOPICS)
    }

    @Test
    fun `AC 198 DOMAIN md gives every plan type and adjustment topic a book citation or the app default marker`() {
        assertTopics(PLAN_TYPES_HEADING, PLAN_TYPE_TOPICS)
    }

    @Test
    fun `AC 199 the citation pattern takes Hudson and the Hansons authors before the chapter`() {
        listOf("Hudson RF ch. 7", "Hansons HHM ch. 5", "Humphrey HHM ch. 11", "Pfitzinger FRR ch. 10", "Daniels p. 42").forEach {
            assertTrue(citation.containsMatchIn(it), it)
        }
        // An author with no chapter, a chapter before the author, or an author a clause away from an unrelated chapter.
        listOf(
            "Hudson says so",
            "ch. 7 per Hudson",
            "Hudson (RF) ch. 7",
            "Humphrey, Hansons Half-Marathon Method ch. 11",
            "Unlike Hudson, the app keeps its own cap, as in week 4 ch. 3",
        ).forEach { assertFalse(citation.containsMatchIn(it), it) }
    }

    @Test
    fun `AC 201 and 202 the down-week intensity and volume-basis items say what the app follows`() {
        val frequency = item(PLAN_TYPES_HEADING, "Down-week frequency")
        listOf("Daniels DRF ch. 2", "Daniels DRF ch. 16", "Copeland NSM ch. 4", "Pfitzinger AM ch. 3", "Hudson RF ch. 7").forEach {
            assertTrue(it in frequency, "Down-week frequency cites $it: $frequency")
        }
        assertTrue("neither method schedules down weeks by default" in frequency, frequency)
        assertTrue("slow, steady ramp" in frequency, frequency)
        assertFalse("Daniels DRF ch. 16 and the commonest pattern" in frequency, frequency)

        val intensity = item(PLAN_TYPES_HEADING, "Down-week intensity")
        listOf("Pfitzinger FRR ch. 2", "AM ch. 3", "Hudson RF ch. 7").forEach {
            assertTrue(it in intensity, "Down-week intensity cites $it: $intensity")
        }
        // The app drops the hard session; Hudson keeps the sessions, only shorter.
        assertTrue(Regex("""drops (its|the) hard session""").containsMatchIn(intensity), intensity)
        assertTrue(Regex("""Hudson RF ch\. 7 [^.]*\bkeep[^.]*\b(shorter|shortened)\b""").containsMatchIn(intensity), intensity)
        listOf("Current volume", "Recent run pattern").forEach { topic ->
            val body = item(PROGRESSION_HEADING, topic)
            // A restricted week is left out and a NORMAL one counts.
            assertTrue(Regex("""LIMITED or UNAVAILABLE span.{0,120}?\bleft out\b""").containsMatchIn(body), "$topic: $body")
            assertTrue(Regex("""only NORMAL spans (counts|is kept)""").containsMatchIn(body), "$topic: $body")
        }
    }

    @Test
    fun `move AC 140 DOMAIN md documents the move check, the spacing default, acknowledgment, the fallback and manual check M3`() {
        assertTopics(MOVE_HEADING, MOVE_TOPICS)
        assertTrue(APP_DEFAULT in item(MOVE_HEADING, "Back-to-back hard days"))
        val violations = item(MOVE_HEADING, "Violations")
        listOf("Unavailable day", "Limited day", "Back-to-back hard days", "Down week", "Race taper").forEach {
            assertTrue(it in violations, "Violations names $it: $violations")
        }
        val blocks = item(MOVE_HEADING, "Hard blocks")
        listOf("Dates before today can't be changed.", "The race is fixed.", "RACE_A", "You've already run today").forEach {
            assertTrue(it in blocks, "Hard blocks names $it: $blocks")
        }
        val section = doc.substringAfter(MOVE_HEADING).substringBefore("\n## ")
        assertTrue("**Manual check M3**" in section, section)
    }

    /** The `- **Topic**:` items of the section under [heading], each with its text on one line. */
    private fun items(heading: String): Map<String, String> {
        val start = doc.indexOf(heading)
        assertTrue(start >= 0, "DOMAIN.md has no '$heading' section")
        val section = doc.substring(start + heading.length).substringBefore("\n## ")
        val items =
            Regex("""^- \*\*(.+?)\*\*:(.*?)(?=^- \*\*|^\S|\z)""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
                .findAll(section)
                .map { it.groupValues[1] to it.groupValues[2].replace(Regex("""\s+"""), " ") }
                .toList()
        val topics = items.map { it.first }
        assertEquals(topics.distinct(), topics, "'$heading' repeats a topic")
        return items.toMap()
    }

    private fun item(
        heading: String,
        topic: String,
    ): String = items(heading).getValue(topic)

    private fun assertTopics(
        heading: String,
        topics: Set<String>,
    ) {
        val items = items(heading)
        assertEquals(topics, items.keys, "$items")
        items.forEach { (topic, body) ->
            assertTrue(citation.containsMatchIn(body) || APP_DEFAULT in body, "$topic has no citation or '$APP_DEFAULT': $body")
        }
    }

    private companion object {
        const val RULE_ENTRIES = 10
        const val PACE_ENTRIES = 5
        const val TRAP_ENTRIES = 12
        const val PROGRESSION_HEADING = "## Progression and volume"
        const val PLAN_TYPES_HEADING = "## Plan types and adjustments"
        const val MOVE_HEADING = "## Moving workouts"
        val MOVE_TOPICS =
            setOf("Move and swap", "Hard blocks", "Violations", "Back-to-back hard days", "Accepted deviations", "Dropped-link fallback")
        const val APP_DEFAULT = "app default (no book source)"
        val PROGRESSION_TOPICS =
            setOf(
                "Future-start projection",
                "Starting weekly volume",
                "Projected VDOT",
                "Current volume",
                "Established volume",
                "Recent run pattern",
                "Regain tiers",
                "Regain hold",
                "Injury-prone regime",
                "Build step",
                "Weekly build-rise cap",
                "Build hold",
                "Daniels mileage bands",
                "New territory",
                "Per-run step",
                "Single-run spike guard",
                "Rounding tolerance",
                "Partial first week",
                "Low-volume weeks",
                "Low-volume long-run share",
                "Low-volume per-run baseline",
                "Low-volume race week",
                "Singles time conversion",
                "Taper by race distance",
                "Taper windows",
                "Race-pace band",
                "Elapsed-time anchor",
            )
        val PLAN_TYPE_TOPICS =
            setOf(
                "Down-week frequency",
                "Down-week size",
                "Down-week intensity",
                "Down-week placement",
                "Away periods",
                "Training availability",
                "Short-break return",
                "Layoff return",
                "Long-break return",
                "Later-race note",
                "Base building",
                "Base hill sprints",
                "Maintenance",
                "Post-race recovery",
                "Post-race hand-off",
                "Realignment",
                "Too-hard plan",
                "New-race threshold",
                "Completion readiness",
                "Plan fit",
                "Race readiness",
                "Readiness tolerance",
                "Race distance default",
                "Goal-time gain",
                "Limited days",
                "Race exemption",
                "Revised folders",
                "Recovery labels",
            )
    }
}
