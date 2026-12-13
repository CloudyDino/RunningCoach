package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.TrainingLoadCalibration
import com.runningcoach.domain.WorkoutLoadEstimate
import com.runningcoach.domain.Zone
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.syntheticSuggestion
import com.runningcoach.ui.components.AdaptiveSheet
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.BottomSheet
import com.runningcoach.ui.components.CLOSE_BOTTOM_SHEET
import com.runningcoach.ui.components.CLOSE_SHEET
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Input
import com.runningcoach.ui.components.LOADING
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What the shared UI tells assistive technology and offers the keyboard: headings, named fields and progress, the
 * Fitness chart's values, calendar chips' and days' state and status, the keyboard's alternatives to the calendar's
 * drags, modal sheets and dialogs, Connect's checkbox and Suggestions' J/K rows.
 */
@OptIn(ExperimentalTestApi::class)
class SharedSemanticsUiTest {
    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    private fun role(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun ComposeUiTest.show(
        phone: Boolean = false,
        content: @Composable () -> Unit,
    ) = setContent {
        val size = if (phone) DpSize(390.dp, 844.dp) else DpSize(1280.dp, 800.dp)
        CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width) {
            RunningCoachTheme(ThemeMode.DARK) { content() }
        }
    }

    // Headings

    @Test
    fun `page and card titles are headings, at desktop widths and in a phone frame`() {
        for (phone in listOf(false, true)) {
            runComposeUiTest {
                show(phone) { Page("Calendar") { PanelHeader("Fitness") } }
                onNode(hasText("Calendar") and heading).assertExists()
                onNode(hasText("Fitness") and heading).assertExists()
            }
        }
    }

    @Test
    fun `a full-screen sheet's title is a heading`() =
        runComposeUiTest {
            show(phone = true) { AdaptiveSheet({}, "Review the new plan", actions = {}, content = {}, dialog = {}) }
            onNode(hasText("Review the new plan") and heading).assertExists()
        }

    // Progress

    @Test
    fun `the loading line and a busy button's spinner are named, and the button keeps its own name`() =
        runComposeUiTest {
            show {
                Column {
                    Page("Dashboard", loading = true) {}
                    AppButton("Save", {}, busy = true)
                }
            }
            val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
            onAllNodes(progress and hasContentDescription(LOADING)).assertCountEquals(2)
            val save = onNode(role(Role.Button) and hasText("Save"))
            save.assertIsNotEnabled()
            save.assert(!hasContentDescription(LOADING))
        }

    // Fields

    @Test
    fun `a field is named by its label with its help, or its error, and an error marks it invalid`() =
        runComposeUiTest {
            show {
                Column {
                    Field("Goal time", "", {}, help = "h:mm:ss")
                    Field("Plan name", "", {}, placeholder = "Spring marathon", error = "Give the plan a name")
                    DateRangeField("Away", null, null, {}, {})
                    Input("", {}, placeholder = "Your id", label = "Athlete id")
                }
            }
            val error = SemanticsProperties.Error
            onNode(hasSetTextAction() and hasContentDescription("Goal time, h:mm:ss"))
                .assert(SemanticsMatcher.keyNotDefined(error))
            onNode(hasSetTextAction() and hasContentDescription("Plan name, Give the plan a name"))
                .assert(SemanticsMatcher.expectValue(error, "Give the plan a name"))
            onNode(hasSetTextAction() and hasContentDescription("Away, First day")).assertExists()
            onNode(hasSetTextAction() and hasContentDescription("Away, Last day")).assertExists()
            onNode(hasSetTextAction() and hasContentDescription("Athlete id")).assertExists()
            // Never by its placeholder.
            onAllNodes(hasSetTextAction() and hasContentDescription("Spring marathon")).assertCountEquals(0)
        }

    // The Fitness chart

