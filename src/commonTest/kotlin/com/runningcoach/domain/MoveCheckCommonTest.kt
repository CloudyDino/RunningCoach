package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MoveCheckCommonTest {
    @Test
    fun `a swap preserves slots and a completed run blocks changes today`() {
        val start = LocalDate(2027, 3, 1)
        val next = LocalDate(2027, 3, 2)
        val plan =
            WorkoutClassifier.classify(
                FolderSnapshot(10, "Plan", start),
                listOf(PlanWorkout(1, 10, 0, "First", null, null), PlanWorkout(2, 10, 1, "Second", null, null)),
                DanielsMethod(),
                null,
            )
        val input =
            MoveCheckInput(
                plan = plan,
                sourceWorkoutId = 1,
                destination = next,
                today = start,
                timeZoneValid = true,
                completedRunToday = false,
                calendarSpans = emptyList(),
                raceEvents = emptyList(),
                raceDate = null,
                intent = PlanIntent(PlanType.BASE),
                external = false,
                runsPerWeek = 3,
                effectiveCeiling = null,
                basis = ProgressionBasis(),
            )
        val result = MoveCheck.check(input)
        assertEquals(
            listOf(MoveChange(1, 2, "First", start, next), MoveChange(2, 1, "Second", next, start)),
            result.changes,
        )
        assertTrue(MoveCheck.check(input.copy(completedRunToday = true)).hardBlocks.contains(MoveCheck.RAN_TODAY))
        val deletion =
            DeleteCheckInput(plan, 1, start, true, null, PlanIntent(PlanType.BASE), false, 3, null, ProgressionBasis())
        assertTrue(DeleteCheck.check(deletion).hardBlocks.contains(MoveCheck.RAN_TODAY))
        assertEquals(listOf(MoveCheck.NO_TIME_ZONE), MoveCheck.check(input.copy(timeZoneValid = false)).hardBlocks)
    }
}
