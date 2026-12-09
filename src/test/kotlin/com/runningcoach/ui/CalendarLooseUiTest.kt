package com.runningcoach.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The drawer's preview of a calendar workout's move in Compose (DOMAIN "Moving and deleting calendar workouts"): its week
 * lines read in the athlete's unit, as the app provides it. Synthetic athletes only.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarLooseUiTest {
    @TempDir
    lateinit var dir: Path

    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val tuesday = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)

    @Test
    fun `T4 the preview's week lines read in kilometres or miles as the athlete's unit says`() {
        preview(Units.KILOMETRES, "Week of Mon 8 Mar: 8.0 km → 0.0 km", "Week of Mon 15 Mar: 0.0 km → 8.0 km")
        preview(Units.MILES, "Week of Mon 8 Mar: 5.0 mi → 0.0 mi", "Week of Mon 15 Mar: 0.0 mi → 5.0 mi")
    }

    @Test
    fun `RR-3 the picker's range runs a year on and carries both years`() {
        preview(Units.MILES, "Wed 3 Mar 2027 to Fri 3 Mar 2028", picker = true)
    }

    @Test
    fun `plan drag considers only plan workouts for its hover and guessed swap`() {
        val source = tuesday.toKotlinLocalDate()
        val target = tuesday.plusDays(1).toKotlinLocalDate()
        val plan = gridEntry(source, 101, plan = true)
        val partner = gridEntry(target, 102, plan = true)
        val loose = gridEntry(target, 103, plan = false)
        val from = Rect(0f, 0f, 80f, 20f)
        val to = Rect(100f, 0f, 180f, 20f)
        val drag = ChipDrag.start(plan, from, androidx.compose.ui.geometry.Offset.Zero)
        val chips = mapOf((source to 101L) to from, (target to 102L) to to, (target to 103L) to to)
        val mixed = gridWeeks(plan, partner, loose)
        assertEquals(SwapFlight(partner, to, from), hoverFlight(drag, target, mixed, chips) { true })
        assertEquals(listOf(102L, 101L), guessedMove(mixed, source, 101, target) { true }.map { it.receivingWorkoutId })

        val looseOnly = gridWeeks(plan, loose)
        assertEquals(null, hoverFlight(drag, target, looseOnly, chips) { true })
        assertEquals(listOf(MoveChange(101, 101, plan.title, source, target)), guessedMove(looseOnly, source, 101, target) { true })
    }

    @Test
    fun `loose drag does not guess a swap on a day holding multiple workouts`() {
        val source = tuesday.toKotlinLocalDate()
        val target = tuesday.plusDays(1).toKotlinLocalDate()
        val loose = gridEntry(source, 101, plan = false)
        val other = gridEntry(target, 102, plan = false)
        val plan = gridEntry(target, 103, plan = true)
        assertEquals(
            listOf(MoveChange(101, 101, loose.title, source, target)),
            guessedMove(gridWeeks(loose, other, plan), source, 101, target) { true },
        )
    }

    private fun gridEntry(
        date: kotlinx.datetime.LocalDate,
        id: Long,
        plan: Boolean,
    ): DayEntry {
        val title = "Workout $id"
        val event = CalendarEvent(id, CalendarEvent.WORKOUT, date, title, null, null, type = "Run")
        val workout = if (plan) PlanWorkout(id, 1, 0, title, null, null) else null
        return DayEntry(date, title, EntryState.PLANNED, null, false, null, null, event, workout, null)
    }

    private fun gridWeeks(vararg entries: DayEntry): List<CalendarWeek> =
        listOf(CalendarWeek(entries.first().date, entries.map { CalendarDay(it.date, true, false, listOf(it)) }, 0.0, 0.0, 0, 0, 0))

    @Test
    fun `loose move previews at its destination and cancel restores the chip`() =
        onLooseCalendar { holder ->
            val original = titled("Easy Run").minBy { it.left }
            val target = dayNumber("10")
            val next = dayNumber("11")
            holder.select(looseEntry(holder))
            awaitState(holder) { it.loose?.status != null }
            holder.chooseLooseDate(tuesday.plusDays(1).toKotlinLocalDate())
            awaitState(holder) { it.loose?.preview != null }
            assertTrue(titled("Easy Run").any { it.left > original.right && it.right < next.left && it.top > target.bottom })
            assertEquals(1, faint("Easy Run"))
            holder.cancelLoose()
            waitForIdle()
            assertTrue(titled("Easy Run").none { it.left > original.right && it.right < next.left })
            assertEquals(0, faint("Easy Run"))
        }

    @Test
    fun `loose swap previews both chips in exchanged positions and cancel restores them`() =
        onLooseCalendar(swap = true) { holder ->
            val easy = titled("Easy Run").minBy { it.left }
            val tempo = titled("Tempo").minBy { it.left }
            holder.select(looseEntry(holder))
            awaitState(holder) { it.loose?.status != null }
            holder.chooseLooseDate(tuesday.plusDays(2).toKotlinLocalDate())
            awaitState(holder) { it.loose?.preview != null }
            assertTrue(titled("Easy Run").any { (it.topLeft - tempo.topLeft).getDistance() < 2f })
            assertTrue(titled("Tempo").any { (it.topLeft - easy.topLeft).getDistance() < 2f })
            assertEquals(1, faint("Easy Run"))
            assertEquals(1, faint("Tempo"))
            holder.cancelLoose()
            waitForIdle()
            assertEquals(0, faint("Easy Run"))
            assertEquals(0, faint("Tempo"))
            assertTrue(titled("Easy Run").none { (it.topLeft - tempo.topLeft).getDistance() < 2f })
            assertTrue(titled("Tempo").none { (it.topLeft - easy.topLeft).getDistance() < 2f })
        }

    private fun onLooseCalendar(
        swap: Boolean = false,
        test: ComposeUiTest.(CalendarHolder) -> Unit,
    ) {
        val server = FakeIntervalsServer()
        val calendar = LooseCalendar(server, OWNER, today)
        if (swap) calendar.events += LooseCalendar.Event(8802, tuesday.plusDays(2), "Tempo", null)
        val store = PreferencesStore(Files.createTempDirectory(dir, "loose-ui").resolve("preferences.json"))
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to calendar.settings)) }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, calendarWorkoutEdits = true)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    holder.state.first { s ->
                        s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } }
                    }
                }
            }
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides WIDTH.dp) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
                    }
                }
                waitForIdle()
                test(holder)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private fun looseEntry(holder: CalendarHolder): DayEntry =
        holder.state.value.weeks
            .flatMap { it.days }
            .flatMap { it.entries }
            .single { it.event?.id == LooseCalendar.EVENT_ID }

    private fun ComposeUiTest.awaitState(
        holder: CalendarHolder,
        done: (CalendarState) -> Boolean,
    ) {
        runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first(done) } }
        waitForIdle()
    }

    private fun ComposeUiTest.dayNumber(day: String): Rect =
        onAllNodesWithText(day).fetchSemanticsNodes().map { it.boundsInRoot }.minBy { it.top }

    private fun ComposeUiTest.titled(title: String): List<Rect> =
        onAllNodesWithText(title, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }

    private fun ComposeUiTest.faint(title: String): Int =
        onAllNodes(hasText(title) and SemanticsMatcher.expectValue(ChipAlpha, MOVING_ALPHA)).fetchSemanticsNodes().size

    /** The docked drawer in [units] showing the 8 km loose run's move a week on, or with [picker] its date picker, with each of [lines]. */
    private fun preview(
        units: Units,
        vararg lines: String,
        picker: Boolean = false,
    ) {
        val server = FakeIntervalsServer()
        val calendar = LooseCalendar(server, OWNER, today)
        calendar.event.distanceM = 8000.0
        val store = PreferencesStore(Files.createTempDirectory(dir, units.name).resolve("preferences.json"))
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to calendar.settings)) }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, calendarWorkoutEdits = true)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } }
                    holder.select(
                        holder.state.value.weeks
                            .flatMap { w -> w.days.flatMap { it.entries } }
                            .single { it.event?.id == LooseCalendar.EVENT_ID },
                    )
                    holder.state.first { it.loose?.status != null }
                    if (picker) holder.openLoosePicker() else holder.chooseLooseDate(tuesday.plusWeeks(1).toKotlinLocalDate())?.join()
                }
            }
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides WIDTH.dp, LocalUnits provides units) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
                    }
                }
                waitForIdle()
                lines.forEach { onNodeWithText(it).assertExists(it) }
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private companion object {
        const val OWNER = "i10"
        const val WIDTH = 1440
        const val TIMEOUT_MS = 10_000L
    }
}