    @Test
    fun `the Fitness chart is a described image with each day's values as text`() =
        runComposeUiTest {
            val today = LocalDate(2027, 3, 3)
            val view =
                FitnessView(
                    today,
                    listOf(
                        FitnessDay(LocalDate(2027, 3, 1), 40.0, 38.0),
                        FitnessDay(today, 42.0, 45.0),
                        FitnessDay(LocalDate(2027, 3, 4), 41.0, 43.0),
                    ),
                )
            show { FitnessChart(view) }
            onNode(role(Role.Image) and hasContentDescription(fitnessChartText(view))).assertExists()
            onNodeWithText("Mon 1 Mar: fitness 40, fatigue 38, form 2").assertExists()
            onNodeWithText("Wed 3 Mar: fitness 42, fatigue 45, form \u22123").assertExists()
            onNodeWithText("Thu 4 Mar, projected: fitness 41, fatigue 43, form \u22122").assertExists()
        }

    @Test
    fun `plan preview shows per-workout load and the estimate adds a separate Form chart`() {
        val plan =
            PlanFixtures.plan(
                PlanFixtures.request(DanielsMethod(), weeks = 16, raceDistanceM = HALF_MARATHON_M),
                ceilingFactor = 1.5,
            )
        val selectedWeek = plan.workouts.first().weekIndex
        val workoutLoads = plan.workouts.associateWith { WorkoutLoadEstimate(25.0, 25.0) }
        runComposeUiTest {
            show {
                PlanPreview(
                    plan,
                    selectedWeek = selectedWeek,
                    workoutLoads = workoutLoads,
                    onSelectWeek = {},
                )
            }
            onAllNodesWithText("Est. load ~25")
                .assertCountEquals(plan.workouts.count { it.weekIndex == selectedWeek })
        }

        val anchor = LocalDate(2027, 3, 3)
        val start = anchor.plus(1, kotlinx.datetime.DateTimeUnit.DAY)
        val projection =
            FitnessProjection.project(
                start,
                start.plus(3, kotlinx.datetime.DateTimeUnit.DAY),
                anchor,
                54.0,
                66.0,
                mapOf(start to 20.0, start.plus(2, kotlinx.datetime.DateTimeUnit.DAY) to 22.0),
            )
        runComposeUiTest {
            show { FitnessProjectionView(projection, TrainingLoadCalibration(1.0, 0, null)) }
            onAllNodes(role(Role.Image)).assertCountEquals(2)
            onNode(role(Role.Image) and hasContentDescription("Form, 3 Mar to 7 Mar. Form zones:", substring = true))
                .assertExists()
            onNodeWithText("Uncalibrated pace-load estimate · fewer than three recent runs with load data.").assertExists()
        }
    }

    // Calendar chips and days

    private val mar1 = LocalDate(2027, 3, 1)

    private fun entry(
        day: Int,
        title: String,
        state: EntryState,
    ) = DayEntry(LocalDate(2027, 3, day), title, state, Zone.E, false, 8000.0, null, null, null, null)

    private val easy = entry(3, "Easy 5 mi", EntryState.PLANNED)
    private val tempo = entry(4, "Tempo 6 mi", EntryState.MISSED)
    private val long = entry(2, "Long 10 mi", EntryState.COMPLETED)

    private fun week(vararg entries: DayEntry) =
        CalendarWeek(
            mar1,
            (0..6).map { i ->
                val date = LocalDate(2027, 3, 1 + i)
                CalendarDay(date, true, false, entries.filter { it.date == date })
            },
            0.0,
            0.0,
            0,
            0,
            0,
        )

