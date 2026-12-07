package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LimitedRuleCommonTest {
    @Test
    fun `a limited long run becomes no longer than the largest easy run and past runs are ignored`() {
        val today = LocalDate(2027, 3, 1)

        fun workout(
            id: Long,
            day: Int,
            label: String,
            miles: Double,
        ): PlanWorkout =
            PlanWorkout(
                id,
                10,
                day,
                label,
                null,
                WorkoutDoc(listOf(LeafStep(label, null, miles * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE))),
            )
        val plan =
            WorkoutClassifier.classify(
                FolderSnapshot(10, "Plan", today),
                listOf(workout(1, 0, StepLabels.EASY, 4.0), workout(2, 1, StepLabels.LONG, 8.0)),
                DanielsMethod(),
                null,
            )
        val limited = CalendarSpan(-1, SpanKind.AWAY, today, LocalDate(2027, 3, 2), "", null, Availability.LIMITED)
        val input =
            AnalysisInput(
                today = today,
                plan = plan,
                methodKnown = true,
                runsPerWeek = 2,
                volumeCeiling = null,
                activities = emptyList(),
                activitiesFrom = today,
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                calendarSpans = listOf(limited),
            )
        val draft = LimitedRule.drafts(input).single()
        assertEquals(2L, draft.target?.workout?.id)
        assertEquals(4.0 * METERS_PER_MILE, (assertNotNull(draft.afterSteps).single() as LeafStep).distanceM)
        val suggestion = RulesEngine.analyse(input).single { it.ruleId == RuleIds.LIMITED }
        assertEquals(2L, suggestion.targetWorkoutId)
        assertTrue(!suggestion.writable, "A workout without a description must remain advisory")
        assertTrue(LimitedRule.drafts(input.copy(today = LocalDate(2027, 3, 3))).isEmpty())
    }
}
