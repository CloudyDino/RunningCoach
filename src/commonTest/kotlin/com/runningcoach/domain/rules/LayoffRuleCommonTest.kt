package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WorkoutClassifier
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LayoffRuleCommonTest {
    @Test
    fun `prescribed rest depends on the surrounding planned runs`() {
        val start = LocalDate(2027, 3, 1)
        val today = LocalDate(2027, 3, 5)
        val plan =
            WorkoutClassifier.classify(
                FolderSnapshot(10, "Plan", start),
                listOf(PlanWorkout(1, 10, 0, "Run", null, null), PlanWorkout(2, 10, 4, "Run", null, null)),
                DanielsMethod(),
                null,
            )

        fun run(
            year: Int,
            month: Int,
            day: Int,
        ) = RunActivity("$year-$month-$day", LocalDateTime(year, month, day, 9, 0), "Run", 5000.0, 1800, 1800, false, null)

        val input =
            AnalysisInput(
                today = today,
                plan = plan,
                methodKnown = true,
                runsPerWeek = 3,
                volumeCeiling = null,
                activities = listOf(run(2027, 2, 28), run(2027, 3, 1)),
                activitiesFrom = LocalDate(2027, 2, 28),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                revisable = Revisable.YES,
            )
        assertTrue(LayoffRule.missedStretches(input).isEmpty())
        assertEquals(
            listOf(DateStretch(start, LocalDate(2027, 3, 4))),
            LayoffRule.missedStretches(input.copy(activities = input.activities.take(1))),
        )
    }
}
