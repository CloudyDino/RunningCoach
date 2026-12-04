package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import com.runningcoach.ui.theme.DarkExtended
import com.runningcoach.ui.theme.LightExtended
import com.runningcoach.ui.theme.SPAN_TINT_ALPHA
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Screens take colours, sizes and type from theme roles and tokens, never literals (DESIGN.md). */
class ThemeTokenScanTest {
    private val ui = "src/main/kotlin/com/runningcoach/ui"

    @Test
    fun `the light tint and the hatch are theme roles DESIGN md documents and every span bar is drawn with (AC 23)`() {
        val design = RepoFiles.read("docs/DESIGN.md")
        listOf("spanLightAlpha", "spanHatch").forEach { assertTrue("`$it`" in design, "DESIGN.md names $it") }
        val spanBar = RepoFiles.read("$ui/components/Data.kt")
        listOf("ext.spanLightAlpha", "ext.spanHatch").forEach { assertTrue(it in spanBar, "SpanBar reads $it") }
        // SpanBar draws neither unless asked, so the calendar must pass each span's own flags.
        val screen = RepoFiles.read("$ui/CalendarScreen.kt")
        listOf("light", "hatched").forEach { flag ->
            assertTrue(Regex("""\b$flag\s*=\s*\w+\.$flag\b""").containsMatchIn(screen), "CalendarScreen passes $flag")
        }
        // The light tint is half the usual one, and the hatch is the holiday colour itself, in both schemes.
        for (colors in listOf(DarkExtended, LightExtended)) {
            assertEquals(SPAN_TINT_ALPHA / 2, colors.spanLightAlpha)
            assertEquals(colors.spanHoliday, colors.spanHatch.copy(alpha = 1f))
        }
    }

    @Test
    fun `no UI file this run changed holds a literal colour, dp or sp beyond its pinned baseline (AC 23, AC 205)`() {
        val baseline =
            RepoFiles
                .read(BASELINE)
                .lines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.substringBefore('\t') to it.substringAfter('\t') }
        assertEquals(emptyList(), baseline.map { it.first }.filterNot { it in SCANNED_UI_FILES }, "baseline files")
        val allowed = baseline.groupingBy { it }.eachCount()

        val added =
            SCANNED_UI_FILES.flatMap { file ->
                val literals =
                    RepoFiles
                        .read("$ui/$file")
                        .lines()
                        .map { it.trim() }
                        .filter { LITERAL.containsMatchIn(it) }
                literals
                    .groupingBy { it }
                    .eachCount()
                    .filter { (line, count) -> count > (allowed[file to line] ?: 0) }
                    .map { (line, _) -> "$file: $line" }
            }

        assertEquals(emptyList(), added)
    }

    @Test
    fun `the literal pattern finds colour constructors and constants, Dp, TextUnit and number sizes, not colour helpers`() {
        listOf(
            "Color(0xFF2DD4BF)",
            "tint = Color.White",
            "Color.Red.copy(alpha = 0.5f)",
            "Dp(8f)",
            "TextUnit(12f, TextUnitType.Sp)",
            "Modifier.padding(2.dp)",
            "0.5.dp",
            "fontSize = 13.sp",
            "1.5f.em",
        ).forEach { assertTrue(LITERAL.containsMatchIn(it), it) }
        listOf(
            "athleteColor(i)",
            "connectionDotColor(state)",
            "phaseColor(phase)",
            "ext.span(entry.span.kind)",
            "Modifier.padding(Spacing.xs)",
            "val color: Color = ext.faint",
        ).forEach { assertFalse(LITERAL.containsMatchIn(it), it) }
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

    private companion object {
        /** The literal lines the scanned files held before this run, one per occurrence. */
        const val BASELINE = "src/test/resources/ui-literal-baseline.txt"

        /**
         * The Away periods section, plan-type fields, Down weeks select, plan notes, the Away and Realign cards, the
         * suggestions triage and Realign chart data, the Dashboard's season, readiness and suggestions summary data, and
         * the plan builder's preview checklist, form state and shown errors.
         */
        val NEW_UI_FILES =
            listOf(
                "AwayPeriodsSection.kt",
                "PlanTypeFields.kt",
                "PlanNoticeRows.kt",
                "AwayCards.kt",
                "RealignCard.kt",
                "SuggestionTriage.kt",
                "RealignWeeks.kt",
                "Season.kt",
                "DashboardReadiness.kt",
                "SuggestionSummary.kt",
                "PreviewChecklist.kt",
                "FormErrors.kt",
                "GeneratorState.kt",
            )

        /**
         * Every UI file the availability run (feat 1.1 onwards) changed, and the shared containers the redesign's
         * components live in, scanned whole; the theme's own files, which hold the values, are not among them.
         */
        val SCANNED_UI_FILES =
            NEW_UI_FILES +
                listOf(
                    "App.kt",
                    "AwayPeriodsHolder.kt",
                    "CalendarHolder.kt",
                    "CalendarMonth.kt",
                    "CalendarScreen.kt",
                    "DashboardCards.kt",
                    "DashboardHolder.kt",
                    "DashboardScreen.kt",
                    "FieldRow.kt",
                    "Format.kt",
                    "GeneratorDefaults.kt",
                    "GeneratorForm.kt",
                    "GeneratorHolder.kt",
                    "GeneratorRequest.kt",
                    "GeneratorScreen.kt",
                    "Labels.kt",
                    "LoadRunner.kt",
                    "PlanDiff.kt",
                    "PlanPhase.kt",
                    "PlanPreview.kt",
                    "RealignChartView.kt",
                    "RealignHolder.kt",
                    "ReplacePlanDialog.kt",
                    "ReplaceWrite.kt",
                    "SettingsScreen.kt",
                    "SuggestionCardText.kt",
                    "SuggestionsHolder.kt",
                    "SuggestionsScreen.kt",
                    "WriteResults.kt",
                    "Shortcuts.kt",
                    "ShortcutViews.kt",
                    "components/Containers.kt",
                    "components/Data.kt",
                    "components/Strips.kt",
                )

        /** Layout, state, alignment and modifiers, the type scale and colour roles through `MaterialTheme`, and plain text. */
        val ALLOWED_IMPORT =
            Regex(
                """androidx\.compose\.(foundation\.layout\..+|runtime\..+|ui\.(Alignment|Modifier)|material3\.(MaterialTheme|Text))""",
            )

        /**
         * A colour constructor or named constant, a `Dp` or `TextUnit` constructor, or a dp, sp or em size written as a
         * number; a word before `Color(` (a helper such as `athleteColor(`) is not one.
         */
        val LITERAL = Regex("""\bColor(\(|\.[A-Z])|\bDp\(|\bTextUnit\(|\b\d+(\.\d+)?f?\.(dp|sp|em)\b""")
    }
}
