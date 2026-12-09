package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.onNodeWithContentDescription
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
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.LoosePreview
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DeleteCheckResult
import com.runningcoach.domain.LooseEditCheck
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheckResult
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.theme.Motion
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
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

    private fun mar(day: Int) = LocalDate(2027, 3, day)

    @Test
    fun `the preview's lines name each session's dates, each week's volume and each accepted deviation`() {
        assertEquals(
            "Easy 5 mi: Thu 10 Dec → Sat 12 Dec",
            moveLine(
                MoveChange(
                    1,
                    1,
                    "Easy 5 mi",
                    LocalDate(2026, 12, 10),
                    LocalDate(2026, 12, 12),
                ),
            ),
        )
        val week =
            MoveWeekVolume(
                LocalDate(2026, 12, 7),
                28 * MoveCalendar.METERS_PER_MILE,
                32 * MoveCalendar.METERS_PER_MILE,
            )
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
    fun `a move shows on its new dates while checked, previewed or saving, and once saved until the grid is read again`() {
        val before = weeksOf(chipOn(mar(4), 81, "Easy 4 mi"), chipOn(mar(5), 82, "Easy 5 mi"))
        val move = MoveState(PLAN_ID, 82, mar(5), mar(3), mar(31))
        val movable = { _: DayEntry -> true }

        assertEquals(SWAP, shownMove(move.copy(preview = previewOf(SWAP)), before, movable))
        assertEquals(SWAP, shownMove(move.copy(preview = previewOf(SWAP), saving = true), before, movable))
        assertEquals(SWAP, shownMove(move.copy(landing = SWAP), before, movable), "saved, the grid not read again yet")
        // A move of one session shows as a swap does (user feedback 2026-12-05).
        assertEquals(MOVE_ONE, shownMove(move.copy(preview = previewOf(MOVE_ONE)), before, movable))
        assertEquals(MOVE_ONE, shownMove(move.copy(landing = MOVE_ONE), before, movable))
        // While a date is checked: a swap with the day's one workout that may move, else the session alone.
        assertEquals(SWAP, shownMove(move.copy(checking = true, to = mar(4)), before, movable))
        assertEquals(MOVE_ONE, shownMove(move.copy(checking = true, to = mar(6)), before, movable))
        assertEquals(
            listOf(SWAP.first().copy(receivingWorkoutId = 82)),
            shownMove(move.copy(checking = true, to = mar(4)), before) { it.workout?.id != 81L },
        )
        // Cancelled, read again, or ended by a month change or an exception.
        assertEquals(emptyList(), shownMove(move.copy(preview = previewOf(SWAP), overlaid = false), before, movable))
        assertEquals(emptyList(), shownMove(move.copy(landing = SWAP, overlaid = false), before, movable))
        assertEquals(emptyList(), shownMove(move, before, movable))
        assertEquals(emptyList(), shownMove(null, before, movable))
    }

    @Test
    fun `a loose swap shows one flight per workout and stops once both workouts land`() {
        val first = looseChipOn(mar(4), 91, "Loose A")
        val second = looseChipOn(mar(5), 92, "Loose B")
        val firstEvent = checkNotNull(first.event)
        val secondEvent = checkNotNull(second.event)
        val raw =
            listOf(
                MoveChange(91, 91, first.title, mar(4), mar(5)),
                MoveChange(92, 92, second.title, mar(5), mar(4)),
            )
        val expected =
            listOf(
                raw[0].copy(receivingWorkoutId = 92),
                raw[1].copy(receivingWorkoutId = 91),
            )
        val preview =
            LoosePreview(
                "runner",
                1,
                firstEvent.id,
                first.title,
                first.date,
                mar(5),
                LooseEditCheck(emptyList(), null, raw),
                emptyList(),
                "snapshot",
            )
        val loose = LooseState(firstEvent.id, first.title, first.date, mar(1), mar(31), preview = preview)
        val before = weeksOf(first, second)
        val firstBounds = Rect(0f, 0f, 80f, 24f)
        val secondBounds = Rect(100f, 0f, 180f, 24f)
        val shown = shownLooseMove(loose, before) { true }

        assertEquals(expected, shown)
        assertEquals(
            listOf(
                SwapFlight(first, firstBounds, secondBounds),
                SwapFlight(second, secondBounds, firstBounds),
            ),
            swapFlights(
                shown,
                before,
                mapOf((mar(4) to 91L) to firstBounds, (mar(5) to 92L) to secondBounds),
            ),
        )

        val landed =
            weeksOf(
                first.copy(date = mar(5), event = firstEvent.copy(date = mar(5))),
                second.copy(date = mar(4), event = secondEvent.copy(date = mar(4))),
            )
        assertEquals(emptyList(), shownLooseMove(loose.copy(preview = null, landing = expected), landed) { true })
    }

    @Test
    fun `a moved session's chip flies below the new day's own, and none while that place is not laid out`() {
        val five = chipOn(mar(5), 82, "Easy 5 mi")
        val fiveAt = Rect(100f, 40f, 190f, 60f)
        val slot = Offset(200f, 64f)

        assertEquals(
            listOf(SwapFlight(five, fiveAt, Rect(slot, fiveAt.size))),
            swapFlights(MOVE_ONE, weeksOf(five), mapOf((mar(5) to 82L) to fiveAt), mapOf(mar(6) to slot)),
        )
        assertEquals(emptyList(), swapFlights(MOVE_ONE, weeksOf(five), mapOf((mar(5) to 82L) to fiveAt)))
    }

    @Test
    fun `a drag over a day holding a workout that may move flies it to the dragged chip's place, and over any other day none`() {
        val four = chipOn(mar(4), 81, "Easy 4 mi")
        val five = chipOn(mar(5), 82, "Easy 5 mi")
        val fourAt = Rect(0f, 40f, 90f, 60f)
        val fiveAt = Rect(100f, 40f, 190f, 60f)
        val chips = mapOf((mar(4) to 81L) to fourAt, (mar(5) to 82L) to fiveAt)
        val weeks = weeksOf(four, five)
        val drag = ChipDrag.start(five, fiveAt, Offset(10f, 5f)).movedBy(Offset(-100f, 0f))
        val movable = { _: DayEntry -> true }

        val flight = assertNotNull(hoverFlight(drag, mar(4), weeks, chips, movable))
        assertEquals(SwapFlight(four, fourAt, fiveAt), flight)
        assertEquals(SwapFlight(four, fourAt, fourAt), flight.home())
        assertNull(hoverFlight(drag, mar(5), weeks, chips, movable), "its own day")
        assertNull(hoverFlight(drag, mar(6), weeks, chips, movable), "a day with no workout")
        assertNull(hoverFlight(drag, null, weeks, chips, movable), "outside the grid")
        assertNull(hoverFlight(drag, mar(4), weeks, chips) { it != four }, "a workout that may not move")
        assertNull(hoverFlight(drag, mar(4), weeks, chips - (mar(4) to 81L), movable), "not laid out")
        val strides = chipOn(mar(4), 86, "Strides")
        val crowded =
            weeks.map { w -> w.copy(days = w.days.map { d -> if (d.date == mar(4)) d.copy(entries = d.entries + strides) else d }) }
        assertNull(hoverFlight(drag, mar(4), crowded, chips, movable), "a day holding two workouts, which the check blocks")
    }

    @Test
    fun `a plan workout never chooses a loose workout as its swap partner`() {
        val plan = chipOn(mar(4), 81, "Easy 4 mi")
        val loose = looseChipOn(mar(5), 92, "Loose workout")

        assertNull(swapPartner(weeksOf(plan, loose), loose.date, plan) { true })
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

    /** A loose calendar workout [workoutId] on [date], titled [title]. */
    private fun looseChipOn(
        date: LocalDate,
        workoutId: Long,
        title: String,
    ) = DayEntry(
        date,
        title,
        EntryState.PLANNED,
        null,
        false,
        null,
        null,
        CalendarEvent(workoutId, CalendarEvent.WORKOUT, date, title, null, null, type = "Run"),
        null,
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

    @Test
    fun `web calendar shows safety notes and does not retain a previous receipt`() {
        val calendar = MoveCalendar(dir)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val actions =
                object : WebCalendarActions, CalendarEditActions by holder, LooseCalendarActions by holder {
                    override val state get() = holder.state
                    override val editStatus = MutableStateFlow(WebCalendarEditStatus())
                    override val changes = MutableStateFlow(0)

                    override fun draggable(
                        entry: DayEntry,
                        calendar: CalendarState,
                    ) = false

                    override fun drop(
                        entry: DayEntry,
                        date: kotlinx.datetime.LocalDate?,
                        calendar: CalendarState,
                    ) = Unit

                    override fun select(
                        entry: DayEntry?,
                        calendar: CalendarState,
                    ) = Unit

                    override fun calendarLoaded(calendar: CalendarState) = Unit

                    override fun startHistory() = null

                    override fun chooseMethod(method: com.runningcoach.domain.MethodId) = Unit
                }
            val entry = chipOn(mar(5), 82, "Easy 5 mi")
            val state = CalendarState(month = YearMonth(2027, 3), weeks = weeksOf(entry))
            val move = MoveState(PLAN_ID, 82, mar(5), mar(1), mar(31), status = MoveEntryStatus.Enabled)
            var editState by mutableStateOf(state)
            var editStatus by mutableStateOf(WebCalendarEditStatus(needsHistory = true))
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides DOCKED) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            ReadOnlyCalendar(
                                state,
                                "Runner",
                                CalendarSelection.Entry(entry),
                                {},
                                {},
                                {},
                                CalendarRecoveryState(),
                                {},
                                {},
                                actions,
                                editState,
                                editStatus,
                                false,
                                { it },
                                webTimeOff(session, scope),
                                {},
                                {},
                            )
                        }
                    }
                }
                onNodeWithText(
                    "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
                ).assertExists()
                runOnIdle { editStatus = WebCalendarEditStatus(needsMethod = true, external = true) }
                onNodeWithText(methodQuestion(null)).assertExists()
                onNodeWithText(com.runningcoach.domain.MethodId.DANIELS.displayName).assertExists()
                onNodeWithText(
                    "This plan's details aren't in intervals.icu yet, so it's checked as an outside plan. A new plan, revision or realign in the desktop app can enable full checks.",
                ).assertExists()
                onNodeWithText(DESKTOP_SETTINGS_UNKNOWN).assertExists()
                runOnIdle {
                    editStatus = WebCalendarEditStatus()
                    editState = state.copy(move = move.copy(verified = true))
                }
                onNodeWithText(MOVED_AND_VERIFIED).assertExists()
                runOnIdle {
                    editState = state.copy(move = move.copy(preview = previewOf(MOVE_ONE)))
                    editStatus = WebCalendarEditStatus(external = true)
                }
                onNodeWithText(MOVED_AND_VERIFIED).assertDoesNotExist()
                onNodeWithText("Away periods set only in the desktop app aren't known here. Add them in intervals.icu.").assertExists()
                onNodeWithText(DESKTOP_SETTINGS_UNKNOWN).assertExists()
                onNodeWithText(
                    "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
                ).assertExists()
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun `web calendar drawer shows a workout's steps as the desktop drawer does`() {
        val calendar = MoveCalendar(dir)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val actions =
                object : WebCalendarActions, CalendarEditActions by holder, LooseCalendarActions by holder {
                    override val state get() = holder.state
                    override val editStatus = MutableStateFlow(WebCalendarEditStatus())
                    override val changes = MutableStateFlow(0)

                    override fun draggable(
                        entry: DayEntry,
                        calendar: CalendarState,
                    ) = false

                    override fun drop(
                        entry: DayEntry,
                        date: kotlinx.datetime.LocalDate?,
                        calendar: CalendarState,
                    ) = Unit

                    override fun select(
                        entry: DayEntry?,
                        calendar: CalendarState,
                    ) = Unit

                    override fun calendarLoaded(calendar: CalendarState) = Unit

                    override fun startHistory() = null

                    override fun chooseMethod(method: com.runningcoach.domain.MethodId) = Unit
                }
            val step = { label: String, miles: Double ->
                com.runningcoach.domain.LeafStep(
                    label,
                    null,
                    miles * com.runningcoach.domain.METERS_PER_MILE,
                    com.runningcoach.domain.DistanceUnit.MI,
                    com.runningcoach.domain.PaceBand(530.0, 580.0),
                    com.runningcoach.domain.StepIntensity.ACTIVE,
                )
            }
            val doc = com.runningcoach.domain.WorkoutDoc(listOf(step("warm up", 2.0), step("easy", 3.0)))
            val planned = chipOn(mar(5), 82, "Easy 5 mi").let { it.copy(workout = it.workout?.copy(description = "- 5mi Pace", doc = doc)) }
            // A workout event no plan workout is known for still shows the steps intervals.icu parsed from its text.
            val event =
                com.runningcoach.domain.CalendarEvent(
                    id = 700,
                    category = com.runningcoach.domain.CalendarEvent.WORKOUT,
                    date = mar(6),
                    name = "Unlinked easy",
                    planFolderId = null,
                    planWorkoutId = null,
                    description = "- 3mi easy",
                    doc = com.runningcoach.domain.WorkoutDoc(listOf(step("loose easy", 3.0))),
                )
            val loose = chipOn(mar(6), 0, "Unlinked easy").copy(workout = null, event = event)
            val state = CalendarState(month = YearMonth(2027, 3), weeks = weeksOf(planned, loose))
            var selected by mutableStateOf(planned)
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides DOCKED) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            ReadOnlyCalendar(
                                state,
                                "Runner",
                                CalendarSelection.Entry(selected),
                                {},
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
                                webTimeOff(session, scope),
                                {},
                                {},
                            )
                        }
                    }
                }
                onNodeWithText("FRI 5 MAR · WORKOUT").assertExists()
                onNodeWithText("Planned").assertExists()
                onNodeWithText("2 mi warm up").assertExists()
                onNodeWithText("3 mi easy").assertExists()
                onNodeWithText("Show workout text").assertExists()
                onNodeWithText("- 5mi Pace").assertDoesNotExist()
                runOnIdle { selected = loose }
                onNodeWithText("3 mi loose easy").assertExists()
                onNodeWithText("- 3mi easy").assertDoesNotExist()
            }
            // Docked with nothing chosen, today's workout shows until the drawer is closed, as on the desktop (CA-12).
            val months = mutableListOf<YearMonth>()
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides DOCKED) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            ReadOnlyCalendar(
                                state.copy(
                                    today = mar(5),
                                    weeks = state.weeks.map { w -> w.copy(days = w.days.map { it.copy(isToday = it.date == mar(5)) }) },
                                ),
                                "Runner",
                                null,
                                {},
                                { months += it },
                                {},
                                CalendarRecoveryState(),
                                {},
                                {},
                                actions,
                                state,
                                WebCalendarEditStatus(),
                                false,
                                { it },
                                webTimeOff(session, scope),
                                {},
                                {},
                            )
                        }
                    }
                }
                onNodeWithText("2 mi warm up").assertExists()
                onNodeWithContentDescription("Close").performClick()
                onNodeWithText("Select a workout to see its steps and how it went.").assertExists()
                onNodeWithText("2 mi warm up").assertDoesNotExist()
                // Today on the month already shown reads nothing again.
                onNodeWithText("Today").performClick()
                runOnIdle { assertTrue(months.isEmpty()) }
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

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
            val holder = testCalendarHolder(session, scope)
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
            val holder = testCalendarHolder(session, scope)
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
    fun `availability COR-4 while a deletion is sent, the plan picker and the athlete switcher are disabled and say Deleting`() {
        val calendar = MoveCalendar(dir)
        val session = calendar.session(MoveCalendar.COACHED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val connect = ConnectHolder(session.services, scope)
            val summaries = AthleteSummariesHolder(session, scope, MutableStateFlow(emptyMap()))
            runBlocking {
                holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } }
                holder.select(
                    holder.state.value.weeks
                        .flatMap { w -> w.days.flatMap { it.entries } }
                        .single { it.workout?.id == 81L },
                )
                holder.state.first { it.delete?.status == MoveEntryStatus.Enabled }
                holder.openDeleteCheck()!!.join()
            }
            val gate = CompletableDeferred<Unit>()
            calendar.eventRemovalGate = gate
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides OVERLAID) {
                        RunningCoachTheme(ThemeMode.DARK) {
                            Row {
                                val hint =
                                    holder.state
                                        .collectAsState()
                                        .value.lockHint
                                Box(Modifier.width(280.dp)) {
                                    AthleteSwitcher(
                                        session,
                                        connect,
                                        summaries,
                                        {},
                                        rail = false,
                                        locked = hint != null,
                                        lockedHint = hint ?: CalendarHolder.SAVING_MOVE,
                                    )
                                }
                                CalendarScreen(holder)
                            }
                        }
                    }
                }
                waitForIdle()
                onNode(hasText("Plan", substring = true) and hasClickAction()).assertIsEnabled()

                val confirm = holder.confirmDelete()!!
                runBlocking { withTimeout(TIMEOUT_MS) { calendar.eventRemovalReached.await() } }
                awaitState(holder) { it.deleting }

                assertEquals(2, onAllNodesWithText("Deleting…").fetchSemanticsNodes().size)
                onNode(hasText("Plan", substring = true) and hasClickAction()).assertIsNotEnabled()
                onNode(hasText(OWNER, substring = true) and hasClickAction()).assertIsNotEnabled()

                gate.complete(Unit)
                runBlocking { withTimeout(TIMEOUT_MS) { confirm.join() } }
                awaitState(holder) { !it.deleting }
                assertEquals(0, onAllNodesWithText("Deleting…").fetchSemanticsNodes().size)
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
    fun `availability AC 78, 86, 88 and 91 Delete workout shows beside Move to, not while a move is open, and opens the check`() =
        onCalendar(DOCKED) { holder, calendar ->
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            awaitState(holder) { it.delete?.status == MoveEntryStatus.Enabled && it.move?.status == MoveEntryStatus.Enabled }
            onNodeWithText(DELETE_WORKOUT).assertIsEnabled()

            onNodeWithText(MOVE_TO).performClick()
            awaitState(holder) { it.move?.picking == true }
            onNodeWithText(DELETE_WORKOUT).assertDoesNotExist()
            holder.cancelMove()
            waitForIdle()

            onNodeWithText(DELETE_WORKOUT).performClick()
            awaitState(holder) { it.delete?.preview != null }
            onNodeWithText("Easy 4 mi, Thu 4 Mar").assertExists()
            onNodeWithText(DELETE_EFFECT).assertExists()
            onNodeWithText(MOVE_TO).assertDoesNotExist()
            onNodeWithText("Delete").assertIsEnabled()
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `availability AC 88 to 91 a check with no finding shows the week's volume before and after and No rule problems`() =
        onCalendar(DOCKED) { holder, _ ->
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            awaitState(holder) { it.delete?.status == MoveEntryStatus.Enabled }
            onNodeWithText("Delete workout").performClick()
            awaitState(holder) { it.delete?.preview != null }

            onNodeWithText("Easy 4 mi, Thu 4 Mar").assertExists()
            onNodeWithText("Deletes it from your calendar and the plan. Can't be undone.").assertExists()
            onNodeWithText("Week of Mon 1 Mar: 22.0 mi → 18.0 mi").assertExists()
            onNodeWithText("No rule problems.").assertExists()
            onNodeWithText("Delete").assertIsEnabled()
            onNodeWithText("Cancel").assertIsEnabled()
        }

    @Test
    fun `availability AC 88 to 91 a check shows each finding's tag and line, Delete enabled, and no No rule problems`() {
        val calendar = MoveCalendar(dir)
        val session = calendar.session()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val finding =
                MoveViolation(
                    "Long run within its share of each week",
                    "In the week of Mon 1 Mar 2027: the 8 mi long run is 47% of the week's 17 mi.",
                    mar(1),
                    setOf(83),
                    mapOf(83L to mar(7)),
                    "Long run over its share of the week",
                )
            val check =
                DeleteCheckResult(
                    emptyList(),
                    MoveWeekVolume(mar(1), 35405.568, 27358.848),
                    listOf(finding),
                    VolumeUnit.DISTANCE_M,
                )
            val preview = DeletePreview(MoveCalendar.PLAN, OWNER, 0, 82, "Easy 5 mi", mar(5), 582, check, "synthetic")
            runComposeUiTest {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Column { DeleteSection(DeleteState(MoveCalendar.PLAN, 82, "Easy 5 mi", mar(5), preview = preview), holder) }
                    }
                }
                waitForIdle()

                onNodeWithText("Easy 5 mi, Fri 5 Mar").assertExists()
                onNodeWithText("Week of Mon 1 Mar: 22.0 mi → 17.0 mi").assertExists()
                onNodeWithText("Long run over its share of the week").assertExists()
                onNodeWithText("In the week of Mon 1 Mar 2027: the 8 mi long run is 47% of the week's 17 mi.").assertExists()
                onNodeWithText("No rule problems.").assertDoesNotExist()
                onNodeWithText("Delete").assertIsEnabled()
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun `availability AC 86 while a move is saving no Delete workout shows`() =
        onCalendar(DOCKED) { holder, calendar ->
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            awaitState(holder) { it.delete?.status == MoveEntryStatus.Enabled && it.move?.status == MoveEntryStatus.Enabled }
            onNodeWithText("Delete workout").assertIsEnabled()
            runBlocking { holder.chooseMoveDate(mar(6))!!.join() }
            awaitState(holder) { it.move?.preview != null }
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate

            val save = holder.saveMove()!!
            runBlocking { withTimeout(TIMEOUT_MS) { calendar.putReached.await() } }
            awaitState(holder) { it.savingMove }

            onNodeWithText("Delete workout").assertDoesNotExist()
            assertNull(holder.openDeleteCheck())
            gate.complete(Unit)
            runBlocking { withTimeout(TIMEOUT_MS) { save.join() } }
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
    fun `AC 22 a swap's two chips fly to each other's places, the originals faint, and are gone once it is cancelled`() =
        onCalendar(DOCKED) { holder, _ ->
            val five = titled("Easy 5 mi").single().topLeft
            // Thu 4 Mar's, on the first row; Mon 8 Mar's is on the next.
            val four = titled("Easy 4 mi").minBy { it.top }.topLeft
            val entry = entryOf(holder, 82)

            // TEST-1: the clock runs by hand, so a frame in flight can be read.
            mainClock.autoAdvance = false
            holder.drop(entry, mar(4))
            waitForIdle()
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(Motion.SWAP_MS / 2L)

            // On the grid's first row, not the drawer's title.
            val flying = titled("Easy 5 mi").map { it.topLeft }.single { abs(it.y - five.y) < 1f && !it.near(five) }
            assertTrue(flying.x > four.x + 1f && flying.x < five.x - 1f, "in flight between $four and $five: $flying")
            assertEquals(1, faint("Easy 5 mi"), "the original stays in its cell, faint")
            assertEquals(1, faint("Easy 4 mi"))

            mainClock.autoAdvance = true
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
            assertEquals(0, faint("Easy 5 mi"))
        }

    @Test
    fun `B3 a chip dragged over a day holding another workout flies that one to its place at once, and home once it leaves`() =
        onCalendar(DOCKED) { holder, _ ->
            val five = titled("Easy 5 mi").single()
            val four = titled("Easy 4 mi").minBy { it.top }
            val thursday = dayNumber("4").center
            val saturday = dayNumber("6").center
            onNodeWithText("Easy 5 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
                moveTo(thursday - five.topLeft)
            }
            waitForIdle()

            assertTrue(titled("Easy 4 mi").any { it.topLeft.near(five.topLeft) }, "flown to the dragged chip's place during the drag")
            assertEquals(1, faint("Easy 4 mi"))
            assertNull(
                holder.state.value.move
                    ?.preview,
                "nothing is checked before the drop",
            )

            onRoot().performMouseInput { moveTo(saturday) }
            waitForIdle()

            assertTrue(titled("Easy 4 mi").none { it.topLeft.near(five.topLeft) }, "home again")
            assertTrue(titled("Easy 4 mi").any { it.topLeft.near(four.topLeft) })
            assertEquals(0, faint("Easy 4 mi"), "shown in full once home")
            onRoot().performMouseInput { release() }
            awaitState(holder) { it.move?.preview != null }
            assertEquals(
                listOf(82L to mar(6)),
                holder.state.value.move!!
                    .preview!!
                    .check.changes
                    .map { it.workoutId to it.to },
            )
        }

    @Test
    fun `B4 a move of one session shows the chip on its new day while previewed, the original faint, until cancelled`() =
        onCalendar(DOCKED) { holder, _ ->
            val five = titled("Easy 5 mi").single()
            val saturday = dayNumber("6")
            val sunday = dayNumber("7")

            holder.select(entryOf(holder, 82))
            awaitState(holder) { it.move?.workoutId == 82L && it.move?.status != null }
            holder.chooseMoveDate(mar(6))
            awaitState(holder) { it.move?.preview != null }

            // Between Friday's chip and Sunday's column, not the drawer's title.
            val moved = titled("Easy 5 mi").single { it.left > five.right && it.right < sunday.left }
            assertTrue(moved.top > saturday.bottom, "below the day's number: $moved")
            assertEquals(1, faint("Easy 5 mi"), "the original stays faint in its own cell")

            holder.cancelMove()
            waitForIdle()
            assertTrue(titled("Easy 5 mi").none { it.left > five.right && it.right < sunday.left }, "gone once cancelled")
            assertEquals(0, faint("Easy 5 mi"))
        }

    @Test
    fun `COR-4 a drag ends, its lifted copy gone, when the grid is rebuilt or the month changes under it`() =
        onCalendar(DOCKED) { holder, calendar ->
            val five = titled("Easy 5 mi").single()
            onNodeWithText("Easy 5 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
            }
            waitForIdle()
            assertEquals(2, titled("Easy 5 mi").size, "the chip and its lifted copy")

            // Another client renames Sunday's long run: the grid read again differs.
            calendar.events.single { it.workoutId == 83L }.name = "Long Run 9 mi"
            runBlocking { holder.refresh().join() }
            awaitState(holder) { s -> s.weeks.any { w -> w.days.any { d -> d.entries.any { it.title == "Long Run 9 mi" } } } }

            assertEquals(listOf(five), titled("Easy 5 mi"), "the copy is gone; the chip stays")
            onRoot().performMouseInput { moveBy(Offset(DRAG_STEP, 0f)) }
            waitForIdle()
            assertEquals(listOf(five), titled("Easy 5 mi"), "the drag goes on with no copy")
            onRoot().performMouseInput { release() }
            waitForIdle()
            assertNull(
                holder.state.value.move
                    ?.preview,
            )

            onNodeWithText("Easy 5 mi").performMouseInput {
                moveTo(center)
                press()
                moveBy(Offset(DRAG_STEP, DRAG_STEP))
            }
            waitForIdle()
            assertEquals(2, titled("Easy 5 mi").size)
            runBlocking { holder.stepMonth(1).join() }
            awaitState(holder) { s -> s.weeks.none { w -> w.days.any { d -> d.entries.any { it.title == "Easy 5 mi" } } } }
            assertEquals(emptyList(), titled("Easy 5 mi"), "no copy over another month")
            onRoot().performMouseInput { release() }
            waitForIdle()
            assertNull(
                holder.state.value.move
                    ?.preview,
            )
        }

    /** The bounds of March's day number [day] on the grid, the first of those reading it. */
    private fun ComposeUiTest.dayNumber(day: String): Rect =
        onAllNodesWithText(day).fetchSemanticsNodes().map { it.boundsInRoot }.minBy { it.top }

    /** The chip of workout [workoutId] on [holder]'s grid. */
    private fun entryOf(
        holder: CalendarHolder,
        workoutId: Long,
    ): DayEntry =
        holder.state.value.weeks
            .flatMap { w -> w.days.flatMap { it.entries } }
            .single { it.workout?.id == workoutId }

    /** How many chips reading [title] show faint in their cells, a lifted copy of each away. */
    private fun ComposeUiTest.faint(title: String): Int =
        onAllNodes(hasText(title) and SemanticsMatcher.expectValue(ChipAlpha, MOVING_ALPHA)).fetchSemanticsNodes().size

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

        /** Fri 5 Mar's Easy 5 mi moved alone to Sat 6 Mar. */
        val MOVE_ONE =
            listOf(
                MoveChange(82, 82, "Easy 5 mi", LocalDate(2027, 3, 5), LocalDate(2027, 3, 6)),
            )

        /** Thu 4 Mar's Easy 4 mi and Fri 5 Mar's Easy 5 mi swapped, the 5 mi moved first. */
        val SWAP =
            listOf(
                MoveChange(82, 81, "Easy 5 mi", LocalDate(2027, 3, 5), LocalDate(2027, 3, 4)),
                MoveChange(81, 82, "Easy 4 mi", LocalDate(2027, 3, 4), LocalDate(2027, 3, 5)),
            )
    }

    private fun webTimeOff(
        session: com.runningcoach.app.AthleteSession,
        scope: CoroutineScope,
    ): WebTimeOff {
        val timeOff = testDesktopTimeOffSession(session)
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
        return WebTimeOff(TimeOffHolder(timeOff, scope), CalendarSpans(timeOff, scope) {}, none, none)
    }
}
