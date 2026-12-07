package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VolumeHistoryTest {
    @Test
    fun `basis excludes restricted weeks from current volume but retains them for peak`() {
        fun run(
            id: String,
            date: LocalDateTime,
            distance: Double,
        ) = RunActivity(id, date, "Run", distance, 1800, 1800, false, null)

        val today = LocalDate(2028, 3, 6)
        val runs =
            listOf(
                run("a", LocalDateTime(2028, 2, 7, 7, 0), 4000.0),
                run("b", LocalDateTime(2028, 2, 14, 7, 0), 8000.0),
                run("c", LocalDateTime(2028, 2, 21, 7, 0), 12000.0),
                run("d", LocalDateTime(2028, 2, 29, 7, 0), 16000.0),
            )
        val injury = CalendarSpan(1, SpanKind.INJURED, LocalDate(2028, 2, 14), LocalDate(2028, 2, 15), "Knee", null)
        val basis = VolumeHistory.basis(runs, today, VolumeUnit.DISTANCE_M, emptyList(), listOf(injury))
        assertEquals((4000.0 + 12000.0 + 16000.0) / 3, basis.currentVolume)
        assertEquals(16000.0, basis.peakWeek)
        assertEquals(16000.0, basis.recentLongestRun)
        assertEquals(true, basis.recentInjury)
    }

    @Test
    fun `zero week overlapping injury is excluded and no runs yields no current volume`() {
        val today = LocalDate(2028, 3, 6)
        val report = InjuryReport(LocalDate(2028, 2, 20), "calf", LocalDate(2028, 2, 21))
        assertEquals(
            true,
            VolumeHistory.leftOut(WeekVolume(LocalDate(2028, 2, 21), 0.0, 0, 0), VolumeUnit.DISTANCE_M, emptyList(), listOf(report), today),
        )
        assertNull(VolumeHistory.currentVolume(emptyList(), today, VolumeUnit.DISTANCE_M, emptyList(), listOf(report)))
    }
}
