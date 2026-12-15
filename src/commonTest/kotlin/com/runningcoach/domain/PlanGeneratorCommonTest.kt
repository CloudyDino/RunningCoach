package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanGeneratorCommonTest {
    @Test
    fun pickSpacedClampsCorruptCountsToAvailableDays() {
        assertEquals(
            listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
            pickSpaced(listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), 4, setOf(DayOfWeek.SUNDAY)),
        )
    }

    @Test
    fun scheduleClampsAStoredRunCountAboveAvailableCandidates() {
        val spec =
            PlanSpec(
                name = "Corrupt stored request",
                method = DanielsMethod(),
                startDate = LocalDate(2026, 3, 2),
                goal = PlanGoal.Base(4),
                weeks = 4,
                runsPerWeek = 5,
                unavailableDays = DayOfWeek.entries.filterNot { it == DayOfWeek.MONDAY }.toSet(),
                longRunDay = DayOfWeek.SUNDAY,
                volumeCeiling = 4 * METERS_PER_MILE,
                anchorVdot = 40.0,
                currentVolume = 4 * METERS_PER_MILE,
                basis = ProgressionBasis(currentVolume = 4 * METERS_PER_MILE),
            )

        assertEquals(listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), schedule(spec).runDays)
        assertEquals(listOf(DayOfWeek.MONDAY), schedule(spec).qualityDays)
    }

    @Test
    fun generatedWorkoutTextMatchesDesktopForBothMethodsAndAllPlanTypes() {
        val start = LocalDate(2026, 3, 4)
        val goals =
            listOf(
                PlanGoal.Race(LocalDate(2026, 5, 23), 10_000.0),
                PlanGoal.Base(10),
                PlanGoal.Maintenance,
                PlanGoal.PostRace(RecoveryRace(LocalDate(2026, 3, 3), HALF_MARATHON_M)),
            )
        val fingerprints =
            listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                val current = if (method.volumeUnit == VolumeUnit.DISTANCE_M) 40 * METERS_PER_MILE else 4 * 3600.0
                goals.map { goal ->
                    val spec =
                        PlanSpec(
                            name = "Synthetic plan",
                            method = method,
                            startDate = start,
                            goal = goal,
                            weeks = goal.weeks(start),
                            runsPerWeek = 5,
                            unavailableDays = emptySet(),
                            longRunDay = DayOfWeek.SUNDAY,
                            volumeCeiling = current * 1.5,
                            anchorVdot = 40.0,
                            currentVolume = current,
                            basis = ProgressionBasis(currentVolume = current),
                            availability =
                                PlanAvailability(
                                    mapOf(
                                        LocalDate(2026, 3, 17) to DayAvailability(Availability.UNAVAILABLE),
                                        LocalDate(2026, 3, 19) to DayAvailability(Availability.LIMITED, 1800),
                                    ),
                                ),
                            limitedWeekdays = mapOf(DayOfWeek.FRIDAY to 2400),
                            distanceUnit = DistanceUnit.KM,
                        )
                    PlanGenerator
                        .generate(spec)
                        .workouts
                        .joinToString("\n") { "${it.day}|${it.date}|${it.kind}|${it.name}|${it.description}" }
                        .hashCode()
                }
            }
        // The 40 mi Daniels Race, Base and Maintenance plans are in Daniels' Upper band ([DanielsBands]); the Race and Base
        // plans' 4-run weeks round the band's 25% share up so their runs carry the whole week.
        assertEquals(
            listOf(1706135565, 558404320, -995823312, -2077528236, -774816490, -673453718, 476789468, 1506124622),
            fingerprints,
        )
    }
}
