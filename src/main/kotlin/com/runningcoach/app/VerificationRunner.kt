package com.runningcoach.app

import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VerificationInput
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import java.time.LocalDate

/** Days of calendar events read from today when checking an applied plan's future workouts. */
const val FUTURE_EVENT_DAYS = 366L

/** Reads a just-written folder back from intervals.icu with GET requests only and verifies it. */
class VerificationRunner(
    private val session: AthleteSession,
) {
    /**
     * Verifies the owner's folder [folderId] against what was written; [athleteId]'s (by default the selected athlete's)
     * calendar is read only when the folder is the applied plan. A folder no longer listed fails `workout-count` and
     * skips every other check.
     */
    suspend fun run(
        folderId: Long,
        expectedWorkoutCount: Int,
        method: TrainingMethod?,
        requestedStartDate: LocalDate?,
        raceDate: LocalDate?,
        anchorVdot: Double?,
        scope: VerificationScope,
        athleteId: String = session.selectedAthleteId.value,
    ): VerificationReport {
        val folder = session.ownerFolders().firstOrNull { it.id == folderId } ?: return folderNotFound(folderId)
        val workouts = session.folderWorkouts(folderId)
        val planDto = session.trainingPlan(athleteId)
        val today = session.today(planDto)
        val applied = AppliedPlanRef(planDto.trainingPlanId, planDto.trainingPlanStartDate?.let(LocalDate::parse))
        val futureEvents =
            if (applied.trainingPlanId == folderId) session.events(today, today.plusDays(FUTURE_EVENT_DAYS), athleteId) else null
        return PlanVerifier.verify(
            VerificationInput(
                folder = folder,
                workouts = workouts,
                expectedWorkoutCount = expectedWorkoutCount,
                method = method,
                bands = bandsOrNull(method, anchorVdot),
                appliedPlan = applied,
                requestedStartDate = requestedStartDate,
                raceDate = raceDate,
                futureEvents = futureEvents,
                today = today,
                scope = scope,
            ),
        )
    }

    private fun folderNotFound(folderId: Long): VerificationReport {
        val detail = "folder $folderId not found"
        val skipped =
            listOf(
                CheckNames.START_ALIGNMENT,
                CheckNames.ID_ORDER,
                CheckNames.TITLE,
                CheckNames.DURATION,
                CheckNames.PACE_TARGET,
                CheckNames.LONG_RUN,
                CheckNames.RACE_DATE,
                CheckNames.CALENDAR,
            ).map { CheckResult(it, CheckStatus.SKIPPED, detail) }
        return VerificationReport(listOf(CheckResult(CheckNames.WORKOUT_COUNT, CheckStatus.FAIL, detail)) + skipped)
    }
}
