package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheckResult
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The calendar's move in Compose (move SPEC AC 18–20, 22–24, 74): with key events alone, open a workout's drawer, move it,
 * cancel a preview and accept a deviation, in no particular Tab order; and with the mouse, drag a chip onto a day.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarMoveUiTest {
    @TempDir
    lateinit var dir: Path

    private fun mar(day: Int) = LocalDate.of(2027, 3, day)

    @Test
    fun `the preview's lines name each session's dates, each week's volume and each accepted deviation`() {
        assertEquals(
            "Easy 5 mi: Thu 10 Dec → Sat 12 Dec",
            moveLine(MoveChange(1, 1, "Easy 5 mi", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 12))),
        )
        val week = MoveWeekVolume(LocalDate.of(2026, 12, 7), 28 * MoveCalendar.METERS_PER_MILE, 32 * MoveCalendar.METERS_PER_MILE)
        assertEquals("Week of Mon 7 Dec: 28.0 mi → 32.0 mi", weekVolumeLine(week, VolumeUnit.DISTANCE_M, Units.MILES))
        assertEquals(
            "Week of Mon 7 Dec: 45 min → 50 min",
            weekVolumeLine(MoveWeekVolume(week.monday, 2700.0, 3000.0), VolumeUnit.TIME_SEC, Units.MILES),
        )
    }

    @Test
    fun `a drop lands on the day whose cell holds the pointer, and outside every cell on none`() {
        val cells = mapOf(mar(1) to Rect(0f, 0f, 100f, 100f), mar(2) to Rect(100f, 0f, 200f, 100f))

        assertEquals(mar(2), dropTarget(cells, Offset(150f, 50f)))
        assertEquals(mar(1), dropTarget(cells, Offset(0f, 0f)))
        assertNull(dropTarget(cells, Offset(250f, 50f)))
    }

    @Test
    fun `a dragged chip's copy follows the pointer from where it was grabbed`() {
        val drag = ChipDrag.start(chipOn(mar(5), 82), Rect(100f, 200f, 180f, 230f), Offset(10f, 5f))
        assertEquals(Offset(110f, 205f), drag.point)
        assertEquals(Offset(100f, 200f), drag.topLeft)

        val moved = drag.movedBy(Offset(-40f, 75f)).movedBy(Offset(5f, 5f))

        assertEquals(Offset(75f, 285f), moved.point)
        assertEquals(Offset(65f, 280f), moved.topLeft)
        assertEquals(drag.bounds, moved.bounds)
    }

    @Test
    fun `a swap shows exchanged while previewed or saving, and once saved until the grid shows it, a move of one session never`() {
        val before = weeksOf(chipOn(mar(4), 81, "Easy 4 mi"), chipOn(mar(5), 82, "Easy 5 mi"))
        val after = weeksOf(chipOn(mar(4), 81, "Easy 5 mi"), chipOn(mar(5), 82, "Easy 4 mi"))
        val move = MoveState(PLAN_ID, 82, mar(5), mar(3), mar(31))

        assertEquals(SWAP, shownSwap(move.copy(preview = previewOf(SWAP)), before))
        assertEquals(SWAP, shownSwap(move.copy(preview = previewOf(SWAP), saving = true), before))
        assertEquals(SWAP, shownSwap(move.copy(landing = SWAP), before), "saved, the grid not read again yet")
        assertEquals(emptyList(), shownSwap(move.copy(landing = SWAP), after))
        assertEquals(emptyList(), shownSwap(move.copy(preview = previewOf(SWAP.take(1))), before))
        assertEquals(emptyList(), shownSwap(move, before))
        assertEquals(emptyList(), shownSwap(null, before))
    }

    @Test
    fun `each swapped chip flies to the other's place, and none while a chip is not laid out`() {
        val four = chipOn(mar(4), 81, "Easy 4 mi")
        val five = chipOn(mar(5), 82, "Easy 5 mi")
        val fourAt = Rect(0f, 40f, 90f, 60f)
        val fiveAt = Rect(100f, 40f, 190f, 60f)
        val chips = mapOf((mar(4) to 81L) to fourAt, (mar(5) to 82L) to fiveAt)

        assertEquals(
            listOf(SwapFlight(five, fiveAt, fourAt), SwapFlight(four, fourAt, fiveAt)),
            swapFlights(SWAP, weeksOf(four, five), chips),
        )
        assertEquals(emptyList(), swapFlights(SWAP, weeksOf(four, five), chips - (mar(4) to 81L)))
    }

    /** A planned chip of workout [workoutId] on [date], titled [title]. */
    private fun chipOn(
        date: LocalDate,
        workoutId: Long,
        title: String = "Easy",
    ) = DayEntry(
        date,
        title,
        EntryState.PLANNED,
        null,
        false,
        null,
        null,
        null,
        PlanWorkout(workoutId, PLAN_ID, 0, title, null, null),
        null,
    )

    /** One week holding [entries], each on its own day. */
    private fun weeksOf(vararg entries: DayEntry) =
        listOf(
            CalendarWeek(
                mar(1),
                entries.map { CalendarDay(it.date, inMonth = true, isToday = false, entries = listOf(it)) },
                0.0,
                0.0,
                0,
                0,
                0,
            ),
        )

    /** A preview of [changes] with nothing against them. */
    private fun previewOf(changes: List<MoveChange>) =
        MovePreview(
            PLAN_ID,
            OWNER,
            changes.first().workoutId,
            changes.first().to,
            MoveCheckResult(null, changes, emptyList(), emptyList(), emptyList()),
            "",
        )

    /** Runs [test] on [MoveCalendar]'s calendar drawn [width] wide, once its grid has loaded. */
    private fun onCalendar(
        width: Dp,
        prepare: (MoveCalendar) -> Unit = {},
        test: ComposeUiTest.(CalendarHolder, MoveCalendar) -> Unit,
    ) {
        val calendar = MoveCalendar(dir).also(prepare)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = CalendarHolder(session, scope)
            runBlocking { holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } } }
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides width) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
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

    /** Waits, in real time, until [done] holds of [holder]'s state. */
    private fun ComposeUiTest.awaitState(
        holder: CalendarHolder,
        done: (CalendarState) -> Boolean,
    ) {
        runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first(done) } }
        waitForIdle()
    }

    /** Presses Tab until a node [matcher] matches has the focus. */
    private fun ComposeUiTest.tabTo(matcher: SemanticsMatcher) {
        repeat(MAX_TABS) {
            if (onAllNodes(matcher and isFocused()).fetchSemanticsNodes().isNotEmpty()) return
            onRoot().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
        }
        fail("Tab never reached ${matcher.description}")
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /**
     * Types [text] into the focused field. The desktop test harness's key presses carry no characters, so the text goes
     * in through the field's own text input, never the pointer.
     */
    private fun ComposeUiTest.type(text: String) {
        onNode(isFocused() and hasSetTextAction()).performTextInput(text)
        waitForIdle()
    }

    /** Opens Thu 4 Mar's workout's drawer and its date picker with the keyboard. */
    private fun ComposeUiTest.openPickerByKeyboard(holder: CalendarHolder) {
        tabTo(hasText("Easy 4 mi"))
        press(Key.Enter)
        awaitState(holder) { it.move?.workoutId == 81L && it.move?.status != null }
        tabTo(hasText(MOVE_TO))
        press(Key.Enter)
        awaitState(holder) { it.move?.picking == true }
        tabTo(hasSetTextAction())
    }

    @Test
    fun `move-B RR-2 while a move saves, the plan picker and the athlete switcher are disabled and say Saving move`() {
        val calendar = MoveCalendar(dir)
        val session = calendar.session(MoveCalendar.COACHED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = CalendarHolder(session, scope)
            val connect = ConnectHolder(session.services, scope)
            val summaries = AthleteSummariesHolder(session, scope, MutableStateFlow(emptyMap()))
            runBlocking {
                holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } }
                holder.select(
                    holder.state.value.weeks
                        .flatMap { w -> w.days.flatMap { it.entries } }
                        .single { it.workout?.id == 81L },
                )
                holder.state.first { it.move?.status != null }
                holder.chooseMoveDate(mar(6))!!.join()
            }
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides OVERLAID) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            Row {
                                val saving =
                                    holder.state
                                        .collectAsState()
                                        .value.savingMove
                                Box(
                                    Modifier.width(280.dp),
                                ) { AthleteSwitcher(session, connect, summaries, {}, rail = false, locked = saving) }
                                CalendarScreen(holder)
                            }
                        }
                    }
                }
                waitForIdle()
                onNode(hasText("Plan", substring = true) and hasClickAction()).assertIsEnabled()

                val save = holder.saveMove()!!
                runBlocking { withTimeout(TIMEOUT_MS) { calendar.putReached.await() } }
                awaitState(holder) { it.savingMove }

                assertEquals(2, onAllNodesWithText(CalendarHolder.SAVING_MOVE).fetchSemanticsNodes().size)
                onNode(hasText("Plan", substring = true) and hasClickAction()).assertIsNotEnabled()
                onNode(hasText(OWNER, substring = true) and hasClickAction()).assertIsNotEnabled()

                gate.complete(Unit)
                runBlocking { withTimeout(TIMEOUT_MS) { save.join() } }
                awaitState(holder) { !it.savingMove }
                assertEquals(0, onAllNodesWithText(CalendarHolder.SAVING_MOVE).fetchSemanticsNodes().size)
                onNode(hasText("Plan", substring = true) and hasClickAction()).assertIsEnabled()
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun `AC 74 with the keyboard alone a workout is moved, a preview cancelled, and a deviation accepted with a reason`() =
        onCalendar(OVERLAID, prepare = {
            it.store.updateAthlete(OWNER) { s -> s.copy(awayPeriods = listOf(AwayPeriodRecord("2027-03-08", "2027-03-08"))) }
        }) {
            holder,
            calendar,
            ->
            openPickerByKeyboard(holder)
            type("2027-03-06")
            awaitState(holder) { it.move?.preview != null }
            tabTo(hasText("Cancel"))
            press(Key.Enter)
            assertNull(
                holder.state.value.move
                    ?.preview,
            )
            assertTrue(calendar.server.writes().isEmpty())

            tabTo(hasText(MOVE_TO))
            press(Key.Enter)
            awaitState(holder) { it.move?.picking == true }
            tabTo(hasSetTextAction())
            type("2027-03-08")
            awaitState(holder) { it.move?.preview != null }
            tabTo(hasText(ACCEPT_DEVIATION))
            press(Key.Spacebar)
            tabTo(hasSetTextAction())
            type("Away, ran it early")
            assertTrue(
                holder.state.value.move!!
                    .canSave,
            )
            tabTo(hasText("Save"))
            press(Key.Enter)

            awaitState(holder) { it.move?.verified == true }
            assertEquals("2027-03-08T00:00:00", calendar.event(81).start)
            assertEquals(
                "Away, ran it early",
                calendar.store
                    .load()
                    .plans
                    .getValue("8")
                    .acceptedDeviations
                    .single()
                    .reason,
            )
        }

    @Test
    fun `AC 70 and 71 the first Esc closes the picker or the preview, and the next closes the overlaid drawer`() =
        onCalendar(OVERLAID) { holder, _ ->
            openPickerByKeyboard(holder)
            press(Key.Escape)
            assertEquals(
                false,
                holder.state.value.move
                    ?.picking,
            )
            assertTrue(holder.state.value.selection != null)

            tabTo(hasText(MOVE_TO))
            press(Key.Enter)
            awaitState(holder) { it.move?.picking == true }
            tabTo(hasSetTextAction())
            type("2027-03-06")
            awaitState(holder) { it.move?.preview != null }
            press(Key.Escape)
            assertNull(
                holder.state.value.move
                    ?.preview,
            )
            assertTrue(holder.state.value.selection != null)

            press(Key.Escape)
            assertNull(holder.state.value.selection)
        }

    /** Drags the chip titled [title] with the mouse and lets it go over the day numbered [day]. */
    private fun ComposeUiTest.drag(
        title: String,
        day: String,
    ) {
        val chip = onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        val target = onNodeWithText(day).fetchSemanticsNode().boundsInRoot.center
        onNodeWithText(title).performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(DRAG_STEP, DRAG_STEP))
            moveTo(target - chip.topLeft)
            release()
        }
        waitForIdle()
    }

    @Test
    fun `AC 18 to 20 a movable chip dragged onto a day previews that move, and a done chip or one let go on its day none`() =
        onCalendar(DOCKED) { holder, calendar ->
            drag("Easy 3 mi", "8")
            // The docked drawer still shows today's workout, with its move.
            assertNull(holder.state.value.selection)
            assertNull(
                holder.state.value.move
                    ?.preview,
            )
            drag("Easy 5 mi", "5")
            assertNull(
                holder.state.value.move
                    ?.preview,
            )

            drag("Easy 5 mi", "8")

            awaitState(holder) { it.move?.preview != null }
            assertEquals(
                listOf(82L to mar(8)),
                holder.state.value.move!!
                    .preview!!
                    .check.changes
                    .map { it.workoutId to it.to },
            )
            onNodeWithText(
                moveLine(
                    holder.state.value.move!!
                        .preview!!
                        .check.changes
                        .single(),
                ),
            ).assertExists()
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `CA-12 the docked drawer's default entry shows Move to, enabled, before any chip is chosen`() =
        onCalendar(DOCKED) { holder, _ ->
            awaitState(holder) { it.move?.workoutId == 85L && it.move?.status == MoveEntryStatus.Enabled }

            assertNull(holder.state.value.selection)
            onNodeWithText(MOVE_TO).assertIsEnabled()
            onNodeWithText(MOVE_TO).performClick()
            awaitState(holder) { it.move?.picking == true }
        }

    @Test
    fun `AC 126 the preview warns that the moved workout's accepted deviation no longer applies on its new date`() {
        val held = AcceptedDeviationRecord(81, "2027-03-04", "Limited day", null, "Short lunch run")
        onCalendar(DOCKED, prepare = { it.storeRecord(it.record().copy(acceptedDeviations = listOf(held))) }) { holder, _ ->
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            awaitState(holder) { it.move?.workoutId == 81L && it.move?.status != null }
            onNodeWithText("Deviation accepted: Limited day — Short lunch run").assertExists()

            holder.chooseMoveDate(mar(6))
            awaitState(holder) { it.move?.preview != null }

            onNodeWithText("Accepted deviation \"Limited day — Short lunch run\" no longer applies on the new date").assertExists()
        }
    }

    @Test
    fun `AC 18 a dragged chip's lifted copy follows the pointer while the chip stays in its cell, and goes when let go`() =
        onCalendar(DOCKED) { _, _ ->
            val chip = titled("Easy 5 mi").single()
            onNodeWithText("Easy 5 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
            }
            waitForIdle()
            val lifted = titled("Easy 5 mi").single { it != chip }

            onRoot().performMouseInput { moveBy(Offset(DRAG_STEP, 0f)) }
            waitForIdle()

            val followed = lifted.topLeft + Offset(DRAG_STEP, 0f)
            val shown = titled("Easy 5 mi")
            assertTrue(chip in shown, "the chip stays in its cell")
            assertTrue(shown.any { it.topLeft.near(followed) }, "$shown")
            // Let go on its own day, which previews nothing.
            onRoot().performMouseInput {
                moveBy(Offset(-2 * DRAG_STEP, -DRAG_STEP))
                release()
            }
            waitForIdle()
            assertEquals(listOf(chip), titled("Easy 5 mi"))
        }

    @Test
    fun `AC 22 a swap's two chips fly to each other's places while it is previewed, and are gone once it is cancelled`() =
        onCalendar(DOCKED) { holder, _ ->
            val five = titled("Easy 5 mi").single().topLeft
            // Thu 4 Mar's, on the first row; Mon 8 Mar's is on the next.
            val four = titled("Easy 4 mi").minBy { it.top }.topLeft
            val entry =
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 82L }

            holder.drop(entry, mar(4))
            awaitState(holder) {
                it.move
                    ?.preview
                    ?.check
                    ?.changes
                    ?.size == 2
            }

            // Each title in its own cell, faint, and lifted onto the other's.
            val fives = titled("Easy 5 mi").map { it.topLeft }
            assertTrue(fives.any { it.near(five) } && fives.any { it.near(four) }, "$fives")
            val fours = titled("Easy 4 mi").map { it.topLeft }
            assertTrue(fours.any { it.near(four) } && fours.any { it.near(five) }, "$fours")
            holder.cancelMove()
            waitForIdle()
            assertTrue(titled("Easy 5 mi").none { it.topLeft.near(four) })
        }

    /** The bounds of every text reading [title], each chip's own, not the chip's. */
    private fun ComposeUiTest.titled(title: String): List<Rect> =
        onAllNodesWithText(title, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }

    /** Whether this is within a pixel of [other], as a lifted copy is placed on whole pixels. */
    private fun Offset.near(other: Offset): Boolean = (this - other).getDistance() < 1f

    private companion object {
        val OVERLAID = 960.dp
        val DOCKED = 1440.dp
        const val MAX_TABS = 400
        const val TIMEOUT_MS = 30_000L
        const val DRAG_STEP = 20f
        const val PLAN_ID = 9L

        /** Thu 4 Mar's Easy 4 mi and Fri 5 Mar's Easy 5 mi swapped, the 5 mi moved first. */
        val SWAP =
            listOf(
                MoveChange(82, 81, "Easy 5 mi", LocalDate.of(2027, 3, 5), LocalDate.of(2027, 3, 4)),
                MoveChange(81, 82, "Easy 4 mi", LocalDate.of(2027, 3, 4), LocalDate.of(2027, 3, 5)),
            )
    }
}
