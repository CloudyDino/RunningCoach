package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanRevisionCommonTest {
    @Test
    fun `shifted revision rebases retained history by calendar week`() {
        val originalStart = LocalDate(2027, 3, 1)
        val plan = AnalysedPlan(FolderSnapshot(7, "Plan", originalStart), DanielsMethod(), emptyMap(), emptyList())
        val intent =
            PlanIntent(
                downWeekIndexes = setOf(0, 1, 3),
                replacedVolumes = mapOf(0 to 10.0, 1 to 20.0, 3 to 30.0),
                replacedLongestRuns = mapOf(0 to 5.0, 3 to 9.0),
            )

        val rebased =
            PlanRevision.rebase(
                plan,
                intent,
                null,
                null,
                3,
                LocalDate(2027, 3, 22),
                LocalDate(2027, 3, 22),
                LocalDate(2027, 4, 11),
                shiftDays = 14,
            )
        assertEquals(setOf(-1, 0, 2), rebased.downWeekIndexes)
        assertEquals(mapOf(0 to 20.0, 2 to 30.0), rebased.replacedVolumes)
        assertEquals(mapOf(2 to 9.0), rebased.replacedLongestRuns)
        assertEquals(null, rebased.levels)
    }
}
