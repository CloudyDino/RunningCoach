package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.VolumeUnit
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistoryAnalysisTest {
    @Test
    fun storedRaceAndInjuryAreIncludedInAnalysis() {
        val settings =
            AthleteSettings(
                manualRaceResults = listOf(ManualRaceRecord("2026-11-29", 5000.0, 1200.0)),
                injuryReports = listOf(InjuryReportRecord("2026-12-01", "synthetic")),
            )
        val today = LocalDate(2026, 12, 7)
        assertEquals(AnchorSource.MANUAL, currentAnchor(emptyList(), settings, today)?.source)
        assertTrue(historyBasis(emptyList(), today, VolumeUnit.DISTANCE_M, settings, emptyList()).recentInjury)
    }
}
