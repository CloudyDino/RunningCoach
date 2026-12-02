package com.runningcoach.app

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.VerificationReport

/** Whether a new plan is only written to the owner's library or also applied to the selected athlete's calendar. */
enum class CreateMode { CREATE_ONLY, CREATE_AND_APPLY }

/** The plan applying a new one would replace, and how many of its workouts are on the calendar from today on (AC 89, 91). */
data class ReplaceInfo(
    val currentPlanId: Long,
    val currentPlanName: String,
    val futureWorkoutEventCount: Int,
)

sealed interface CreateResult {
    /** Every write succeeded; [report] verifies the folder read back afterwards (AC 92). */
    data class Success(
        val folderId: Long,
        val workoutIds: List<Long>,
        val applied: Boolean,
        val written: List<WrittenObject>,
        val report: VerificationReport,
    ) : CreateResult

    /** Applying needs the user's go-ahead to replace [info]'s plan; nothing was written (AC 89). */
    data class NeedsReplaceConfirmation(
        val info: ReplaceInfo,
    ) : CreateResult

    /** The owner already has a folder named exactly [name]; nothing was written (AC 86). */
    data class FolderExists(
        val name: String,
    ) : CreateResult

    /** [failedCall] failed and nothing was written after it; [createdFolderId] and [createdWorkoutIds] remain (AC 93). */
    data class Failure(
        val failedCall: String,
        val createdFolderId: Long?,
        val createdWorkoutIds: List<Long>,
        val message: String,
    ) : CreateResult

    /** Another write for the selected athlete was in flight; nothing was sent. */
    data object Busy : CreateResult
}

/** Writes a generated plan to intervals.icu: a folder and its workouts under the owner, optionally applied to the selected athlete. */
class PlanWriter(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /** The selected athlete's applied plan, or null when none is applied. */
    private suspend fun replaceInfo(): ReplaceInfo? {
        val dto = session.trainingPlan()
        val planId = dto.trainingPlanId ?: return null
        val today = session.today(dto)
        val futureCount =
            session.events(today, today.plusDays(FUTURE_EVENT_DAYS)).count {
                it.category == CalendarEvent.WORKOUT && it.planFolderId == planId && it.date >= today
            }
        return ReplaceInfo(planId, dto.trainingPlan?.name ?: "plan $planId", futureCount)
    }
}
