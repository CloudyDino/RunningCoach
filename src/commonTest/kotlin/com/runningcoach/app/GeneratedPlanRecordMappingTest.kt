package com.runningcoach.app

import com.runningcoach.data.PlanOrigin
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanSpec
import com.runningcoach.domain.ProgressionBasis
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeneratedPlanRecordMappingTest {
    @Test
    fun recordsGeneratedPlanIdentityAndSafetyIntent() {
        val start = LocalDate(2026, 3, 9)
        val goal = PlanGoal.Race(LocalDate(2026, 5, 23), 10_000.0)
        val volume = 40 * METERS_PER_MILE
        val anchor = AnchorCandidate(AnchorSource.MANUAL, LocalDate(2026, 3, 1), 5000.0, 1200.0, null)
        val spec =
            PlanSpec(
                name = "Synthetic plan",
                method = DanielsMethod(),
                startDate = start,
                goal = goal,
                weeks = goal.weeks(start),
                runsPerWeek = 5,
                unavailableDays = emptySet(),
                longRunDay = DayOfWeek.SUNDAY,
                volumeCeiling = volume * 1.5,
                anchorVdot = AnchorSelector.anchorVdot(anchor),
                currentVolume = volume,
                basis = ProgressionBasis(currentVolume = volume),
                anchor = anchor,
                availability = PlanAvailability(mapOf(LocalDate(2026, 3, 17) to DayAvailability(Availability.UNAVAILABLE))),
                limitedWeekdays = mapOf(DayOfWeek.FRIDAY to 2400),
                distanceUnit = DistanceUnit.KM,
            )
        val plan = PlanGenerator.generate(spec)
        val record = GeneratedPlanRecordMapping.planRecord(plan, 100, "owner", "athlete", revisedFrom = 99)

        assertEquals(100L, record.folderId)
        assertEquals("owner", record.ownerId)
        assertEquals("athlete", record.athleteId)
        assertEquals(PlanOrigin.GENERATED, record.origin)
        assertEquals("2026-03-09", record.requestedStartDate)
        assertEquals("2026-05-23", record.raceDate)
        assertEquals("KM", record.distanceUnit)
        assertEquals(99L, record.revisedFrom)
        assertEquals(false, record.walksCounted)
        assertEquals("MANUAL", record.fitnessAnchor?.source)
        assertEquals("2026-03-01", record.fitnessAnchor?.date)
        assertEquals(spec.anchorVdot, record.fitnessAnchor?.vdot)
        assertTrue(record.stretches.any { it.first == "2026-03-17" && it.availability == "UNAVAILABLE" })
        assertEquals(mapOf("FRIDAY" to 2400), record.limitedWeekdays)
        assertFalse(record.external)
    }
}
