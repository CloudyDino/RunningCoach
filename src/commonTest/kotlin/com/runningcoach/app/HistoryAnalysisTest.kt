package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoryAnalysisTest {
    @Test
    fun storedRaceAndInjuryAreIncludedInAnalysis() {
        val settings =
            AthleteSettings(
                manualRaceResults = listOf(ManualRaceRecord("2026-11-29", 5000.0, 1200.0)),
                injuryReports = listOf(InjuryReportRecord("2026-12-01", "synthetic")),
            )
        val today = LocalDate(2026, 12, 7)
        val runs = listOf(LocalDate(2026, 11, 10), LocalDate(2026, 11, 17), LocalDate(2026, 11, 24)).mapIndexed(::run)
        assertEquals(AnchorSource.MANUAL, currentAnchor(emptyList(), settings, today)?.source)
        // The empty week the stored injury covers is left out of current volume.
        assertEquals(10_000.0, historyBasis(runs, today, VolumeUnit.DISTANCE_M, settings, emptyList()).currentVolume)
    }

    private fun run(
        index: Int,
        date: LocalDate,
    ) = RunActivity(
        id = "run-$index",
        startDateLocal = LocalDateTime(date.year, date.monthNumber, date.dayOfMonth, 6, 0),
        type = "Run",
        distanceM = 10_000.0,
        movingTimeSec = 3600,
        elapsedTimeSec = 3600,
        race = false,
        pairedEventId = null,
    )

    @Test
    fun `NORMAL marked calendar injury excludes its zero week from the shared history basis`() {
        val today = LocalDate(2027, 1, 11)
        val runs =
            listOf(
                LocalDate(2026, 12, 22),
                LocalDate(2026, 12, 29),
                LocalDate(2027, 1, 5),
            ).mapIndexed(::run)
        val report =
            CalendarEvent(
                id = 42,
                category = "INJURED",
                date = LocalDate(2026, 12, 14),
                lastDate = LocalDate(2026, 12, 20),
                name = "Old injury",
                planFolderId = null,
                planWorkoutId = null,
                trainingAvailability = "NORMAL",
                externalId = "runningcoach:injury:v1:active:old-report",
            )

        val basis = historyBasis(runs, today, VolumeUnit.DISTANCE_M, AthleteSettings(), listOf(report))

        assertEquals(10_000.0, basis.currentVolume)
    }
}
