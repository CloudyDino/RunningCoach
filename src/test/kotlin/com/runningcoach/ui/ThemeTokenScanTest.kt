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

    @Test
    fun `the new screens use only theme roles, tokens, the type scale and shared components (AC 205)`() {
        for (file in NEW_UI_FILES) {
            val lines = RepoFiles.read("$ui/$file").lines()
            assertEquals(emptyList(), lines.filter { LITERAL.containsMatchIn(it) }, file)
            // Colours, sizes and raw Material controls come only through these imports; the shared components wrap the rest.
            val composeImports = lines.filter { it.startsWith("import androidx.compose.") }.map { it.removePrefix("import ") }
            assertEquals(emptyList(), composeImports.filterNot { ALLOWED_IMPORT.matches(it) }, file)
        }
    }

    @Test
    fun `the Realign action and the limited weekday marker in existing screens add no literal colour, dp or sp (AC 205)`() {
        val lines =
            EXISTING_UI_FILES.flatMap { file ->
                RepoFiles
                    .read("$ui/$file")
                    .lines()
                    .filter { ADDED_LINE.containsMatchIn(it) }
                    .map { "$file: $it" }
            }

        assertTrue(lines.any { "RealignAction" in it } && lines.any { "limitedLabel" in it })
        assertEquals(emptyList(), lines.filter { LITERAL.containsMatchIn(it) })
    }

    private companion object {
        /** The Away periods section, plan-type fields, Down weeks select, plan notes and the Away and Realign cards. */
        val NEW_UI_FILES = listOf("AwayPeriodsSection.kt", "PlanTypeFields.kt", "PlanNoticeRows.kt", "AwayCards.kt", "RealignCard.kt")

        /** The screens holding the Plan screen's Realign action and the limited weekday toggle. */
        val EXISTING_UI_FILES = listOf("GeneratorScreen.kt", "GeneratorForm.kt", "SuggestionsScreen.kt")

        /** The lines those additions are on. */
        val ADDED_LINE = Regex("realign|limited", RegexOption.IGNORE_CASE)

        /** Layout, state, alignment and modifiers, the type scale and colour roles through `MaterialTheme`, and plain text. */
        val ALLOWED_IMPORT =
            Regex(
                """androidx\.compose\.(foundation\.layout\..+|runtime\..+|ui\.(Alignment|Modifier)|material3\.(MaterialTheme|Text))""",
            )

        val SPAN_ROLE_LINE = Regex("""\b(light|hatched|spanLightAlpha|spanHatch)\b""")

        /** A colour constructor, or a dp or sp size written as a number. */
        val LITERAL = Regex("""Color\(|\b\d+(\.\d+)?f?\.(dp|sp)\b""")
    }
}
