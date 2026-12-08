package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class VolumeRulesCommonTest {
    @Test
    fun `only current and future weeks receive ceiling cuts`() {
        val start = LocalDate(2027, 3, 1)

        fun run(
            id: Long,
            day: Int,
        ): PlanWorkout =
            PlanWorkout(
                id,
                10,
                day,
                "Easy",
                null,
                WorkoutDoc(listOf(LeafStep(StepLabels.EASY, null, 10.0 * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE))),
            )
        val plan =
            WorkoutClassifier.classify(
                FolderSnapshot(10, "Plan", start),
                listOf(run(1, 0), run(2, 7)),
                DanielsMethod(),
                null,
            )
        val input =
            AnalysisInput(
                today = LocalDate(2027, 3, 8),
                plan = plan,
                methodKnown = true,
                runsPerWeek = 3,
                volumeCeiling = 8.0 * METERS_PER_MILE,
                activities = emptyList(),
                activitiesFrom = start,
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
            )
        val drafts = VolumeRules.rule1(input)
        assertEquals(listOf(LocalDate(2027, 3, 8)), drafts.map { it.date })
        assertEquals(listOf(2L), drafts.flatMap { it.edits }.map { it.run.workout.id })
    }
}
