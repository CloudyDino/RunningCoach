package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

    @ParameterizedTest
    @CsvSource(
        "2026-12, 2026-11-30, 2027-01-03, 5",
        // Monday the 1st and 28 days: exactly four rows.
        "2027-02, 2027-02-01, 2027-02-28, 4",
        // A leap February starting on a Tuesday.
        "2028-02, 2028-01-31, 2028-03-05, 5",
        // Saturday the 1st and 31 days: six rows.
        "2026-08, 2026-07-27, 2026-09-06, 6",
    )
    fun `the grid runs from the Monday on or before the 1st to the Sunday on or after the last day`(
        month: String,
        first: String,
        last: String,
        rows: Int,
    ) {
        val ym = YearMonth.parse(month)
        assertEquals(LocalDate.parse(first) to LocalDate.parse(last), MonthGrid.span(ym))
        val weeks = MonthGrid.build(ym, emptyList(), emptyList(), emptyMap(), today)
        assertEquals(rows, weeks.size)
        assertEquals((1..ym.lengthOfMonth()).map(ym::atDay), weeks.flatMap { it.days }.filter { it.inMonth }.map { it.date })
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
        val days = weeks.flatMap { it.days }
        assertEquals((1..31).map { LocalDate.of(2026, 12, it) }, days.filter { it.inMonth }.map { it.date })
        assertEquals(
            listOf(LocalDate.of(2026, 11, 30)) + (1..3).map { LocalDate.of(2027, 1, it) },
            days.filterNot { it.inMonth }.map { it.date },
        )
        assertEquals(listOf(today), days.filter { it.isToday }.map { it.date })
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
        // An easy run that states only a distance has no planned time.
        assertNull(entries.getValue(10).plannedTimeSec)
        assertEquals(EntryState.MISSED, entries.getValue(11).state)
        assertEquals(Zone.T, entries.getValue(11).zone)
        // The domain's volume estimate: stated amounts plus the other kind converted at the band midpoint (405 s/mi).
        assertEquals(TEMPO_TIME_SEC, assertNotNull(entries.getValue(11).plannedTimeSec), 0.01)
        assertEquals(TEMPO_DISTANCE_M, assertNotNull(entries.getValue(11).plannedDistanceM), 0.01)
        assertEquals(EntryState.PLANNED, entries.getValue(12).state)
        val first = weeks.first()
        assertEquals(2, first.planned)
        assertEquals(1, first.done)
        assertEquals(1, first.missed)
        assertEquals(8100.0, first.doneDistanceM)
        assertEquals(8000.0 + TEMPO_DISTANCE_M, first.plannedDistanceM, 0.01)
    }

    @Test
    fun `a run with no planned workout counts in the week's distance but not in its planned or done counts`() {
        val done = event(10, LocalDate.of(2026, 12, 1), easy.id)
        val weeks =
            MonthGrid.build(
                YearMonth.of(2026, 12),
                listOf(done),
                listOf(run("a1", done.date, done.id), run("a2", LocalDate.of(2026, 12, 3), paired = null, distanceM = 5000.0)),
                listOf(easy).associateBy { it.id },
                today,
            )

        val first = weeks.first()
        assertEquals(1, first.planned)
        assertEquals(1, first.done)
        assertEquals(8100.0 + 5000.0, first.doneDistanceM)
        assertEquals(
            EntryState.UNPLANNED,
            first.days
                .single { it.date == LocalDate.of(2026, 12, 3) }
                .entries
                .single()
                .state,
        )
    }

    @Test
    fun `calendar events that are not workouts are notes and never count as planned`() {
        val workout = event(10, LocalDate.of(2026, 12, 2), easy.id)
        val note = CalendarEvent(11, "NOTE", LocalDate.of(2026, 12, 2), "Physio", null, null)
        val race = CalendarEvent(12, "RACE_A", LocalDate.of(2026, 12, 6), "Parkrun", null, null)
        val weeks = MonthGrid.build(YearMonth.of(2026, 12), listOf(workout, note, race), emptyList(), mapOf(easy.id to easy), today)

        val entries = weeks.flatMap { w -> w.days.flatMap { it.entries } }.associateBy { it.event?.id }
        assertEquals(EntryState.NOTE, entries.getValue(11).state)
        assertEquals(EntryState.NOTE, entries.getValue(12).state)
        assertTrue(entries.getValue(12).race)
        val first = weeks.first()
        assertEquals(1, first.planned)
        assertEquals(1, first.missed)
        assertEquals(0, first.done)
    }

    @Test
    fun `a workout run the day after the grid ends is completed, and its run is not an unplanned chip in the next grid`() {
        // February 2027's grid ends on Sunday the 28th; the workout on that day is run and paired on Monday March 1.
        val sunday = event(30, LocalDate.of(2027, 2, 28), easy.id)
        val monday = run("a30", LocalDate.of(2027, 3, 1), sunday.id)
        val later = LocalDate.of(2027, 3, 3)

        val february = MonthGrid.build(YearMonth.of(2027, 2), listOf(sunday), listOf(monday), mapOf(easy.id to easy), later)
        val march = MonthGrid.build(YearMonth.of(2027, 3), listOf(sunday), listOf(monday), mapOf(easy.id to easy), later)

        val chip =
            february
                .last()
                .days
                .last()
                .entries
                .single()
        assertEquals(EntryState.COMPLETED, chip.state)
        assertEquals("a30", chip.activity?.id)
        assertEquals(0, february.last().missed)
        assertTrue(march.flatMap { w -> w.days.flatMap { it.entries } }.isEmpty())
        // The run still counts toward the distance of the week it was run in.
        assertEquals(8100.0, march.first().doneDistanceM)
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
        assertEquals(Zone.E, WorkoutClassifier.mainZone(strides.doc!!.steps))
    }

    private companion object {
        // Tempo: a 3000 m warm-up at 405 s/mi, then 2 × 900 s.
        const val TEMPO_TIME_SEC = 3000.0 / 1609.344 * 405 + 1800
        const val TEMPO_DISTANCE_M = 3000.0 + 1800.0 / 405 * 1609.344
    }
}
