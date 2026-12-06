package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlin.test.Test
import kotlin.test.assertEquals

class TrainingMethodCommonTest {
    @Test
    fun taperWindowAddsAWeekForAnEarlyRaceOnly() {
        val method = DanielsMethod()
        val shape = method.taperShape(TEN_K_M, 80_000.0)
        assertEquals(0, shape.weeks)
        assertEquals(1, shape.forRaceOn(DayOfWeek.MONDAY, method.longRunMinDaysBeforeRace).weeks)
        assertEquals(0, shape.forRaceOn(DayOfWeek.SUNDAY, method.longRunMinDaysBeforeRace).weeks)
    }

    @Test
    fun singlesKeepsItsTimeBasedCapsAndSharpener() {
        val method = SinglesMethod()
        assertEquals(VolumeUnit.TIME_SEC, method.volumeUnit)
        assertEquals(2, method.maxQualitySessionsPerWeek(5))
        assertEquals(3, method.maxQualitySessionsPerWeek(6))
        assertEquals(6, method.raceWeek(TEN_K_M).sharpener?.reps)
    }
}
