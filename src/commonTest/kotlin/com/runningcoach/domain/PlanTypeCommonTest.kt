package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class PlanTypeCommonTest {
    @Test
    fun raceBuildWeeksExcludeTaperAndRaceWeek() {
        assertEquals(9, PlanType.RACE.buildWeeks(fullWeeks = 12, taperWeeks = 2))
        assertEquals(0, PlanType.RACE.buildWeeks(fullWeeks = 2, taperWeeks = 2))
    }

    @Test
    fun baseQualitySessionsAreCappedAndRecoveryHasNone() {
        assertEquals(1, PlanType.BASE.sessionsPerWeek(methodMost = 2))
        assertEquals(0, PlanType.POST_RACE.sessionsPerWeek(methodMost = 2))
    }
}
