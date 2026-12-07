package com.runningcoach.app

import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.WellnessDto
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CalendarMappingTest {
    @Test
    fun `event uses exclusive end and preserves plan links and availability`() {
        val dto =
            EventDto(
                9,
                "HOLIDAY",
                "2026-02-27T00:00:00",
                planFolderId = 12,
                planWorkoutId = 13,
                endDateLocal = "2026-03-02T00:00:00",
                trainingAvailability = "LIMITED",
                maxTrainingTime = 1800,
                canTrainSports = listOf("Run"),
            )
        val event = CalendarMapping.event(dto)
        assertEquals(LocalDate(2026, 2, 27), event.date)
        assertEquals(LocalDate(2026, 3, 1), event.lastDate)
        assertEquals("", event.name)
        assertEquals(12L, event.planFolderId)
        assertEquals(13L, event.planWorkoutId)
        assertEquals("LIMITED", event.trainingAvailability)
        assertEquals(1800, event.maxTrainingTimeSec)
        assertEquals(listOf("Run"), event.canTrainSports)
    }

    @Test
    fun `folder and wellness dates parse and invalid dates are rejected`() {
        assertNull(CalendarMapping.folder(FolderDto(1, "Plan")).startDate)
        assertEquals(LocalDate(2024, 2, 29), CalendarMapping.folder(FolderDto(1, "Plan", startDateLocal = "2024-02-29")).startDate)
        assertEquals(LocalDate(2026, 1, 2), CalendarMapping.wellness(WellnessDto("2026-01-02", emptyMap())).date)
        assertFailsWith<IllegalArgumentException> { CalendarMapping.wellness(WellnessDto("2026-02-29", emptyMap())) }
    }
}
