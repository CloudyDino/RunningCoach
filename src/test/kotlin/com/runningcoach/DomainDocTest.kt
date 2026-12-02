package com.runningcoach

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DomainDocTest {
    private val doc = RepoFiles.read("docs/DOMAIN.md")
    private val link = Regex("""\]\((/[^)\s]+)\)""")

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
    fun `AC 108 DOMAIN md has one entry per rule 0 to 8, five pace formulas and nine traps, each linked to code and test`() {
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

    private companion object {
        const val RULE_ENTRIES = 9
        const val PACE_ENTRIES = 5
        const val TRAP_ENTRIES = 9
    }
}
