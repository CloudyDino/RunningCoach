package com.runningcoach.domain

import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrainingLoadTest {
    @Test
    fun `pace load uses time or distance duration and squared pace intensity`() {
        val threshold = 540.0
        val timeStep =
            LeafStep(
                label = "tempo",
                durationSec = 3600,
                distanceM = null,
                distanceUnit = null,
                pace = PaceBand(675.0, 675.0),
                intensity = StepIntensity.ACTIVE,
            )
        val distanceStep =
            LeafStep(
                label = "T",
                durationSec = null,
                distanceM = METERS_PER_MILE,
                distanceUnit = DistanceUnit.MI,
                pace = PaceBand(540.0, 540.0),
                intensity = StepIntensity.INTERVAL,
            )
        val estimate = TrainingLoad.estimate(listOf(timeStep, distanceStep), threshold)

        assertEquals(79.0, estimate.rawLoad, 0.001)
        assertEquals(79.0, estimate.load, 0.001)
    }

    @Test
    fun `repeat blocks multiply each step load and athlete calibration scales it`() {
        val thresholdStep =
            LeafStep(
                label = "T",
                durationSec = 600,
                distanceM = null,
                distanceUnit = null,
                pace = PaceBand(600.0, 600.0),
                intensity = StepIntensity.INTERVAL,
            )
        val raw = TrainingLoad.estimate(listOf(RepeatBlock(3, listOf(thresholdStep))), 600.0).rawLoad
        val calibration =
            TrainingLoad.calibrate(
                listOf(run("a", 25.0), run("b", 30.0), run("c", 45.0)),
                thresholdPaceSecPerMi = 600.0,
            )
        val calibrated = TrainingLoad.estimate(listOf(RepeatBlock(3, listOf(thresholdStep))), 600.0, calibration.scale)

        assertEquals(50.0, raw, 0.001)
        assertEquals(1.8, calibration.scale, 0.001)
        assertEquals(90.0, calibrated.load, 0.001)
        assertEquals(3, calibration.sampleCount)
        assertEquals(20.0, calibration.medianAbsoluteErrorPercent ?: -1.0, 0.001)
    }

    @Test
    fun `fewer than three valid runs remain explicitly uncalibrated`() {
        val calibration = TrainingLoad.calibrate(listOf(run("a", 25.0), run("b", 25.0)), 600.0)

        assertEquals(1.0, calibration.scale)
        assertEquals(0, calibration.sampleCount)
        assertTrue(!calibration.calibrated)
        assertEquals(null, calibration.medianAbsoluteErrorPercent)
    }

    private fun run(
        id: String,
        actualLoad: Double,
    ) = RunActivity(
        id = id,
        startDateLocal = LocalDateTime(2026, 12, 1, 7, 0),
        type = "Run",
        distanceM = METERS_PER_MILE,
        movingTimeSec = 600,
        elapsedTimeSec = 600,
        race = false,
        pairedEventId = null,
        icuTrainingLoad = actualLoad,
    )
}
