package com.runningcoach

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DomainDocTest {
    private val doc = RepoFiles.read("docs/DOMAIN.md")
    private val link = Regex("""\]\((/[^)\s]+)\)""")
    private val citation = Regex("""\b(Daniels|Copeland|Pfitzinger|Fitzgerald)\b[^();]*\b(ch|p)\. \d+""")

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
    fun `AC 108 DOMAIN md has one entry per rule 0 to 8, five pace formulas and eleven traps, each linked to code and test`() {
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
        val start = doc.indexOf(PROGRESSION_HEADING)
        assertTrue(start >= 0, "DOMAIN.md has no '$PROGRESSION_HEADING' section")
        val section = doc.substring(start + PROGRESSION_HEADING.length).substringBefore("\n## ")
        val items =
            Regex("""^- \*\*(.+?)\*\*:(.*?)(?=^- \*\*|^\S|\z)""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
                .findAll(section)
                .associate { it.groupValues[1] to it.groupValues[2].replace(Regex("""\s+"""), " ") }

        assertEquals(PROGRESSION_TOPICS, items.keys, "$items")
        items.forEach { (topic, body) ->
            assertTrue(citation.containsMatchIn(body) || APP_DEFAULT in body, "$topic has no citation or '$APP_DEFAULT': $body")
        }
    }

    private companion object {
        const val RULE_ENTRIES = 9
        const val PACE_ENTRIES = 5
        const val TRAP_ENTRIES = 11
        const val PROGRESSION_HEADING = "## Progression and volume"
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
    }
}