    @Test
    fun `a chip says its status in words, and whether it is selected or moving`() =
        runComposeUiTest {
            show {
                Column {
                    EntryChip(easy, selected = true, onClick = {})
                    EntryChip(tempo, moving = true, onClick = {})
                    EntryChip(long, onClick = {})
                }
            }
            onNode(hasContentDescription("Easy 5 mi, Wed 3 Mar, Easy, ", substring = true)).apply {
                // Said in words too: the browser drops the selected state on a button.
                assert(hasContentDescription(", planned, selected", substring = true))
                assertIsSelected()
            }
            onNode(hasContentDescription("Tempo 6 mi, Thu 4 Mar", substring = true)).apply {
                assert(hasContentDescription("Tempo 6 mi, Thu 4 Mar, Easy, 5.0 mi, missed, moving"))
                assertIsNotSelected()
            }
            onNode(hasContentDescription("Long 10 mi, Tue 2 Mar", substring = true))
                .assert(hasContentDescription(", done", substring = true))
        }

    @Test
    fun `every piece of a span bar is named by its span, and says it is selected while its detail shows`() =
        runComposeUiTest {
            val holiday = CalendarSpan(7, SpanKind.HOLIDAY, mar1, LocalDate(2027, 3, 3), "Holiday", null)
            val other = CalendarSpan(8, SpanKind.SICK, LocalDate(2027, 3, 5), LocalDate(2027, 3, 5), "Sick", null)
            val week =
                week().let { w ->
                    w.copy(
                        days =
                            w.days.map { d ->
                                d.copy(spans = listOf(holiday, other).filter { d.date in it.first..it.last }.map { SpanEntry(it, d.date) })
                            },
                    )
                }
            val chosen = CalendarSelection.Span(SpanEntry(holiday, mar1))
            show {
                MonthGridView(
                    listOf(week),
                    chosen,
                    false,
                    Modifier,
                    {},
                    { false },
                    emptyList(),
                    null,
                    DayGestures({}, {}, {}, {}),
                ) { _, _ -> }
            }
            val pieces = onAllNodes(role(Role.Button) and hasContentDescription(spanSpokenLabel(chosen.entry, selected = true)))
            pieces.assertCountEquals(3)
            (0..2).forEach { pieces[it].assertIsSelected() }
            assertTrue(spanSpokenLabel(chosen.entry, selected = true).endsWith(", selected"))
            onNode(role(Role.Button) and hasContentDescription("Sick", substring = true)).apply {
                assert(!hasContentDescription(", selected", substring = true))
                assertIsNotSelected()
            }
        }

    @Test
    fun `a day's date is a button that marks time off from the keyboard or assistive technology, and says when it is marked`() =
        runComposeUiTest {
            val clicked = mutableListOf<LocalDate>()
            show {
                MonthGridView(
                    listOf(week(easy)),
                    null,
                    strips = false,
                    Modifier,
                    {},
                    { false },
                    emptyList(),
                    LocalDate(2027, 3, 5)..LocalDate(2027, 3, 6),
                    DayGestures({ clicked += it }, {}, {}, {}),
                ) { _, _ -> }
            }
            val day = onNode(hasContentDescription(dayActionLabel(mar1, today = false, marked = false)))
            day.assert(role(Role.Button)).assertIsNotSelected()
            day.requestFocus()
            day.assertIsFocused()
            day.performKeyInput { pressKey(Key.Enter) }
            assertEquals(listOf(mar1), clicked)
            day.performKeyInput { pressKey(Key.Spacebar) }
            day.performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(List(3) { mar1 }, clicked)
            // A tap on the date still reaches the day once, as it did before it was a control.
            day.performClick()
            assertEquals(List(4) { mar1 }, clicked)

            onAllNodes(markedDay).assertCountEquals(2)
            onNode(hasContentDescription(dayActionLabel(LocalDate(2027, 3, 5), today = false, marked = true))).assertIsSelected()
        }

