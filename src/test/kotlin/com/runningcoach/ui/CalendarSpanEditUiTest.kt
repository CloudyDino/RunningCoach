package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AvailabilityService
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * The calendar's gestures on empty day space in Compose, with the mouse (availability SPEC AC 1–8, 31, 32; SPEC-8): a
 * click or a jitter below the drag slop opens the editor on its day, a drag marks and opens a range, a drag let go
 * outside the grid or ended by Esc opens nothing, and a chip's drag still moves it. By touch (C1) a tap opens the day's
 * editor, a long press then a drag marks a range, a swipe still scrolls the page, and a chip lifts after a long press.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarSpanEditUiTest {
    @TempDir
    lateinit var dir: Path

    private fun mar(day: Int): LocalDate = LocalDate(2027, 3, day)

    /** How many times the away period's detail asked to open Settings. */
    private var managed = 0

    /** Runs [test] on [MoveCalendar]'s calendar with its drawer docked, [height] tall when given, once its grid has loaded. */
    private fun onCalendar(
        prepare: (MoveCalendar) -> Unit = {},
        height: Dp? = null,
        test: ComposeUiTest.(CalendarHolder, MoveCalendar) -> Unit,
    ) {
        val calendar = MoveCalendar(dir).also(prepare)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            runBlocking { holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } } }
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides DOCKED) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            Box(height?.let { Modifier.height(it) } ?: Modifier) { CalendarScreen(holder) { managed++ } }
                        }
                    }
                }
                waitForIdle()
                test(holder, calendar)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    /** The bounds of March's day number [day] on the grid, the first of those reading it. */
    private fun ComposeUiTest.dayNumber(day: Int): Rect =
        onAllNodesWithText("$day").fetchSemanticsNodes().map { it.boundsInRoot }.minBy { it.top }

    /** The first and last day of the open editor, null when none is open. */
    private fun CalendarHolder.editorDays(): Pair<LocalDate, LocalDate>? =
        spans.state.value.editor
            ?.let { it.first to it.last }

    private fun ComposeUiTest.marked(): Int = onAllNodes(SemanticsMatcher.expectValue(DayMarked, true)).fetchSemanticsNodes().size

    /** Presses on day [from]'s number, drags past the slop and on to [to] in root coordinates, and holds. */
    private fun ComposeUiTest.dragFrom(
        from: Int,
        to: Offset,
    ) {
        val start = dayNumber(from).center
        onRoot().performMouseInput {
            moveTo(start)
            press()
            moveTo(start + Offset(DRAG_STEP, 0f))
            moveTo(to)
        }
        waitForIdle()
    }

    private fun ComposeUiTest.release() {
        onRoot().performMouseInput { release() }
        waitForIdle()
    }

    @Test
    fun `AC 1 and SPEC-8 a click on a day's empty space, or a press that moves less than the drag slop, opens its editor`() =
        onCalendar { holder, calendar ->
            onRoot().performMouseInput { click(dayNumber(20).center) }
            waitForIdle()
            assertEquals(mar(20) to mar(20), holder.editorDays())
            onNodeWithText("ADD TO CALENDAR").assertExists()
            onNodeWithText("Save").assertIsEnabled()

            onNodeWithText("Cancel").performClick()
            waitForIdle()
            val at = dayNumber(22).center
            onRoot().performMouseInput {
                moveTo(at)
                press()
                moveBy(Offset(JITTER, JITTER))
                release()
            }
            waitForIdle()

            assertEquals(mar(22) to mar(22), holder.editorDays())
            assertEquals(0, marked())
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 2 and 3 a drag across empty day space marks exactly the days it spans and opens the editor on them`() =
        onCalendar { holder, _ ->
            dragFrom(15, dayNumber(18).center)

            assertEquals(4, marked())
            assertEquals(
                mar(15)..mar(18),
                holder.state.value.range
                    ?.days,
            )
            assertNull(holder.spans.state.value.editor)

            release()

            assertEquals(mar(15) to mar(18), holder.editorDays())
            assertEquals(0, marked())
        }

    @Test
    fun `AC 4 and 5 a drag let go outside every day, or ended by Esc, opens no editor and leaves no day marked`() =
        onCalendar { holder, _ ->
            dragFrom(15, Offset(1f, 1f))
            assertEquals(0, marked())
            release()
            assertNull(holder.spans.state.value.editor)

            dragFrom(15, dayNumber(17).center)
            assertEquals(3, marked())
            // Esc, as the shell's shortcut sends it to the calendar.
            holder.escape()
            waitForIdle()
            assertEquals(0, marked())
            release()

            assertNull(holder.spans.state.value.editor)
            assertNull(holder.state.value.range)
        }

    @Test
    fun `AC 7 a chip's drag still moves it, and a press on a chip that cannot move starts no range`() =
        onCalendar { holder, calendar ->
            val chip = onNodeWithText("Easy 5 mi").fetchSemanticsNode().boundsInRoot
            val target = dayNumber(8).center
            onNodeWithText("Easy 5 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
                moveTo(target - chip.topLeft)
                release()
            }
            runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first { it.move?.preview != null } } }
            waitForIdle()
            assertNull(holder.spans.state.value.editor)
            holder.cancelMove()
            waitForIdle()

            // The done Easy 3 mi of Tue 2 Mar.
            val done = onNodeWithText("Easy 3 mi").fetchSemanticsNode().boundsInRoot
            onNodeWithText("Easy 3 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
                moveTo(dayNumber(16).center - done.topLeft)
            }
            waitForIdle()
            assertEquals(0, marked())
            release()

            assertNull(holder.spans.state.value.editor)
            assertTrue(calendar.server.writes().isEmpty())
        }

    /** The window's root; a tooltip shown by a held touch is a second root. */
    private fun ComposeUiTest.firstRoot() = onAllNodes(isRoot()).onFirst()

    /** Puts a touch down at [at] in root coordinates and holds it there past the platform's long-press timeout. */
    private fun ComposeUiTest.holdTouch(at: Offset) {
        firstRoot().performTouchInput { down(at) }
        mainClock.advanceTimeBy(HOLD_MS)
        waitForIdle()
    }

    /** Moves the held touch to [to] in root coordinates, through a point a drag step along the way, and lets it go. */
    private fun ComposeUiTest.dragTouchTo(to: Offset) {
        firstRoot().performTouchInput {
            moveBy(Offset(DRAG_STEP, 0f))
            moveTo(to)
        }
        waitForIdle()
    }

    @Test
    fun `C1 a tap on a day's empty space opens its editor, as a click does`() =
        onCalendar { holder, calendar ->
            onRoot().performTouchInput { click(dayNumber(20).center) }
            waitForIdle()

            assertEquals(mar(20) to mar(20), holder.editorDays())
            onNodeWithText("ADD TO CALENDAR").assertExists()
            assertEquals(0, marked())
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `C1 a long press then a drag across empty day space marks the days it spans and opens the editor on them`() =
        onCalendar { holder, _ ->
            holdTouch(dayNumber(15).center)
            assertEquals(
                mar(15)..mar(15),
                holder.state.value.range
                    ?.days,
                "the held day is marked at once",
            )

            dragTouchTo(dayNumber(18).center)
            assertEquals(4, marked())
            assertNull(holder.spans.state.value.editor)

            firstRoot().performTouchInput { up() }
            waitForIdle()
            assertEquals(mar(15) to mar(18), holder.editorDays())
            assertEquals(0, marked())
        }

    @Test
    fun `C1 a swipe across empty days scrolls the page and marks nothing, and a long press let go opens the held day`() =
        onCalendar(height = SHORT) { holder, _ ->
            val before = dayNumber(15).top
            val from = dayNumber(15).center
            onRoot().performTouchInput { swipe(from, from - Offset(0f, SWIPE), durationMillis = 200) }
            waitForIdle()

            assertTrue(dayNumber(15).top < before - SWIPE / 2, "the page scrolled: ${dayNumber(15).top} from $before")
            assertNull(holder.state.value.range)
            assertNull(holder.spans.state.value.editor)

            // A day still in view once scrolled.
            val shown = (15..28).first { dayNumber(it).center.y in IN_VIEW }
            holdTouch(dayNumber(shown).center)
            firstRoot().performTouchInput { up() }
            waitForIdle()
            assertEquals(mar(shown) to mar(shown), holder.editorDays())
        }

    @Test
    fun `C1 a chip lifts by touch only after a long press, then moves through the checked move`() =
        onCalendar { holder, calendar ->
            val chip = onNodeWithText("Easy 5 mi").fetchSemanticsNode().boundsInRoot
            onRoot().performTouchInput { swipe(chip.center, chip.center + Offset(3 * DRAG_STEP, 0f), durationMillis = 150) }
            waitForIdle()
            assertNull(
                holder.state.value.move
                    ?.preview,
                "a swipe over a chip moves nothing",
            )
            assertEquals(1, onAllNodesWithText("Easy 5 mi").fetchSemanticsNodes().size, "and lifts no copy")

            holdTouch(chip.center)
            dragTouchTo(dayNumber(8).center)
            firstRoot().performTouchInput { up() }
            runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first { it.move?.preview != null } } }
            waitForIdle()

            assertEquals(
                mar(8),
                holder.state.value.move!!
                    .preview!!
                    .check.changes
                    .single()
                    .to,
            )
            assertNull(holder.spans.state.value.editor)
            assertTrue(calendar.server.writes().isEmpty(), "nothing is written before the move is confirmed")
        }

    @Test
    fun `AC 8, 31 and 32 a span bar's click shows its detail, Edit and Delete for an event, Manage in Settings for an away period`() =
        onCalendar({ calendar ->
            calendar.events +=
                MoveCalendar.Event(900, "SICK", "2027-03-22T00:00:00", "Flu", null, null, null, "2027-03-24T00:00:00", "UNAVAILABLE")
            calendar.store.updateAthlete(
                OWNER,
            ) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2027-03-16", "2027-03-17", note = "Trip"))) }
        }) { holder, _ ->
            onNodeWithText("Sick · Flu").performClick()
            waitForIdle()

            assertEquals(900L, (holder.state.value.selection as? CalendarSelection.Span)?.entry?.span?.eventId)
            assertNull(holder.spans.state.value.editor)
            onNodeWithText("Edit").assertIsEnabled()
            onNodeWithText("Delete").assertIsEnabled()
            onNodeWithText(MANAGE_IN_SETTINGS).assertDoesNotExist()

            onNodeWithText("Away · Trip").performClick()
            waitForIdle()
            onNodeWithText("Edit").assertDoesNotExist()
            onNodeWithText(MANAGE_IN_SETTINGS).performClick()
            assertEquals(1, managed)
        }

    @Test
    fun `TEST-5 SPEC-3 a span event with sport limits shows Delete, Edit disabled and why, and its Delete is the only write`() =
        onCalendar({ calendar ->
            calendar.events +=
                MoveCalendar.Event(
                    900,
                    "HOLIDAY",
                    "2027-03-22T00:00:00",
                    "Lisbon",
                    null,
                    null,
                    null,
                    "2027-03-24T00:00:00",
                    "LIMITED",
                    sports = listOf("Ride"),
                )
        }) { holder, calendar ->
            onNodeWithText("Holiday · Lisbon", substring = true).performClick()
            waitForIdle()

            onNodeWithText("Edit").assertIsNotEnabled()
            onNodeWithText(AvailabilityService.SPORT_LIMITS).assertExists()
            onNodeWithText("Delete").assertIsEnabled().performClick()
            waitForIdle()
            onNodeWithText("This can't be undone.", substring = true).assertExists()
            runBlocking { holder.spans.confirmRemoval()!!.join() }

            assertEquals(listOf("DELETE /athlete/$OWNER/events/900"), calendar.server.writes().map { "${it.method} ${it.path}" })
        }

    private companion object {
        val DOCKED = 1440.dp

        /** Shorter than the calendar page, so it scrolls. */
        val SHORT = 400.dp

        /** Where a day's number is clear of the edges of the [SHORT] calendar, at the test's density of 1. */
        val IN_VIEW = 40f..360f
        const val DRAG_STEP = 20f

        /** A wobble well below any platform's drag slop. */
        const val JITTER = 1f
        const val TIMEOUT_MS = 30_000L

        /** Longer than any platform's long-press timeout. */
        const val HOLD_MS = 1_000L

        /** A swipe well past the touch slop. */
        const val SWIPE = 200f
    }
}
