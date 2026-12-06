package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PostRaceCommonTest {
    @Test
    fun recoveryDatesCrossLeapDayAndYearBoundaries() {
        assertEquals(LocalDate(2024, 3, 5), PostRace.lastRecoveryDay(LocalDate(2024, 2, 27), FIVE_K_M))
        assertEquals(LocalDate(2027, 1, 24), PostRace.lastRecoveryDay(LocalDate(2026, 12, 20), MARATHON_M))
    }

    @Test
    fun recoverySharesAndRunLimitsFollowRaceDistance() {
        assertNull(PostRace.share(HALF_MARATHON_M, 5))
        assertEquals(0.5, PostRace.share(HALF_MARATHON_M, 6))
        assertEquals(0.75, PostRace.share(HALF_MARATHON_M, 13))
        assertEquals(1.0, PostRace.share(HALF_MARATHON_M, 20))
        assertNull(PostRace.share(HALF_MARATHON_M, 36))
        assertEquals(listOf(3, 3, 4, 4, 5), (1..5).map { PostRace.maxRuns(MARATHON_M, it) })
        assertNull(PostRace.maxRuns(MARATHON_M, 6))
    }
}
