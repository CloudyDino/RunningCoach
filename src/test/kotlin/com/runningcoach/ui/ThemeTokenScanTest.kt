package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Screens take colours, sizes and type from theme roles and tokens, never literals (DESIGN.md). */
class ThemeTokenScanTest {
    private val ui = "src/main/kotlin/com/runningcoach/ui"

    @Test
    fun `the light tint and the hatch are theme roles DESIGN md documents and the calendar reads (AC 23)`() {
        val design = RepoFiles.read("docs/DESIGN.md")
        listOf("spanLightAlpha", "spanHatch").forEach { assertTrue("`$it`" in design, "DESIGN.md names $it") }
        val spanBar = RepoFiles.read("$ui/components/Data.kt")
        listOf("ext.spanLightAlpha", "ext.spanHatch").forEach { assertTrue(it in spanBar, "SpanBar reads $it") }
        val screen = RepoFiles.read("$ui/CalendarScreen.kt")
        listOf("light = entry.light", "hatched = entry.hatched").forEach { assertTrue(it in screen, "CalendarScreen passes $it") }
        val month = RepoFiles.read("$ui/CalendarMonth.kt")
        listOf("val light: Boolean", "val hatched: Boolean").forEach { assertTrue(it in month, "SpanEntry has $it") }
    }

    @Test
    fun `no calendar screen line for the light tint or the hatch holds a literal colour, dp or sp (AC 23)`() {
        val lines =
            listOf("CalendarScreen.kt", "CalendarMonth.kt").flatMap { file ->
                RepoFiles
                    .read("$ui/$file")
                    .lines()
                    .filter { SPAN_ROLE_LINE.containsMatchIn(it) }
                    .map { "$file: $it" }
            }

        assertTrue(lines.isNotEmpty())
        assertEquals(emptyList(), lines.filter { LITERAL.containsMatchIn(it) })
    }

    private companion object {
        val SPAN_ROLE_LINE = Regex("""\b(light|hatched|spanLightAlpha|spanHatch)\b""")

        /** A colour constructor, or a dp or sp size written as a number. */
        val LITERAL = Regex("""Color\(|\b\d+(\.\d+)?f?\.(dp|sp)\b""")
    }
}
