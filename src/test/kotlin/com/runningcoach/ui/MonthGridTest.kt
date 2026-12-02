package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MonthGridTest {
    private val today = LocalDate.of(2026, 12, 9)

    private fun leaf(
        label: String,
        distanceM: Double? = null,
        durationSec: Int? = null,
    ) = LeafStep(label, durationSec, distanceM, distanceM?.let { DistanceUnit.MI }, PaceBand(400.0, 410.0), StepIntensity.ACTIVE)

    private val easy = PlanWorkout(1, 7, 1, "Easy", null, WorkoutDoc(listOf(leaf("easy", distanceM = 8000.0))))
    private val tempo =
        PlanWorkout(
            2,
            7,
            2,
            "Tempo",
            null,
            WorkoutDoc(listOf(leaf("warm up", 3000.0), RepeatBlock(2, listOf(leaf("T", durationSec = 900))))),
        )

    private fun event(
        id: Long,
        date: LocalDate,
        workoutId: Long?,
    ) = CalendarEvent(id, CalendarEvent.WORKOUT, date, "Event $id", 7, workoutId)

    private fun run(
        id: String,
        date: LocalDate,
        paired: Long?,
        distanceM: Double = 8100.0,
    ) = RunActivity(id, date.atTime(7, 0), "Run", distanceM, 2400, 2460, false, paired)

    @Test
    fun `the grid runs from the Monday on or before the 1st to the Sunday on or after the last day`() {
        assertEquals(LocalDate.of(2026, 11, 30) to LocalDate.of(2027, 1, 3), MonthGrid.span(YearMonth.of(2026, 12)))
        assertEquals(LocalDate.of(2027, 2, 1) to LocalDate.of(2027, 2, 28), MonthGrid.span(YearMonth.of(2027, 2)))
    }

    @Test
    fun `weeks are Monday-first rows flagged for the month and today`() {
        val weeks = MonthGrid.build(YearMonth.of(2026, 12), emptyList(), emptyList(), emptyMap(), today)

        assertEquals(5, weeks.size)
        assertTrue(
            weeks.all { w ->
                w.days.size == 7 &&
                    w.days
                        .first()
                        .date.dayOfWeek.value == 1
            },
        )
        assertEquals(
            listOf(false),
            weeks
                .first()
                .days
                .take(1)
                .map { it.inMonth },
        )
        assertEquals(listOf(today), weeks.flatMap { it.days }.filter { it.isToday }.map { it.date })
    }

    @Test
    fun `events become completed, missed and planned chips with the workout's zone and planned volume`() {
        val done = event(10, LocalDate.of(2026, 12, 1), easy.id)
        val missed = event(11, LocalDate.of(2026, 12, 2), tempo.id)
        val planned = event(12, LocalDate.of(2026, 12, 10), tempo.id)
        val weeks =
            MonthGrid.build(
                YearMonth.of(2026, 12),
                listOf(done, missed, planned),
                listOf(run("a1", done.date, done.id)),
                listOf(easy, tempo).associateBy { it.id },
                today,
            )

        val entries = weeks.flatMap { w -> w.days.flatMap { it.entries } }.associateBy { it.event?.id }
        assertEquals(EntryState.COMPLETED, entries.getValue(10).state)
        assertEquals("a1", entries.getValue(10).activity?.id)
        assertEquals(Zone.E, entries.getValue(10).zone)
        assertEquals(8000.0, entries.getValue(10).plannedDistanceM)
        assertEquals(EntryState.MISSED, entries.getValue(11).state)
        assertEquals(Zone.T, entries.getValue(11).zone)
        assertEquals(1800.0, entries.getValue(11).plannedTimeSec)
        assertEquals(EntryState.PLANNED, entries.getValue(12).state)
        val first = weeks.first()
        assertEquals(2, first.planned)
        assertEquals(1, first.done)
        assertEquals(1, first.missed)
        assertEquals(8100.0, first.doneDistanceM)
        assertEquals(11000.0, first.plannedDistanceM)
    }

    @Test
    fun `a run paired with no listed event is an unplanned chip, and an unknown workout has no zone`() {
        val unknown = event(20, LocalDate.of(2026, 12, 3), workoutId = 99)
        val entries =
            MonthGrid.entries(listOf(unknown), listOf(run("a9", LocalDate.of(2026, 12, 4), paired = 777)), emptyMap(), today)

        assertNull(entries.single { it.event?.id == 20L }.zone)
        val unplanned = entries.single { it.state == EntryState.UNPLANNED }
        assertEquals("a9", unplanned.activity?.id)
        assertEquals(LocalDate.of(2026, 12, 4), unplanned.date)
    }

    @Test
    fun `strides alone leave an easy run easy`() {
        val strides =
            PlanWorkout(
                3,
                7,
                1,
                "Easy + strides",
                null,
                WorkoutDoc(listOf(leaf("easy", 6000.0), RepeatBlock(6, listOf(leaf("strides", durationSec = 20))))),
            )
        assertEquals(Zone.E, MonthGrid.mainZone(strides))
    }
}