    @Test
    fun `a chip chosen from the keyboard moves focus to its detail, whose Move to is the next stops away`() =
        runComposeUiTest {
            var selection by mutableStateOf<CalendarSelection?>(null)
            show {
                Row {
                    MonthGridView(
                        listOf(week(easy, tempo)),
                        selection,
                        strips = false,
                        Modifier.weight(1f),
                        { selection = it },
                        { false },
                        emptyList(),
                        null,
                        DayGestures({}, {}, {}, {}),
                    ) { _, _ -> }
                    Box(Modifier.width(DrawerWidth).testTag(DETAIL)) {
                        (selection as? CalendarSelection.Entry)?.let { shown ->
                            WorkoutDetail(shown.entry, { selection = null }, emptyList()) { AppButton(MOVE_TO, {}) }
                        }
                    }
                }
            }
            // A pointer's choice leaves the detail to the pointer.
            onNode(hasContentDescription("Tempo 6 mi,", substring = true)).performClick()
            waitForIdle()
            onAllNodes(isFocused() and hasAnyAncestor(hasTestTag(DETAIL))).assertCountEquals(0)

            val chip = onNode(hasContentDescription("Easy 5 mi,", substring = true))
            chip.requestFocus()
            chip.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(easy, (selection as CalendarSelection.Entry).entry)
            onNode(isFocused()).assert(hasAnyAncestor(hasTestTag(DETAIL)))
            var tabs = 0
            while (onAllNodes(isFocused() and hasText(MOVE_TO)).fetchSemanticsNodes().isEmpty() && tabs < 10) {
                onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                waitForIdle()
                tabs++
            }
            onNode(hasText(MOVE_TO)).assertIsFocused()
        }

    @Test
    fun `a chip whose detail already shows still runs its click from the keyboard before focus moves there`() =
        runComposeUiTest {
            var selection by mutableStateOf<CalendarSelection?>(null)
            show {
                Row {
                    MonthGridView(
                        listOf(week(easy, tempo)),
                        selection,
                        strips = false,
                        Modifier.weight(1f),
                        { selection = it },
                        { false },
                        emptyList(),
                        null,
                        DayGestures({}, {}, {}, {}),
                    ) { _, _ -> }
                    // As the wide calendar docks today's workout before any is chosen.
                    val shown = (selection as? CalendarSelection.Entry)?.entry ?: easy
                    Box(Modifier.width(DrawerWidth).testTag(DETAIL)) {
                        WorkoutDetail(shown, { selection = null }, emptyList()) { AppButton(MOVE_TO, {}) }
                    }
                }
            }
            val chip = onNode(hasContentDescription("Easy 5 mi,", substring = true))
            chip.requestFocus()
            chip.performKeyInput { keyDown(Key.Enter) }
            waitForIdle()
            // Going down, the key leaves focus on the chip, which waits for it to come up.
            chip.assertIsFocused()
            onRoot().performKeyInput { keyUp(Key.Enter) }
            waitForIdle()
            assertEquals(easy, (selection as? CalendarSelection.Entry)?.entry, "the chip's click ran")
            onNode(isFocused()).assert(hasAnyAncestor(hasTestTag(DETAIL)))
        }

    // Sheets and dialogs

    @Test
    fun `a dialog takes focus as it opens, keeps Tab inside, closes on Esc and gives focus back to what opened it`() =
        runComposeUiTest {
            var dismissed by mutableIntStateOf(0)
            show {
                var open by remember { mutableStateOf(false) }
                Column {
                    AppButton("Before", {})
                    AppButton("Delete workouts", { open = true })
                }
                if (open) {
                    ConfirmDialog("Delete 3 workouts?", "Synthetic.", "Delete", { open = false }, {
                        open = false
                        dismissed++
                    })
                }
            }
            val trigger = onNode(role(Role.Button) and hasText("Delete workouts"))
            trigger.requestFocus()
            trigger.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            val inDialog = hasAnyAncestor(isDialog())
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Delete 3 workouts?")).assertIsFocused()
            onNode(hasText("Delete 3 workouts?") and heading).assertExists()
            val visited = mutableSetOf<String>()
            repeat(6) {
                onNode(isFocused() and inDialog).performKeyInput { pressKey(Key.Tab) }
                waitForIdle()
                val focused = onNode(isFocused() and inDialog).fetchSemanticsNode()
                focused.config.getOrElse(SemanticsProperties.Text) { emptyList() }.forEach { visited += it.text }
            }
            assertEquals(setOf("Delete", "Cancel"), visited, "Tab cycles through the dialog's own buttons")
            onNode(role(Role.Button) and hasText("Before")).assert(!isFocused())

            onNode(isFocused() and inDialog).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onAllNodes(isDialog()).assertCountEquals(0)
            assertEquals(1, dismissed)
            trigger.assertIsFocused()
        }

