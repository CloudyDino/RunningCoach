package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class ChangedLongestRunsTest {
    @Test
    fun `keeps the original longest run for each changed week`() {
        val start = LocalDate(2026, 12, 7)
        val runs =
            listOf(
                RevisionRun(1, LocalDate(2026, 12, 7), 3.0),
                RevisionRun(2, LocalDate(2026, 12, 13), 9.0),
                RevisionRun(3, LocalDate(2026, 12, 14), 5.0),
            )
        val ops = listOf(RevisionOp.Remove(1), RevisionOp.Remove(3), RevisionOp.Remove(999))
        assertEquals(mapOf(0 to 10.0, 1 to 5.0, 2 to 4.0), withChangedLongestRuns(mapOf(0 to 10.0, 2 to 4.0), runs, ops, start))
    }
}
