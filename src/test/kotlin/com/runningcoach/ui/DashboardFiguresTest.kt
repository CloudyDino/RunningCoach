package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.ui.components.BarKind
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DashboardFiguresTest {
    private val today = LocalDate.of(2027, 3, 3)
    private val monday = LocalDate.of(2027, 3, 1)

    private fun entry(
        date: LocalDate,
        state: EntryState,
        plannedM: Double? = null,
    ) = DayEntry(
        date,
        "Workout",
        state,
        null,
        false,
        plannedM,
        null,
        CalendarEvent(date.toEpochDay(), if (state == EntryState.NOTE) "NOTE" else CalendarEvent.WORKOUT, date, "", null, null),
        null,
        null,
    )

    private fun context(
        thisWeek: List<DayEntry>,
        planId: Long? = 7,
    ) = PlanContext(planId, "Plan", thisWeek, thisWeek.filter { it.date >= today && it.state.planned }, emptyList(), emptyMap())

    @Test
    fun `a wellness tile's baseline is the mean of the 21 days before the latest value and the change reads in the field's terms`() {
        val points = (0..30L).map { today.minusDays(30 - it) to 50.0 } + (today.plusDays(1) to 60.0)
        val sleep = (0..5L).map { today.minusDays(5 - it) to 27000.0 } + (today.plusDays(1) to 26280.0)
        val tiles =
            wellnessSummaries(
                listOf(WellnessSeries("restingHR", points), WellnessSeries("sleepSecs", sleep), WellnessSeries("hrv", emptyList())),
            )

        assertEquals(listOf("Resting heart rate", "Sleep"), tiles.map { it.field.title })
        val hr = tiles[0]
        assertEquals(50.0, hr.baseline)
        assertEquals("+10 bpm", hr.changeText)
        // Resting heart rate is better lower, so a rise is not an improvement.
        assertEquals(false, hr.improving)
        assertEquals(SPARK_DAYS, hr.spark.size)
        assertEquals("−12m", tiles[1].changeText)
        assertEquals(false, tiles[1].improving)
    }

    @Test
    fun `a tile with one value has no baseline`() {
        val tile = wellnessSummaries(listOf(WellnessSeries("hrv", listOf(today to 55.0)))).single()

        assertNull(tile.baseline)
        assertNull(tile.changeText)
        assertNull(tile.improving)
    }

    @Test
    fun `the week sentence counts planned workouts only, the distance still to go from today and the missed ones`() {
        val plan =
            context(
                listOf(
                    entry(monday, EntryState.COMPLETED, 8000.0),
                    entry(monday.plusDays(1), EntryState.MISSED, 6000.0),
                    entry(today, EntryState.PLANNED, 10000.0),
                    entry(today.plusDays(2), EntryState.PLANNED, 5000.0),
                    entry(today, EntryState.NOTE),
                ),
            )
        val state = DashboardState(today = today, weeks = listOf(WeekVolume(monday, 8000.0, 2400, 1)), plan = plan)

        val progress = state.weekProgress

        assertEquals(WeekProgress(runs = 1, planned = 4, done = 1, missed = 1, toGoM = 15000.0), progress)
        assertEquals("1 of 4 planned runs done, 9.3 mi to go. 1 missed.", progress.sentence(Units.MILES))
        assertEquals("No runs yet this week.", WeekProgress(0, 0, 0, 0, 0.0).sentence(Units.MILES))
        assertEquals("2 runs so far this week.", WeekProgress(2, 0, 0, 0, 0.0).sentence(Units.MILES))
    }

    @Test
    fun `an injury or illness covering today leads the week sentence with its kind and first day (AC 39)`() {
        // AC 39 names "Mon 24 Nov"; 24 Nov is a Monday in 2025, not in 2026.
        val first = LocalDate.of(2025, 11, 24)
        val injured = CalendarSpan(70, SpanKind.INJURED, first, first.plusDays(10), "Calf strain", null)
        val sick = injured.copy(kind = SpanKind.SICK, first = first.plusDays(2))

        assertEquals(
            "Injured since Mon 24 Nov. 1 of 4 planned runs done.",
            WeekProgress(1, 4, 1, 0, 0.0, injured).sentence(Units.MILES),
        )
        assertEquals("Sick since Wed 26 Nov. No runs yet this week.", WeekProgress(0, 0, 0, 0, 0.0, sick).sentence(Units.MILES))
        val plan = context(emptyList()).copy(activeSpan = injured)
        assertEquals(injured, DashboardState(today = today, plan = plan).weekProgress.activeSpan)
    }

    @Test
    fun `today's card tells a missing plan from an unreadable one`() {
        val loaded = DashboardState(today = today)

        assertEquals(TodayView.UNAVAILABLE, loaded.copy(planUnavailable = true).todayView)
        assertEquals(TodayView.LOADING, loaded.copy(loading = true).todayView)
        assertEquals(TodayView.NOTHING, loaded.todayView)
        assertEquals(TodayView.NO_PLAN, loaded.copy(plan = context(emptyList(), planId = null)).todayView)
        assertEquals(TodayView.REST, loaded.copy(plan = context(emptyList())).todayView)
        val workout = entry(today, EntryState.PLANNED, 8000.0)
        assertEquals(TodayView.WORKOUTS, loaded.copy(plan = context(listOf(workout), planId = null)).todayView)
    }

    @Test
    fun `the volume chart ends this week with its planned target and adds only planned weeks with distance`() {
        val plan =
            context(listOf(entry(today, EntryState.PLANNED, 16093.44))).copy(
                plannedWeeks =
                    listOf(
                        monday.plusWeeks(1) to 32186.88,
                        monday.plusWeeks(2) to 0.0,
                    ),
            )
        val state =
            DashboardState(
                today = today,
                weeks = listOf(WeekVolume(monday.minusWeeks(1), 40233.6, 0, 4), WeekVolume(monday, 8046.72, 0, 1)),
                plan = plan,
            )

        val chart = state.volumeChart(Units.MILES)

        assertEquals(listOf(BarKind.PAST, BarKind.NOW, BarKind.PLANNED), chart.bars.map { it.kind })
        assertEquals(listOf("25", "5", "20"), chart.bars.map { it.label })
        assertEquals(10.0, chart.bars[1].target!!, 1e-9)
        assertEquals(1, chart.weeksAhead)
        assertEquals(monday.minusWeeks(1), chart.first)
        assertEquals(monday.plusWeeks(1).plusDays(6), chart.last)
        assertEquals(25.0 * 1609.344, state.previousWeeksAverageM!!, 1e-6)
    }
}
