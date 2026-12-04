package com.runningcoach

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DomainDocTest {
    private val doc = RepoFiles.read("docs/DOMAIN.md")
    private val link = Regex("""\]\((/[^)\s]+)\)""")
    private val citation = Regex("""\b(Daniels|Copeland|Pfitzinger|Fitzgerald|Hudson|Humphrey|Hansons)\b[^();]*\b(ch|p)\. \d+""")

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
    fun `AC 108 DOMAIN md has one entry per rule 0 to 8, five pace formulas and twelve traps, each linked to code and test`() {
        val titles = entries.map { it.first }
        assertEquals((0..8).map { "§6 rule $it" }, titles.filter { it.startsWith("§6 rule") }.map { it.substringBefore(":") })
        assertEquals(PACE_ENTRIES, titles.count { it.startsWith("Pace:") }, "$titles")
        assertEquals(TRAP_ENTRIES, titles.count { it.startsWith("Trap:") }, "$titles")
        assertEquals(RULE_ENTRIES + PACE_ENTRIES + TRAP_ENTRIES, entries.size, "$titles")

        entries.forEach { (title, body) ->
            val targets = link.findAll(body).map { it.groupValues[1] }.toList()
            assertTrue(targets.any { it.startsWith("/src/main/") }, "$title links no main source: $targets")
            assertTrue(targets.any { it.startsWith("/src/test/") }, "$title links no test: $targets")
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
        listOf("Hudson RF ch. 7", "Hansons HHM ch. 5", "Humphrey, Hansons Half-Marathon Method ch. 11").forEach {
            assertTrue(citation.containsMatchIn(it), it)
        }
    }

    @Test
    fun `AC 201 and 202 the down-week intensity and volume-basis items say what the app follows`() {
        val intensity = item(PLAN_TYPES_HEADING, "Down-week intensity")
        listOf("Pfitzinger FRR ch. 2", "AM ch. 3", "Daniels DRF ch. 16", "Hudson RF ch. 7").forEach {
            assertTrue(it in intensity, "Down-week intensity cites $it: $intensity")
        }
        listOf("Current volume", "Recent run pattern").forEach { topic ->
            val body = item(PROGRESSION_HEADING, topic)
            assertTrue("LIMITED or UNAVAILABLE" in body && "NORMAL" in body, "$topic states the availability rule: $body")
        }
    }

    /** The `- **Topic**:` items of the section under [heading], each with its text on one line. */
    private fun items(heading: String): Map<String, String> {
        val start = doc.indexOf(heading)
        assertTrue(start >= 0, "DOMAIN.md has no '$heading' section")
        val section = doc.substring(start + heading.length).substringBefore("\n## ")
        return Regex("""^- \*\*(.+?)\*\*:(.*?)(?=^- \*\*|^\S|\z)""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
            .findAll(section)
            .associate { it.groupValues[1] to it.groupValues[2].replace(Regex("""\s+"""), " ") }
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
        const val RULE_ENTRIES = 9
        const val PACE_ENTRIES = 5
        const val TRAP_ENTRIES = 12
        const val PROGRESSION_HEADING = "## Progression and volume"
        const val PLAN_TYPES_HEADING = "## Plan types and adjustments"
        const val APP_DEFAULT = "app default (no book source)"
        val PROGRESSION_TOPICS =
            setOf(
                "Current volume",
                "Established volume",
                "Recent run pattern",
                "Regain tiers",
                "Regain hold",
                "Injury-prone regime",
                "Build step",
                "Build hold",
                "Per-run step",
                "Rounding tolerance",
                "Partial first week",
                "Low-volume weeks",
                "Low-volume long-run share",
                "Low-volume per-run baseline",
                "Low-volume race week",
                "Singles time conversion",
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
                "New-race threshold",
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
