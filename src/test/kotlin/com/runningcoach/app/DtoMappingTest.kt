package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.leaves
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DtoMappingTest {
    private val zones = Vdot.zones(40.0)

    private val written: List<StepNode> =
        listOf(
            LeafStep(StepLabels.WARM_UP, null, 2 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.WARMUP),
            RepeatBlock(
                4,
                listOf(
                    LeafStep(StepLabels.T, null, 1000.0, DistanceUnit.KM, zones.t, StepIntensity.INTERVAL),
                    LeafStep(StepLabels.WALK_BACK, 90, null, null, zones.rest, StepIntensity.REST),
                ),
            ),
            LeafStep(StepLabels.EASY, 600, null, null, zones.e, StepIntensity.ACTIVE),
            LeafStep(StepLabels.COOL_DOWN, null, 1.5 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.COOLDOWN),
        )

    // As intervals.icu parses a written step: the amount it was written with, a pace target, and no unit field.
    private fun dto(leaf: LeafStep) =
        StepDto(
            text = leaf.label,
            distance = leaf.distanceM,
            duration = leaf.durationSec?.toDouble(),
            intensity = leaf.intensity.wire,
            pace = leaf.pace?.let { PaceTargetDto(it.fastSecPerMi, it.slowSecPerMi, "secs/mi") },
        )

    private fun dto(node: StepNode): StepDto =
        when (node) {
            is LeafStep -> dto(node)
            is RepeatBlock -> StepDto(reps = node.reps, steps = node.steps.map(::dto))
        }

    @Test
    fun `read-back distance steps stay distances within 1 m and time steps durations within 1 s (AC 7, 19)`() {
        val mapped = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = written.map(::dto))))

        assertEquals(WorkoutEncoder.encode(written), WorkoutEncoder.encode(mapped.steps))
        val pairs = WorkoutDoc(written).leaves().zip(mapped.leaves())
        pairs.forEach { (original, read) ->
            assertEquals(original.distanceUnit, read.distanceUnit, "$read")
            val distance = original.distanceM
            if (distance != null) {
                assertTrue(abs(distance - checkNotNull(read.distanceM)) <= 1.0, "$read")
                assertNull(read.durationSec, "$read")
            } else {
                assertTrue(abs(checkNotNull(original.durationSec) - checkNotNull(read.durationSec)) <= 1, "$read")
                assertNull(read.distanceM, "$read")
            }
        }
    }

    @Test
    fun `a read-back step with both a distance and a duration keeps both amounts and no unit, so it never becomes a distance (AC 19)`() {
        val both = StepDto(StepLabels.EASY, distance = 2 * METERS_PER_MILE, duration = 1140.0, intensity = "active")

        val leaf = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = listOf(both)))).steps.single() as LeafStep

        assertNull(leaf.distanceUnit)
        assertEquals(2 * METERS_PER_MILE, leaf.distanceM)
        assertEquals(1140, leaf.durationSec)
        assertEquals("19m", WorkoutEncoder.amount(leaf))
    }

    private fun coveredDays(endDateLocal: String?): List<LocalDate> {
        val event = DtoMapping.event(EventDto(7, "SICK", "2026-11-24T00:00:00", "Cold", endDateLocal = endDateLocal))
        return generateSequence(event.date) { it.plusDays(1) }.takeWhile { it <= event.lastDate }.toList()
    }

    @Test
    fun `an exclusive midnight end covers each day up to the day before it (AC 21)`() {
        val days = coveredDays("2026-11-28T00:00:00")

        assertEquals((24..27).map { LocalDate.of(2026, 11, it) }, days)
    }

    @Test
    fun `an exclusive end later in the day still covers that day`() {
        assertEquals((24..28).map { LocalDate.of(2026, 11, it) }, coveredDays("2026-11-28T18:00:00"))
    }

    @Test
    fun `an event carries its description as the span note`() {
        val event =
            DtoMapping.event(
                EventDto(8, "HOLIDAY", "2026-12-21T00:00:00", "Lisbon", endDateLocal = "2027-01-02T00:00:00", description = "No running"),
            )

        val span = EventSpans.holidays(listOf(event)).single()

        assertEquals(LocalDate.of(2027, 1, 1), span.last)
        assertEquals("No running", span.note)
    }

    @Test
    fun `a missing end, an end on the start or an end before it covers only the start (AC 22, 23)`() {
        for (end in listOf(null, "2026-11-24T00:00:00", "2026-11-20T00:00:00")) {
            assertEquals(listOf(LocalDate.of(2026, 11, 24)), coveredDays(end), "end $end")
        }
    }

    @Test
    fun `the Run sport settings are the first record covering Run, whatever comes before it, and its pace is in sec per mi`() {
        val records =
            listOf(
                SportSettingsDto(1, listOf("Ride", "VirtualRide"), 9.5),
                SportSettingsDto(2, listOf("TrailRun", "Run"), 2.5),
                SportSettingsDto(3, listOf("Run"), 3.0),
            )
        val athlete = AthleteDto("i900041", sportSettings = records)

        assertEquals(2L, DtoMapping.runSportSettings(records)?.id)
        assertEquals(2L, DtoMapping.runSportSettings(athlete)?.id)
        assertEquals(METERS_PER_MILE / 2.5, assertNotNull(DtoMapping.thresholdPaceSecPerMi(athlete)), 1e-9)
        assertNull(DtoMapping.runSportSettings(records.take(1)))
        assertNull(DtoMapping.thresholdPaceSecPerMi(AthleteDto("i900041", sportSettings = records.take(1))))
        assertNull(DtoMapping.thresholdPaceSecPerMi(SportSettingsDto(2, listOf("Run"), 0.0)))
    }

    @Test
    fun `the goal before a layoff keeps the layoff's last day, and a record without one stands for its first day`() {
        val moved = GoalBeforeLayoff(LocalDate.of(2027, 3, 4), 3120, LocalDate.of(2027, 3, 13))

        assertEquals(GoalBeforeLayoffRecord("2027-03-04", 3120, "2027-03-13"), DtoMapping.goalBeforeLayoffRecord(moved))
        assertEquals(moved, DtoMapping.goalBeforeLayoff(DtoMapping.goalBeforeLayoffRecord(moved)))
        val legacy = DtoMapping.goalBeforeLayoff(GoalBeforeLayoffRecord("2027-03-04", 3120))
        assertEquals(LocalDate.of(2027, 3, 4), legacy.layoffLast)
        assertTrue(legacy.overlaps(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 4)))
        assertTrue(!legacy.overlaps(LocalDate.of(2027, 3, 5), LocalDate.of(2027, 3, 20)))
    }
}