    @Test
    fun `a phone's full-screen sheet has a named close and closes on Esc`() =
        runComposeUiTest {
            var dismissed by mutableIntStateOf(0)
            var open by mutableStateOf(true)
            show(phone = true) {
                if (open) {
                    AdaptiveSheet({
                        open = false
                        dismissed++
                    }, "Hard efforts", actions = { AppButton("Done", {}) }, content = {}, dialog = {})
                }
            }
            onNode(role(Role.Button) and hasContentDescription(CLOSE_SHEET)).assertExists()
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Hard efforts")).assertIsFocused()
            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(1, dismissed)
        }

    @Test
    fun `a bottom sheet has a Close sheet button for the keyboard and assistive technology`() =
        runComposeUiTest {
            var dismissed by mutableIntStateOf(0)
            show(phone = true) { BottomSheet({ dismissed++ }, title = "Athletes") { AppButton("Settings", {}) } }
            onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Athletes")).assertIsFocused()
            val close = onNode(role(Role.Button) and hasContentDescription(CLOSE_BOTTOM_SHEET))
            close.performSemanticsAction(SemanticsActions.OnClick)
            close.requestFocus()
            close.performKeyInput { pressKey(Key.Enter) }
            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals(3, dismissed)
        }

    // Connect and Suggestions

    @Test
    fun `Connect's Remember me is one checkbox, named by its text, that toggles and can be disabled`() =
        runComposeUiTest {
            var remember by mutableStateOf(false)
            var enabled by mutableStateOf(true)
            show { RememberChoice(remember, enabled) { remember = it } }
            onAllNodes(role(Role.Checkbox)).assertCountEquals(1)
            val box = onNode(role(Role.Checkbox) and hasText("Remember me on this device"))
            box.assertIsOff()
            box.performClick()
            box.assertIsOn()
            box.performKeyInput { pressKey(Key.Spacebar) }
            box.assertIsOff()
            enabled = false
            waitForIdle()
            box.assertIsNotEnabled()
        }

    @Test
    fun `the suggestion row J and K move to is selected, one at a time, as a group holding its Review`() =
        runComposeUiTest {
            val shortcuts = ShortcutState()
            val suggestions = listOf(syntheticSuggestion(fingerprint = "a"), syntheticSuggestion(fingerprint = "b"))
            show {
                CompositionLocalProvider(LocalShortcuts provides shortcuts) {
                    TriageList(suggestions, true, SuggestionActions({}, {}, true), null, true, null, null, null, null)
                }
            }
            val row = isSelected() and SemanticsMatcher.expectValue(SemanticsProperties.IsTraversalGroup, true)
            onAllNodes(row).assertCountEquals(0)

            runOnIdle { shortcuts.screen!!(Shortcut.NextRow) }
            waitForIdle()
            val first = onNode(row).apply { assert(hasAnyDescendant(role(Role.Button) and hasText("Review"))) }.fetchSemanticsNode().id

            runOnIdle { shortcuts.screen!!(Shortcut.NextRow) }
            waitForIdle()
            onAllNodes(row).assertCountEquals(1)
            assertNotEquals(first, onNode(row).fetchSemanticsNode().id)

            runOnIdle { shortcuts.screen!!(Shortcut.PreviousRow) }
            waitForIdle()
            assertEquals(first, onNode(row).fetchSemanticsNode().id)
        }

    private companion object {
        const val DETAIL = "detail"
    }
}
