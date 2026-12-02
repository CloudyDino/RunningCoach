package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutSnapshot
import java.time.LocalDate

sealed interface AcceptResult {
    /** The edit was written and the folder read back passed every check; [written] lists each changed object (AC 102). */
    data class Success(
        val written: List<WrittenObject>,
        val report: VerificationReport,
    ) : AcceptResult

    /** The edit was written but the folder read back failed [failingChecks]; nothing was written after (AC 103). */
    data class VerificationFailed(
        val written: List<WrittenObject>,
        val report: VerificationReport,
    ) : AcceptResult {
        val failingChecks: List<String> get() = report.failing.map { it.name }
    }

    /** [failedCall] failed and nothing was written after it; [written] lists what was written before it (AC 100). */
    data class Failure(
        val failedCall: String,
        val written: List<WrittenObject>,
        val message: String,
    ) : AcceptResult

    /** The suggestion cannot be written, for [reason]; no request was sent. */
    data class NotWritable(
        val reason: String,
    ) : AcceptResult

    /** Another write for the selected athlete was in flight; nothing was sent (AC 101). */
    data object Busy : AcceptResult
}

/** Writes an accepted suggestion back to its plan workout in the owner's library and verifies the folder afterwards. */
class AcceptService(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /**
     * Writes [suggestion]'s edit under the selected athlete's write lock: the workout PUT under the owner, then, when
     * [ctx]'s folder is the athlete's applied plan, the apply PUT with the plan id and start date read before the edit
     * (AC 97, 99), so the calendar shows the edited workout, unless a re-read shows another plan or start was applied
     * meanwhile; then verifies the folder read back. Calendar events are
     * never written (AC 98). The first failed write stops the sequence. An advisory suggestion, or one whose workout is
     * undated or dated before today, is [AcceptResult.NotWritable] and nothing is written (AC 104).
     */
    suspend fun accept(
        suggestion: Suggestion,
        ctx: AcceptContext,
    ): AcceptResult {
        if (!suggestion.writable) return AcceptResult.NotWritable("the suggestion is advisory only")
        val after = suggestion.after
        val workoutId = suggestion.targetWorkoutId
        if (after == null || workoutId == null) return AcceptResult.NotWritable("the suggestion has no workout edit")
        val athleteId = session.selectedAthleteId.value
        val outcome = session.writes.runExclusive(athleteId) { acceptExclusive(suggestion, after, workoutId, ctx, athleteId) }
        return when (outcome) {
            is Exclusive.Ran -> outcome.value
            Exclusive.Busy -> AcceptResult.Busy
        }
    }

    private suspend fun acceptExclusive(
        suggestion: Suggestion,
        after: WorkoutSnapshot,
        workoutId: Long,
        ctx: AcceptContext,
        athleteId: String,
    ): AcceptResult {
        val ownerId = session.ownerId
        val pre = session.trainingPlan(athleteId)
        // Checked under the lock, so a Busy accept sends nothing; today reuses the pre-edit read.
        val date = suggestion.targetDate
        if (date == null || date < session.today(pre)) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)

        val workoutCall = "PUT /athlete/$ownerId/workouts/$workoutId"
        try {
            session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = after.text))
        } catch (e: IntervalsApiException) {
            return AcceptResult.Failure(workoutCall, emptyList(), "$workoutCall failed (${e.message}).")
        }
        val written = mutableListOf(WrittenObject(WrittenObject.WORKOUT, workoutId.toString()))

        if (pre.trainingPlanId == ctx.folderId) {
            val applyCall = "PUT /athlete/$athleteId/training-plan"
            // Another client may have applied a different plan since the pre-edit read; re-applying would undo it.
            val current = session.trainingPlan(athleteId)
            if (current.trainingPlanId != pre.trainingPlanId || current.trainingPlanStartDate != pre.trainingPlanStartDate) {
                return AcceptResult.Failure(applyCall, written, "$applyCall was not sent (the applied plan changed during the edit).")
            }
            val startDate =
                pre.trainingPlanStartDate?.let(LocalDate::parse)
                    ?: session.ownerFolders().firstOrNull { it.id == ctx.folderId }?.startDate
                    ?: return AcceptResult.Failure(applyCall, written, "$applyCall was not sent (the plan has no start date).")
            try {
                session.client.applyTrainingPlan(athleteId, ctx.folderId, startDate)
            } catch (e: IntervalsApiException) {
                return AcceptResult.Failure(applyCall, written, "$applyCall failed (${e.message}).")
            }
            written += WrittenObject(WrittenObject.TRAINING_PLAN, athleteId)
        }

        val report =
            verifier.run(
                ctx.folderId,
                ctx.expectedWorkoutCount,
                ctx.method,
                null,
                ctx.raceDate,
                ctx.anchorVdot,
                VerificationScope.AfterAccept(workoutId, ctx.preEditLongRunFlagged, ctx.preEditStartDate),
                athleteId,
            )
        return if (report.passed) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
    }

    companion object {
        /** [AcceptResult.NotWritable.reason] for a workout dated before today, or undated (AC 104). */
        const val PAST_WORKOUT_REASON = "workout is dated before today"
    }
}
