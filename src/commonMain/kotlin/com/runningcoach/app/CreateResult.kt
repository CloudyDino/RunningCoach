package com.runningcoach.app

import com.runningcoach.domain.VerificationReport
import kotlinx.datetime.LocalDate

/**
 * The applied plan being replaced and its planned workouts dated [deleteFrom] or later: today, or tomorrow when the
 * athlete has already run today and has a workout planned today, which stays. [deleteFrom] is null when the athlete's
 * time zone is unknown; nothing is counted or deleted then.
 */
data class ReplaceInfo(
    val currentPlanName: String,
    val futureWorkoutEventCount: Int,
    val deleteFrom: LocalDate?,
)

sealed interface CreateResult {
    /**
     * Every write succeeded: the folder [folderId], named [folderName], and its workouts; [report] verifies the folder.
     * [deleteFailure] says how many replaced workouts were left on the calendar when deleting them failed.
     */
    data class Success(
        val folderId: Long,
        val workoutIds: List<Long>,
        val applied: Boolean,
        val report: VerificationReport,
        val deleteFailure: String? = null,
        val folderName: String,
    ) : CreateResult

    /** Applying needs confirmation to replace [info]'s plan; nothing was written. Confirm by writing again with [token]. */
    data class NeedsReplaceConfirmation(
        val info: ReplaceInfo,
        val token: ReplaceToken,
    ) : CreateResult

    /** A folder already has [name]; nothing was written. */
    data class FolderExists(
        val name: String,
    ) : CreateResult

    /**
     * [failedCall] failed and nothing was written after it; [message] lists what was created before it.
     * [newDay] means the day changed or today's run was done since a revision was proposed, so it must be proposed again.
     * [pendingWriteId] (browser only) names a plan write left unfinished, whose last request may still arrive: it stays
     * reserved until [PlanWriter.resume] finishes it or the user [PlanWriter.abandon]s it after checking intervals.icu.
     */
    data class Failure(
        val failedCall: String,
        val message: String,
        val newDay: Boolean = false,
        val pendingWriteId: String? = null,
    ) : CreateResult

    /** Another write for the selected athlete was in flight; nothing was sent. */
    data object Busy : CreateResult
}
