package com.runningcoach.app

import com.runningcoach.data.ActivityDetailDto
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.IntervalDto
import com.runningcoach.domain.ActivityInterval
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ActivityMappingTest {
    @Test
    fun `activity retains local timestamp and event and drops intervals without a duration`() {
        val dto = ActivityDto("run", "2026-03-08T01:30:00", type = "Run", pairedEventId = 12, icuTrainingLoad = 37.5)
        val detail = ActivityDetailDto("run", listOf(IntervalDto("work", 60, 300.0), IntervalDto(), IntervalDto(elapsedTime = 30)))
        val result = ActivityMapping.activity(dto, detail)
        assertEquals(LocalDateTime(2026, 3, 8, 1, 30), result.startDateLocal)
        assertEquals(12L, result.pairedEventId)
        assertEquals(37.5, result.icuTrainingLoad)
        assertFalse(result.race)
        assertEquals(listOf(ActivityInterval("work", 60, 300.0), ActivityInterval("", 30, 0.0)), result.intervals)
    }

    @Test
    fun `invalid local timestamps are rejected`() {
        assertFailsWith<IllegalArgumentException> { ActivityMapping.activity(ActivityDto("run", "not-a-date"), null) }
    }
}
