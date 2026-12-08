package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.VolumeUnit
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanRecordAnalysisTest {
    private val plan =
        PlanRecord(folderId = 1, ownerId = "owner", athleteId = "athlete", method = "unknown")

    @Test
    fun `revision requires a matching owner and athlete and an applied plan`() {
        assertEquals(Revisable.NOT_BUILT_HERE, revisable(null, true, "athlete", "owner"))
        assertEquals(Revisable.NOT_APPLIED, revisable(plan, false, "athlete", "owner"))
        assertEquals(Revisable.OTHER_ATHLETE, revisable(plan, true, "other", "owner"))
        assertEquals(Revisable.OTHER_ATHLETE, revisable(plan, true, "athlete", "other"))
        assertEquals(Revisable.YES, revisable(plan, true, "athlete", "owner"))
    }

    @Test
    fun `legacy records preserve units and realignment eligibility`() {
        assertEquals(DistanceUnit.MI, plan.planUnit)
        assertEquals(true, plan.walksCountedIn)
        assertNull(plan.realignInput)
        assertNull(plan.copy(origin = PlanOrigin.EXTERNAL).realignInput)
        assertNull(plan.copy(runDays = listOf("MONDAY"), longRunDay = "MONDAY").realignInput)
        assertEquals(1, runsPerWeek(plan.copy(runsPerWeek = 0), null))
    }

    @Test
    fun `built ceiling takes precedence only for generated plans`() {
        val settings = AthleteSettings(volumeCeilingMeters = 20000.0)
        assertEquals(30000.0, planCeiling(settings, VolumeUnit.DISTANCE_M, null, false, plan.copy(peakCeiling = 30000.0), true))
        assertEquals(
            20000.0,
            planCeiling(settings, VolumeUnit.DISTANCE_M, null, false, plan.copy(peakCeiling = 30000.0, origin = PlanOrigin.EXTERNAL), true),
        )
    }

    @Test
    fun `shared plan ceiling overrides legacy local ceiling and an explicit clear uses the built peak`() {
        val settings = AthleteSettings(volumeCeilingMeters = 20000.0)
        val shared = plan.copy(peakCeiling = 30000.0, volumeCeilingMeters = 15000.0, volumeCeilingMetersConfigured = true)
        val appliedPlan = AnalysedPlan(FolderSnapshot(1, "plan", LocalDate(2026, 12, 7)), DanielsMethod(), emptyMap(), emptyList())
        assertEquals(15000.0, planCeiling(settings, VolumeUnit.DISTANCE_M, appliedPlan, true, shared))
        assertEquals(
            30000.0,
            planCeiling(settings, VolumeUnit.DISTANCE_M, appliedPlan, true, shared.copy(volumeCeilingMeters = null)),
        )
        assertEquals(
            20000.0,
            planCeiling(settings, VolumeUnit.DISTANCE_M, appliedPlan, true, plan.copy(peakCeiling = 30000.0)),
            "older plans keep their previous local override until a shared setting is written",
        )
    }

    @Test
    fun `recorded deletions are never restored from an unchanged remote folder`() {
        val folder = FolderSnapshot(1, "plan", LocalDate(2026, 12, 7))
        val workouts =
            listOf(
                PlanWorkout(10, 1, 0, "Easy", null, null),
                PlanWorkout(11, 1, 1, "Easy", null, null),
            )
        val deletion = DeletedWorkoutRecord("2026-12-07", "athlete", 100, DeletionState.EVENT_REMOVED)
        val result = classifyPlan(folder, workouts, plan.copy(deletedWorkouts = mapOf(10L to deletion)))
        assertEquals(listOf(11L), result.workouts.map { it.workout.id })
    }
}
