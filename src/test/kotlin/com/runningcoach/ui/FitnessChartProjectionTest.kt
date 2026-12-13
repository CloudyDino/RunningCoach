package com.runningcoach.ui

import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitnessChartProjectionTest {
    @Test
    fun `form zone boundaries belong to the higher zone at each threshold`() {
        assertEquals(
            listOf(
                FormZone.TRANSITION,
                FormZone.FRESH,
                FormZone.FRESH,
                FormZone.GREY,
                FormZone.GREY,
                FormZone.OPTIMAL,
                FormZone.OPTIMAL,
                FormZone.HIGH_RISK,
            ),
            listOf(25.0, 24.9, 5.0, 4.9, -10.0, -10.1, -30.0, -30.1).map(FormZone::of),
        )
    }

    @Test
    fun `form lines split in both directions at each zone crossing`() {
        val first = LocalDate(2026, 12, 10)

        fun days(vararg values: Double) =
            values.mapIndexed { index, form -> FitnessDay(first.plus(index, kotlinx.datetime.DateTimeUnit.DAY), form, 0.0) }
        val up = formChartSegments(days(-35.0, 30.0))
        val down = formChartSegments(days(30.0, -35.0))

        assertEquals(
            listOf(FormZone.HIGH_RISK, FormZone.OPTIMAL, FormZone.GREY, FormZone.FRESH, FormZone.TRANSITION),
            up.map { it.zone },
        )
        assertEquals(listOf(-30.0, -10.0, 5.0, 25.0), up.dropLast(1).map { it.points.last().value })
        assertEquals(
            listOf(FormZone.TRANSITION, FormZone.FRESH, FormZone.GREY, FormZone.OPTIMAL, FormZone.HIGH_RISK),
            down.map { it.zone },
        )
        assertEquals(listOf(25.0, 5.0, -10.0, -30.0), down.dropLast(1).map { it.points.last().value })
        up.zipWithNext().forEach { (before, after) -> assertEquals(before.points.last(), after.points.first()) }
        down.zipWithNext().forEach { (before, after) -> assertEquals(before.points.last(), after.points.first()) }
    }

    @Test
    fun `form chart text alternative reports start peak and end zones`() {
        val start = LocalDate(2026, 12, 10)
        val view =
            FitnessView(
                today = start,
                days =
                    listOf(
                        FitnessDay(start, -35.0, 0.0),
                        FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 30.0, 0.0),
                        FitnessDay(start.plus(2, kotlinx.datetime.DateTimeUnit.DAY), -12.0, 0.0),
                    ),
                anchorLabel = "Start",
                projectionLabel = "Estimated",
                includeFormZonesInText = true,
            )
        val description = fitnessChartText(view)
        val formDescription = formChartText(view)

        assertTrue(description.contains("start high risk"))
        assertTrue(description.contains("peak transition"))
        assertTrue(description.contains("end optimal"))
        assertTrue(formDescription.startsWith("Form, 10 Dec to 12 Dec. Form zones:"))
        assertTrue(formDescription.contains("start high risk"))
        assertTrue(!formDescription.startsWith("Fitness and fatigue"))
    }

    @Test
    fun `form point text names the grey zone once`() {
        val day = FitnessDay(LocalDate(2026, 12, 10), fitness = 50.0, fatigue = 52.0)

        assertTrue(fitnessPointText(day, projected = false, includeFormZone = true).endsWith("(grey zone)"))
    }

    @Test
    fun `dashboard keeps its two series while plan estimates include form and use estimate labels`() {
        val start = LocalDate(2026, 12, 10)
        val anchor = FitnessDay(start, 54.0, 66.0)
        val estimated = FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 55.0, 61.0)
        val dashboard = FitnessView(start, listOf(anchor, estimated))
        val plan = dashboard.copy(anchorLabel = "Start", projectionLabel = "Estimated")

        assertEquals(listOf(FitnessSeries.FITNESS, FitnessSeries.FATIGUE), fitnessChartSeries())
        assertEquals(listOf(FitnessSeries.FORM), fitnessChartSeries(formOnly = true))
        assertEquals(-12.0, FitnessSeries.FORM.value(anchor))
        assertTrue(fitnessChartText(plan).contains("Fitness and fatigue"))
        assertTrue(fitnessChartText(plan).contains("estimated:"))
        assertTrue(fitnessPointText(estimated, projected = true, projectedLabel = "estimated").contains(", estimated:"))
    }

    @Test
    fun `starting values and uncalibrated load both explain their estimates`() {
        val start = LocalDate(2026, 12, 10)
        val decayed =
            startingFitnessSourceText(
                GeneratorState(
                    today = start,
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFitnessDate = start,
                ),
            )

        assertTrue(decayed.contains("decayed assuming no training"))
        assertTrue(
            startingFitnessSourceText(
                GeneratorState(
                    today = start,
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFitnessDate = start,
                ),
            ).contains("Intervals.icu projection"),
        )
        assertTrue(
            loadEstimateCaption(com.runningcoach.domain.TrainingLoadCalibration(1.8, 3, 20.0))
                .contains("in-sample median error 20.0%"),
        )
        assertTrue(loadEstimateCaption(null).contains("Uncalibrated"))
    }

    @Test
    fun `starting field errors wait until touch and loading has no edited label`() {
        val today = LocalDate(2026, 12, 10)
        val untouched =
            GeneratorState(
                today = today,
                prefilled = setOf(Prefill.STARTING_FITNESS, Prefill.STARTING_FATIGUE),
            )
        val touched = untouched.copy(prefilled = emptySet())
        val loading = GeneratorState(loading = true)

        assertNull(startingFitnessFieldError(untouched, Prefill.STARTING_FITNESS, untouched.startingFitnessValue))
        assertEquals(
            "Enter a non-negative number.",
            startingFitnessFieldError(touched, Prefill.STARTING_FITNESS, touched.startingFitnessValue),
        )
        assertNull(startingFitnessFieldError(loading, Prefill.STARTING_FITNESS, loading.startingFitnessValue))
        assertEquals("Loading…", startingFitnessSourceText(loading))
    }
}
