package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.WeekLevels
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanIntentMappingTest {
    @Test
    fun `plan safety intent survives record round trip`() {
        val away = DateStretch(LocalDate(2026, 3, 1), LocalDate(2026, 3, 4))
        val limited = DateStretch(LocalDate(2026, 3, 5), LocalDate(2026, 3, 6))
        val date = LocalDate(2026, 3, 5)
        val intent =
            PlanIntent(
                planType = PlanType.BASE,
                downWeekIndexes = setOf(3, 1),
                replacedLongestRuns = mapOf(1 to 12.0),
                replacedVolumes = mapOf(3 to 30.0),
                awayStretches = listOf(away),
                limitedStretches = listOf(limited),
                cappedStretches = listOf(limited),
                limitedWeekdays = mapOf(DayOfWeek.MONDAY to 1200),
                runCaps = mapOf(date to 5.0),
                levels = WeekLevels(20.0, listOf(21.0, 22.0)),
                realignedLayoff = away,
                builtOn = date,
            )
        val initial = PlanRecord(folderId = 10, ownerId = "owner", athleteId = "athlete", method = "synthetic")
        val written = PlanIntentMapping.withIntent(initial, intent, listOf(limited to 1200))
        assertEquals(listOf(1, 3), written.downWeekIndexes)
        assertEquals(intent, PlanIntentMapping.planIntent(written))
    }
}
