package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.WellnessRecord
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InjuryRulesCommonTest {
    @Test
    fun `wellness confirmation respects the inclusive three-day window across leap day`() {
        val today = LocalDate(2028, 3, 2)
        val input =
            AnalysisInput(
                today = today,
                plan = null,
                methodKnown = true,
                runsPerWeek = 3,
                volumeCeiling = null,
                activities = emptyList(),
                activitiesFrom = LocalDate(2028, 2, 1),
                wellness = listOf(WellnessRecord(LocalDate(2028, 2, 28), mapOf("injury" to 2.0))),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
            )
        val card = InjuryRules.confirm(input).single()
        assertEquals("injury 2 on Mon 28 Feb, no injury reported", card.currentValue)
        assertTrue(InjuryRules.confirm(input.copy(today = LocalDate(2028, 3, 3))).isEmpty())
        val lower = WellnessRecord(LocalDate(2028, 3, 1), mapOf("injury" to 1.0))
        assertTrue(InjuryRules.confirm(input.copy(wellness = input.wellness + lower)).isEmpty())
    }
}
