package com.runningcoach.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.SpanKind
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone Calendar at 360×640 (PLAN phase 4): the month as an agenda of days, a workout's detail in a bottom sheet
 * with Move to… and Delete, a move checked and previewed with nothing written before Save, a long press then a drag
 * across day rows offering the range to time off, a workout card lifted by a long press, and a swipe that still scrolls.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarAgendaUiTest {
    @TempDir
    lateinit var dir: Path

    private fun mar(day: Int) = LocalDate(2027, 3, day)

    /** The athlete the shell has chosen, which a test may switch. */
    private val athlete = mutableStateOf(OWNER)

    /** Runs [test] on [MoveCalendar]'s calendar in the browser's phone frame, once its weeks have loaded. */
    private fun onAgenda(test: ComposeUiTest.(CalendarHolder, MoveCalendar, WebTimeOff) -> Unit) {
        val calendar = MoveCalendar(dir)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = CalendarHolder(session, scope)
            runBlocking { holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } } }
            val actions =
                object : WebCalendarActions, CalendarEditActions by holder, LooseCalendarActions by holder {
                    override val state get() = holder.state
                    override val editStatus = MutableStateFlow(WebCalendarEditStatus())
                    override val changes = MutableStateFlow(0)

                    override fun draggable(
                        entry: DayEntry,
                        calendar: CalendarState,
                    ) = holder.draggable(entry)

                    override fun drop(
                        entry: DayEntry,
                        date: LocalDate?,
                        calendar: CalendarState,
                    ) {
                        holder.drop(entry, date)
                    }

                    override fun select(
                        entry: DayEntry?,
                        calendar: CalendarState,
                    ) {
                        entry?.let(holder::select)
                    }

                    override fun calendarLoaded(calendar: CalendarState) = Unit

                    override fun startHistory() = null

                    override fun chooseMethod(method: com.runningcoach.domain.MethodId) = Unit
                }
            val timeOff = webTimeOff(session, scope)
            timeOff.calendar.calendarLoaded(holder.state.value)
            runDesktopComposeUiTest(WIDTH, HEIGHT) {
                setContent {
                    val size = DpSize(WIDTH.dp, HEIGHT.dp)
                    CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            val state by holder.state.collectAsState()
                            var selection by remember { mutableStateOf<CalendarSelection?>(null) }
                            ReadOnlyCalendar(
                                state,
                                "Runner",
                                selection,
                                { value ->
                                    timeOff.calendar.selectionChanged()
                                    selection = value
                                    actions.select((value as? CalendarSelection.Entry)?.entry, state)
                                },
                                {},
                                {},
                                CalendarRecoveryState(),
                                {},
                                {},
                                actions,
                                state,
                                WebCalendarEditStatus(),
                                false,
                                { it },
                                timeOff,
                                {},
                                {},
                                athlete = athlete.value,
                            )
                        }
                    }
                }
                waitForIdle()
                test(holder, calendar, timeOff)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    /** The window's root; the sheet and a tooltip are roots of their own. */
    private fun ComposeUiTest.firstRoot() = onAllNodes(isRoot()).onFirst()

    /** Day [day]'s number in its agenda row, March's (April's first days end the last week). */
    private fun ComposeUiTest.dayNumber(day: Int): Rect = onAllNodesWithText("$day").onFirst().fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.awaitState(
        holder: CalendarHolder,
        done: (CalendarState) -> Boolean,
    ) {
        runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first(done) } }
        waitForIdle()
    }

    /** Puts a touch down at [at] in root coordinates and holds it there past the platform's long-press timeout. */
    private fun ComposeUiTest.holdTouch(at: Offset) {
        firstRoot().performTouchInput { down(at) }
        mainClock.advanceTimeBy(HOLD_MS)
        waitForIdle()
    }

    /** Moves the held touch to [to] through a point a drag step along, and lets it go there. */
    private fun ComposeUiTest.dragTouchTo(to: Offset) {
        firstRoot().performTouchInput {
            moveBy(Offset(0f, DRAG_STEP))
            moveTo(to)
            up()
        }
        waitForIdle()
    }

    /** March 2027's day [day] in the date picker's grid, read as "Monday, 8 March 2027" (today's starts "Today, "). */
    private fun pickerDay(day: Int) =
        SemanticsMatcher("day $day of March 2027") { node ->
            node.config
                .getOrNull(SemanticsProperties.Text)
                .orEmpty()
                .any { it.text.matches(Regex("""(.+, )?$day March 2027""")) }
        }

    @Test
    fun `the month shows as an agenda of every day, a rest day saying so, and no month grid`() =
        onAgenda { _, _, _ ->
            (1..31).forEach { onAllNodesWithText("$it").onFirst().assertExists() }
            onAllNodesWithText("MON").onFirst().assertExists()
            onNodeWithText("Easy 5 mi").assertExists()
            assertTrue(onAllNodesWithText("Rest").fetchSemanticsNodes().isNotEmpty(), "a rest day says so")
            // The grid's week column and the legend's chip states are desktop's.
            onNodeWithText("WEEK").assertDoesNotExist()
            onNodeWithText("Tinted = done · outlined = planned · dashed = missed").assertDoesNotExist()
        }

    @Test
    fun `a tap on a workout opens its detail in a sheet with Move to and Delete workout`() =
        onAgenda { holder, calendar, _ ->
            onNodeWithText("Easy 5 mi").performClick()
            awaitState(holder) { it.move?.status != null && it.delete?.status != null }

            onNodeWithText("FRI 5 MAR", substring = true).assertExists()
            onNodeWithText(MOVE_TO).assertIsEnabled()
            onNodeWithText(DELETE_WORKOUT).assertIsEnabled()
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `Move to opens the date picker, then the checked move, with nothing written before Save and nothing on Cancel`() =
        onAgenda { holder, calendar, _ ->
            onNodeWithText("Easy 5 mi").performClick()
            awaitState(holder) { it.move?.status != null }
            onNodeWithText(MOVE_TO).performClick()
            waitForIdle()

            // The picker opens at once, as the phone's Move to… does, on the month the clock reads; the fixture is March 2027.
            while (onAllNodes(pickerDay(8)).fetchSemanticsNodes().isEmpty()) {
                onNodeWithContentDescription("Change to next month").performClick()
                waitForIdle()
            }
            onNode(pickerDay(8)).performClick()
            onNodeWithText("OK").performClick()
            awaitState(holder) { it.move?.preview != null }

            assertEquals(
                listOf(mar(8)),
                holder.state.value.move!!
                    .preview!!
                    .check.changes
                    .map { it.to },
            )
            onNodeWithText("Save").assertIsEnabled()
            assertTrue(calendar.server.writes().isEmpty(), "nothing is written before Save")
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            assertNull(
                holder.state.value.move
                    ?.preview,
            )
            assertTrue(calendar.server.writes().isEmpty(), "nor on Cancel")
        }

    @Test
    fun `a long press then a drag across day rows marks them and offers the range to time off, which opens the editor`() =
        onAgenda { _, calendar, timeOff ->
            holdTouch(dayNumber(1).center)
            dragTouchTo(dayNumber(3).center)

            assertEquals(3, onAllNodes(SemanticsMatcher.expectValue(DayMarked, true)).fetchSemanticsNodes().size)
            onNodeWithText(rangeBarLabel(mar(1)..mar(3))).assertExists()
            assertNull(timeOff.calendar.spans.state.value.editor, "nothing opens before the bar is answered")

            onNodeWithText(MARK_INJURY).performClick()
            waitForIdle()
            val editor = timeOff.calendar.spans.state.value.editor!!
            assertEquals(Triple(mar(1), mar(3), SpanKind.INJURED), Triple(editor.first, editor.last, editor.kind))
            onNodeWithText("ADD TO CALENDAR").assertExists()
            onNodeWithText(rangeBarLabel(mar(1)..mar(3))).assertDoesNotExist()
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `switching athletes drops the marked range and its bar`() =
        onAgenda { _, calendar, _ ->
            holdTouch(dayNumber(1).center)
            dragTouchTo(dayNumber(3).center)
            onNodeWithText(rangeBarLabel(mar(1)..mar(3))).assertExists()

            athlete.value = OTHER_ATHLETE
            waitForIdle()
            onNodeWithText(rangeBarLabel(mar(1)..mar(3))).assertDoesNotExist()
            assertTrue(onAllNodes(SemanticsMatcher.expectValue(DayMarked, true)).fetchSemanticsNodes().isEmpty(), "no day stays marked")
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `a swipe over the day rows scrolls the page and marks nothing`() =
        onAgenda { _, _, timeOff ->
            val before = dayNumber(4).top
            val from = dayNumber(4).center
            firstRoot().performTouchInput { swipe(from, from - Offset(0f, SWIPE), durationMillis = 200) }
            waitForIdle()

            assertTrue(dayNumber(4).top < before - SWIPE / 2, "the page scrolled: ${dayNumber(4).top} from $before")
            assertEquals(0, onAllNodes(SemanticsMatcher.expectValue(DayMarked, true)).fetchSemanticsNodes().size)
            onNodeWithText(MARK_AWAY).assertDoesNotExist()
            assertNull(timeOff.calendar.spans.state.value.editor)
        }

    @Test
    fun `a workout card lifted by a long press and let go on another day's row opens its move to that day, checked`() =
        onAgenda { holder, calendar, _ ->
            onAllNodesWithText("6").onFirst().performScrollTo()
            holdTouch(onNodeWithText("Easy 5 mi").fetchSemanticsNode().boundsInRoot.center)
            dragTouchTo(dayNumber(6).center)
            awaitState(holder) { it.move?.preview != null }

            assertEquals(
                listOf(mar(6)),
                holder.state.value.move!!
                    .preview!!
                    .check.changes
                    .map { it.to },
            )
            onNodeWithText("Save").assertExists()
            assertTrue(calendar.server.writes().isEmpty(), "nothing is written before the move is confirmed")
        }

    private fun webTimeOff(
        session: com.runningcoach.app.AthleteSession,
        scope: CoroutineScope,
    ): WebTimeOff {
        val timeOff = DesktopTimeOffSession(session)
        val none =
            object : WebThreshold {
                override val state = MutableStateFlow(PendingWritesState())

                override suspend fun refresh() = Unit

                override suspend fun check(write: PendingWrite) = Unit

                override suspend fun release(write: PendingWrite) = Unit

                override suspend fun write(
                    athleteId: String,
                    action: com.runningcoach.domain.SuggestionAction.WriteThreshold,
                ) = error("Not used")
            }
        return WebTimeOff(TimeOffHolder(timeOff, scope), CalendarSpans(timeOff, scope) {}, none, none, MutableStateFlow(0))
    }

    private companion object {
        const val WIDTH = 360
        const val HEIGHT = 640
        const val DRAG_STEP = 20f
        const val TIMEOUT_MS = 30_000L

        /** Longer than any platform's long-press timeout. */
        const val HOLD_MS = 1_000L

        /** A swipe well past the touch slop. */
        const val SWIPE = 200f

        const val OTHER_ATHLETE = "i2"
    }
}
