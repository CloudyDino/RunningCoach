package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RaceReadinessCommonTest {
    @Test
    fun `short plan suggests a later race and preserves its weekday`() {
        val signals = ReadinessSignals(6.3 * METERS_PER_MILE, 7.1 * METERS_PER_MILE, 3, null, 26)
        val note =
            RaceReadiness.note(
                HALF_MARATHON_M,
                signals,
                MethodId.DANIELS,
                LocalDate(2027, 3, 10),
                LocalDate(2027, 5, 23),
                goalSet = false,
            )
        assertEquals(10, note.fullWeeks)
        assertEquals(18, note.completion.weeksNeeded)
        assertEquals(LocalDate(2027, 7, 18), note.completion.instead?.earliestRaceDate)
        assertNull(note.performance)
    }

    @Test
    fun `readiness date matches desktop English presentation`() {
        assertEquals("9 Dec 2026", formatReadinessDate(LocalDate(2026, 12, 9)))
        assertEquals("1 Jan 0001", formatReadinessDate(LocalDate(0, 1, 1)))
        assertEquals("1 Jan 0002", formatReadinessDate(LocalDate(-1, 1, 1)))
        assertEquals("1 Jan +10000", formatReadinessDate(LocalDate(10000, 1, 1)))
    }
}
