package com.runningcoach.ui

import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FitnessChartProjectionTest {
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
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFitnessDate = start,
                ),
            )

        assertTrue(decayed.contains("decayed assuming no training"))
        assertTrue(
            startingFitnessSourceText(
                GeneratorState(
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFitnessDate = start,
                ),
            ).contains("Intervals.icu projection"),
        )
        assertFalse(loadEstimateCaption(com.runningcoach.domain.TrainingLoadCalibration(1.0, 0, null)).contains("calibrated from"))
        assertTrue(loadEstimateCaption(null).contains("Uncalibrated"))
    }
}
