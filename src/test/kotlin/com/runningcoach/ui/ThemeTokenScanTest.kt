package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import com.runningcoach.ui.theme.DarkExtended
import com.runningcoach.ui.theme.LightExtended
import com.runningcoach.ui.theme.SPAN_TINT_ALPHA
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Screens take colours, sizes and type from theme roles and tokens, never literals (DESIGN.md). */
class ThemeTokenScanTest {
    @TempDir
    lateinit var dir: File

    private fun uiSource(path: String): String =
        RepoFiles
            .kotlinSources()
            .single { it.path == "ui/$path" }
            .file
            .readText()

    private fun literalCounts(repo: File = RepoFiles.root): Map<String, Int> =
        RepoFiles
            .kotlinSources(repo = repo)
            .filter { it.path.startsWith("ui/") && !it.path.startsWith("ui/theme/") }
            .associate { source ->
                source.path.removePrefix("ui/") to
                    source.file
                        .readLines()
                        .map { it.trim() }
                        .count { LITERAL.containsMatchIn(it) && !NAMED_CONSTANT.containsMatchIn(it) }
            }

    @Test
    fun `the light tint and the hatch are theme roles DESIGN md documents and every span bar is drawn with (AC 23)`() {
        val design = RepoFiles.read("docs/DESIGN.md")
        listOf("spanLightAlpha", "spanHatch").forEach { assertTrue("`$it`" in design, "DESIGN.md names $it") }
        val spanBar = uiSource("components/Data.kt")
        listOf("ext.spanLightAlpha", "ext.spanHatch").forEach { assertTrue(it in spanBar, "SpanBar reads $it") }
        // SpanBar draws neither unless asked, so the calendar must pass each span's own flags.
        val screen = uiSource("CalendarGrid.kt")
        listOf("light", "hatched").forEach { flag ->
            assertTrue(Regex("""\b$flag\s*=\s*\w+\.$flag\b""").containsMatchIn(screen), "the calendar grid passes $flag")
        }
        // The light tint is half the usual one, and the hatch is the holiday colour itself, in both schemes.
        for (colors in listOf(DarkExtended, LightExtended)) {
            assertEquals(SPAN_TINT_ALPHA / 2, colors.spanLightAlpha)
            assertEquals(colors.spanHoliday, colors.spanHatch.copy(alpha = 1f))
        }
    }

    @Test
    fun `no UI file outside the theme holds more literal colours, dp or sp than its baseline, which may only fall (AC 23, AC 205)`() {
        val baseline =
            RepoFiles
                .read(BASELINE)
                .lines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .associate { it.substringBefore('\t') to it.substringAfter('\t').toInt() }
        val counts = literalCounts()
        assertTrue("App.kt" in counts && "components/Inputs.kt" in counts, "the scan reaches the UI sources: ${counts.keys}")

        val risen = counts.filter { (file, count) -> count > (baseline[file] ?: 0) }.map { (file, count) -> "$file: $count" }
        assertEquals(emptyList(), risen, "use a theme role or token, or a named constant, instead (DESIGN.md)")
        val fallen = baseline.filter { (file, count) -> (counts[file] ?: 0) < count }.map { (file, _) -> "$file: ${counts[file] ?: 0}" }
        assertEquals(emptyList(), fallen, "lower these counts in $BASELINE")
    }

    @Test
    fun `literal scan finds violations in common and web source sets`() {
        listOf("commonMain" to "Common", "wasmJsMain" to "Web").forEach { (set, name) ->
            File(dir, "src/$set/kotlin/com/runningcoach/ui/$name.kt").apply {
                parentFile.mkdirs()
                writeText("Modifier.padding(2.dp)")
            }
        }
        assertEquals(mapOf("Common.kt" to 1, "Web.kt" to 1), literalCounts(dir))
    }

    @Test
    fun `a named constant declaration is no literal for the scan, and any other line holding one is`() {
        listOf("val Compact = 640.dp", "private val SidebarWidth = 236.dp", "internal val Gap: Dp = 4.dp")
            .forEach { assertTrue(NAMED_CONSTANT.containsMatchIn(it), it) }
        listOf("Modifier.width(160.dp)", "val width = 12.dp", "private val gap = 2.dp", "padding = Pad(8.dp)")
            .forEach { assertFalse(NAMED_CONSTANT.containsMatchIn(it), it) }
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
            val lines = uiSource(file).lines()
            assertEquals(emptyList(), lines.filter { LITERAL.containsMatchIn(it) }, file)
            // Colours, sizes and raw Material controls come only through these imports; the shared components wrap the rest.
            val composeImports = lines.filter { it.startsWith("import androidx.compose.") }.map { it.removePrefix("import ") }
            assertEquals(emptyList(), composeImports.filterNot { ALLOWED_IMPORT.matches(it) }, file)
        }
    }

    private companion object {
        /** How many literal lines each UI file outside the theme may hold: `<file>\t<count>`, a count that may only fall. */
        const val BASELINE = "src/test/resources/ui-literal-baseline.txt"

        /**
         * The Away periods section, plan-type fields, Down weeks select, plan notes, the Away and Realign cards, the
         * suggestions triage and Realign chart data, the Dashboard's season, readiness, fitness and suggestions summary data, the
         * plan builder's preview checklist, form state and shown errors, the span editor and the time off list.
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
                "DashboardFitness.kt",
                "SuggestionSummary.kt",
                "PreviewChecklist.kt",
                "FormErrors.kt",
                "GeneratorState.kt",
                "SpanEditorSection.kt",
                "TimeOffSection.kt",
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

        /** A trimmed line declaring a named constant, `val Compact = 640.dp`: the named form a literal should take. */
        val NAMED_CONSTANT = Regex("""^((private|internal) )?val [A-Z]\w*(: [\w<>]+)? = """)
    }
}
