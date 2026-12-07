package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QualityRulesCommonTest {
    @Test
    fun `race taper advises repacing interval work only in the three weeks before race week`() {
        val start = LocalDate(2027, 3, 1)
        val race = LocalDate(2027, 3, 29)

        fun interval(
            id: Long,
            day: Int,
        ): PlanWorkout =
            PlanWorkout(
                id,
                10,
                day,
                "Intervals",
                null,
                WorkoutDoc(listOf(LeafStep(StepLabels.I, null, METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE))),
            )
        val plan =
            WorkoutClassifier.classify(
                FolderSnapshot(10, "Plan", start),
                listOf(interval(1, 0), interval(2, 7), interval(3, 28)),
                DanielsMethod(),
                race,
            )
        val input =
            AnalysisInput(
                today = start,
                plan = plan,
                methodKnown = true,
                runsPerWeek = 3,
                volumeCeiling = null,
                activities = emptyList(),
                activitiesFrom = start,
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = race,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                planIntent = PlanIntent(),
            )
        assertEquals(listOf(2L), QualityRules.rule4(input).map { it.target?.workout?.id })
        assertTrue(QualityRules.rule4(input.copy(today = LocalDate(2027, 3, 9))).isEmpty())
    }
}
