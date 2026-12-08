package com.runningcoach.ui

import com.runningcoach.domain.ActivityInterval
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.ChipLook
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EntriesTest {
    private val date = LocalDate(2027, 3, 1)
    private val run =
        RunActivity(
            "a1",
            date.atTime(7, 0),
            "Run",
            8046.72,
            2700,
            2760,
            false,
            501,
            name = "Morning run",
            averageHeartrate = 148.4,
        )

    private fun entry(
        state: EntryState,
        distanceM: Double? = null,
        timeSec: Double? = null,
        activity: RunActivity? = null,
        zone: Zone? = null,
        workout: PlanWorkout? = null,
        eventType: String? = null,
    ) = DayEntry(
        date,
        "Easy",
        state,
        zone,
        false,
        distanceM,
        timeSec,
        CalendarEvent(501, CalendarEvent.WORKOUT, date, "", null, null, type = eventType),
        workout,
        activity,
    )

    /** 2 × 15 min T at 7:05–7:15 /mi with a jog between, after an easy warm-up. */
    private val tempo =
        PlanWorkout(
            1,
            7,
            1,
            "2 × 15 min T",
            null,
            WorkoutDoc(
                listOf(
                    LeafStep("warm up", null, 2 * METERS_PER_MILE, null, PaceBand(530.0, 580.0), StepIntensity.WARMUP),
                    RepeatBlock(
                        2,
                        listOf(
                            LeafStep("T", 900, null, null, PaceBand(425.0, 435.0), StepIntensity.INTERVAL),
                            LeafStep("jog", 180, null, null, null, StepIntensity.REST),
                        ),
                    ),
                ),
            ),
        )

    /** The tempo done with two 15-minute WORK reps at [paceSecPerMi], and a slow jog between them. */
    private fun tempoRun(paceSecPerMi: Double) =
        run.copy(
            intervals =
                listOf(
                    ActivityInterval("WORK", 900, 900 / paceSecPerMi * METERS_PER_MILE),
                    ActivityInterval("RECOVERY", 180, 200.0),
                    ActivityInterval("WORK", 900, 900 / paceSecPerMi * METERS_PER_MILE),
                ),
        )

    private fun doneTempo(paceSecPerMi: Double) =
        entry(EntryState.COMPLETED, activity = tempoRun(paceSecPerMi), zone = Zone.T, workout = tempo)

    @Test
    fun `a done workout whose work ran past its band by more than the tolerance is off target, by the nearer edge`() {
        assertEquals(-12.0, doneTempo(413.0).paceMissSecPerMi!!, 0.01)
        assertEquals("12 s/mi fast", doneTempo(413.0).offTargetLabel(Units.MILES))
        assertEquals("5 s/km slow", doneTempo(443.0).offTargetLabel(Units.KILOMETRES))
        // Inside the band, and just past it within the tolerance, it is on target.
        assertNull(doneTempo(430.0).paceMissSecPerMi)
        assertNull(doneTempo(425.0 - PACE_MISS_TOLERANCE_SEC).paceMissSecPerMi)
    }

    @Test
    fun `only a done quality workout with recorded work and paced work steps can be off target`() {
        assertNull(entry(EntryState.PLANNED, activity = tempoRun(400.0), zone = Zone.T, workout = tempo).paceMissSecPerMi)
        assertNull(entry(EntryState.COMPLETED, activity = tempoRun(400.0), zone = Zone.E, workout = tempo).paceMissSecPerMi)
        // A run read without its intervals, as when that read fails, says nothing.
        assertNull(entry(EntryState.COMPLETED, activity = run, zone = Zone.T, workout = tempo).paceMissSecPerMi)
        assertNull(entry(EntryState.COMPLETED, activity = tempoRun(400.0), zone = Zone.T).offTargetLabel(Units.MILES))
    }

    @Test
    fun `a chip shows the run once done, else the planned distance or time, and says missed under a missed title`() {
        assertEquals("5.0 mi", entry(EntryState.COMPLETED, distanceM = 9000.0, activity = run).chipMeta(Units.MILES))
        assertEquals("8.0 km", entry(EntryState.PLANNED, distanceM = 8000.0).chipMeta(Units.KILOMETRES))
        assertEquals("30 min", entry(EntryState.PLANNED, timeSec = 1799.0).chipMeta(Units.MILES))
        assertEquals("missed", entry(EntryState.MISSED, distanceM = 8000.0).chipMeta(Units.KILOMETRES))
        assertEquals("8.0 km", entry(EntryState.MISSED, distanceM = 8000.0).chipMeta(Units.KILOMETRES, singleLine = true))
        assertNull(entry(EntryState.NOTE).chipMeta(Units.MILES))
    }

    @Test
    fun `a planned strength chip shows its duration instead of distance while runs keep their distance`() {
        val strength = entry(EntryState.PLANNED, distanceM = 0.0, timeSec = 2100.0, eventType = "WeightTraining")
        val runWithZeroDistance = entry(EntryState.PLANNED, distanceM = 0.0, timeSec = 2100.0, eventType = "Run")
        val strengthWithoutDuration = entry(EntryState.PLANNED, distanceM = 0.0, eventType = "WeightTraining")

        assertEquals("35 min", strength.chipMeta(Units.MILES))
        assertNull(strengthWithoutDuration.chipMeta(Units.MILES))
        assertEquals("0.0 mi", runWithZeroDistance.chipMeta(Units.MILES))
        assertNull(entry(EntryState.PLANNED, eventType = "Run").chipMeta(Units.MILES))
        assertEquals(
            "30 min",
            entry(EntryState.PLANNED, timeSec = 1799.0, eventType = "Run").chipMeta(Units.MILES),
        )
    }

    @Test
    fun `chip looks and kind labels follow the entry state`() {
        assertEquals(ChipLook.DONE, entry(EntryState.UNPLANNED).look)
        assertEquals(ChipLook.MISSED, entry(EntryState.MISSED).look)
        assertEquals(ChipLook.PLANNED, entry(EntryState.NOTE).look)
        assertEquals("Threshold", entry(EntryState.PLANNED, zone = Zone.T).kindLabel)
        assertEquals("Run", entry(EntryState.UNPLANNED).kindLabel)
        assertEquals("Note", entry(EntryState.NOTE).kindLabel)
    }

    @Test
    fun `a run's cells use the display unit and a dash for missing figures`() {
        val cells = runCells(run, Units.MILES)
        // QA-15: the time is elapsed (46:00, a minute stopped), the pace moving (9:00/mi over 45:00).
        assertEquals(RunCells("1 Mar", "Morning run", "5.0 mi", "46:00", "9:00", "148 bpm"), cells)
        assertEquals("45:00", runCells(run.copy(elapsedTimeSec = null), Units.MILES).time, "no elapsed time: the moving time")
        val bare =
            runCells(
                RunActivity("a2", date.atTime(7, 0), "TrailRun", null, null, null, false, null),
                Units.KILOMETRES,
            )
        assertEquals(RunCells("1 Mar", "TrailRun", "–", "–", "–", "–"), bare)
    }

    @Test
    fun `the detail table lists planned against done only for figures either side has`() {
        val rows =
            plannedAgainstDone(entry(EntryState.COMPLETED, distanceM = 8000.0, activity = run, eventType = "Run"), Units.MILES)

        assertEquals(
            listOf(
                listOf("Distance", "5.0 mi", "5.0 mi"),
                // COR-3: the elapsed time says so beside the moving pace.
                listOf("Time", "–", "46:00 elapsed"),
                listOf("Pace", "", "9:00 /mi"),
                listOf("Avg HR", "", "148 bpm"),
            ),
            rows,
        )
        val moving = plannedAgainstDone(entry(EntryState.COMPLETED, activity = run.copy(elapsedTimeSec = null)), Units.MILES)
        assertEquals(listOf("Time", "–", "45:00"), moving.single { it.first() == "Time" }, "no elapsed time: the moving time, unlabelled")
        assertEquals(emptyList(), plannedAgainstDone(entry(EntryState.NOTE), Units.MILES))
    }

    @Test
    fun `a planned strength detail shows duration but not distance while a run retains both rows`() {
        val strength = entry(EntryState.PLANNED, distanceM = 0.0, timeSec = 2100.0, eventType = "WeightTraining")
        val run = entry(EntryState.PLANNED, distanceM = 0.0, timeSec = 2100.0, eventType = "Run")

        assertEquals(listOf(listOf("Duration", "35:00", "–")), plannedAgainstDone(strength, Units.MILES))
        assertEquals(emptyList(), plannedAgainstDone(entry(EntryState.PLANNED, eventType = "WeightTraining"), Units.MILES))
        assertEquals(
            listOf(
                listOf("Distance", "0.0 mi", "–"),
                listOf("Time", "35:00", "–"),
            ),
            plannedAgainstDone(run, Units.MILES),
        )
    }

    @Test
    fun `zone and method labels have one spelling`() {
        assertEquals("Easy (E)", Zone.E.nameWithCode)
        assertEquals("Sub-threshold", Zone.SUB_T.nameWithCode)
        assertEquals("Norwegian Singles", MethodId.SINGLES.displayName)
        assertEquals("4:38–4:58 /km", Units.KILOMETRES.paceRange(447.0, 480.0))
        assertEquals("7:30 /mi", Units.MILES.paceRange(450.0, 450.2))
    }
}
