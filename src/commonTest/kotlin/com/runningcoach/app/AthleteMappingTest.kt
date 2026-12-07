package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AthleteTrainingAvailabilityDto
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.domain.Availability
import com.runningcoach.domain.METERS_PER_MILE
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AthleteMappingTest {
    @Test
    fun `weekday availability recognizes both Sunday values and logs invalid days`() {
        val athlete =
            AthleteDto(
                "synthetic",
                trainingAvailability =
                    listOf(
                        AthleteTrainingAvailabilityDto(0, "UNAVAILABLE"),
                        AthleteTrainingAvailabilityDto(1, "LIMITED", 1800),
                        AthleteTrainingAvailabilityDto(8, "UNAVAILABLE"),
                    ),
            )
        val logs = mutableListOf<String>()
        val result = AthleteMapping.weekdayAvailability(athlete, logs::add)
        assertEquals(Availability.UNAVAILABLE, result.getValue(DayOfWeek.SUNDAY).availability)
        assertEquals(Availability.LIMITED, result.getValue(DayOfWeek.MONDAY).availability)
        assertEquals(1800, result.getValue(DayOfWeek.MONDAY).capSec)
        assertEquals(Availability.NORMAL, result.getValue(DayOfWeek.TUESDAY).availability)
        assertEquals(listOf("training_availability: ignored day_of_week [8], not 0 to 7"), logs)
    }

    @Test
    fun `run threshold settings use the first run record and its threshold zone`() {
        val settings = SportSettingsDto(2, listOf("Run"), 4.0, listOf(120, 150), listOf("easy", "SubThreshold"))
        assertEquals(settings, AthleteMapping.runSportSettings(listOf(SportSettingsDto(1, listOf("Ride")), settings)))
        assertEquals(METERS_PER_MILE / 4.0, AthleteMapping.thresholdPaceSecPerMi(settings))
        assertEquals(121.0, AthleteMapping.thresholdHrFloor(settings))
        assertNull(AthleteMapping.thresholdPaceSecPerMi(settings.copy(thresholdPace = 0.0)))
        assertNull(AthleteMapping.thresholdHrFloor(settings.copy(hrZoneNames = listOf("threshold"))))
    }

    @Test
    fun `stored injury and manual race dates survive mapping`() {
        val injury = AthleteMapping.injuryReport(InjuryReportRecord("2026-03-01", "rest", "2026-03-04"))
        assertEquals(LocalDate(2026, 3, 1), injury.startDate)
        assertEquals(LocalDate(2026, 3, 4), injury.resolvedOn)
        assertEquals(LocalDate(2024, 2, 29), AthleteMapping.manualRace(ManualRaceRecord("2024-02-29", 5000.0, 1200.0)).date)
    }
}
