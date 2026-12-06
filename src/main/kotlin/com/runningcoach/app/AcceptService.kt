package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutSnapshot
import java.time.DayOfWeek
import java.time.LocalDate

sealed interface AcceptResult {
    /**
     * The edit was written and the folder read back passed every check; [written] lists each changed object (AC 102).
     * [warning] says what of the app's own record could not be updated after it.
     */
    data class Success(
        val written: List<WrittenObject>,
        val report: VerificationReport,
        val warning: String? = null,
    ) : AcceptResult

    /** The edit was written but the folder read back failed [failingChecks]; nothing was written after (AC 103). */
    data class VerificationFailed(
        val written: List<WrittenObject>,
        val report: VerificationReport,
        val warning: String? = null,
    ) : AcceptResult {
        val failingChecks: List<String> get() = report.failing.map { it.name }
    }

    /** [failedCall] failed; [written] lists what was written before it (AC 100), [uncertain] what it may still have changed. */
    data class Failure(
        val failedCall: String,
        val written: List<WrittenObject>,
        val message: String,
        val uncertain: List<WrittenObject> = emptyList(),
    ) : AcceptResult

    /** The suggestion cannot be written, for [reason]; no request was sent. */
    data class NotWritable(
        val reason: String,
    ) : AcceptResult

    /** Another write for the selected athlete was in flight; nothing was sent (AC 101). */
    data object Busy : AcceptResult

    /** The folder changed since the analysis the suggestion came from; nothing was written, and it must be analysed again. */
    data object Stale : AcceptResult
}

/** Writes an accepted suggestion back to its plan workout in the owner's library and verifies the folder afterwards. */
class AcceptService(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /**
     * Writes [suggestion]'s edit for [athleteId] (the athlete [ctx] was analysed for) under its write lock: the workout
     * PUT under the owner with the suggestion's after text, then, for the applied plan, the apply PUT with the pre-edit
     * plan id and applied start date unless another was applied meanwhile (AC 97, 99), then the read-back. Events are
     * never written (AC 98); the first failed request stops the sequence. Advisory, past-dated, the applied plan with
     * no Monday applied start to re-apply it from (AC 104), or one whose record holds a moved workout or event (move SPEC
     * AC 135) or a deleted workout (availability SPEC-6): NotWritable; inputs changed since [ctx]'s analysis: Stale.
     * Nothing is written in any of these cases.
     */
    suspend fun accept(
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String = session.selectedAthleteId.value,
    ): AcceptResult {
        if (!suggestion.writable) return AcceptResult.NotWritable("the suggestion is advisory only")
        val after = suggestion.after
        val workoutId = suggestion.targetWorkoutId
        if (after == null || workoutId == null) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) { acceptExclusive(suggestion, after, workoutId, ctx, athleteId) }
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
        // An edit built from inputs that changed since [ctx]'s analysis (any workout, notes included, the athlete's settings
        // or the folder's record) must not be written, nor one whose workout no longer reads as the suggestion saw it.
        val read = session.analysedFolder(ctx, athleteId) ?: return AcceptResult.Stale
        val current = read.workouts.firstOrNull { it.id == workoutId } ?: return AcceptResult.Stale
        val before = RulesEngine.snapshot(current)
        val unchanged =
            read.folder.startDate?.plusDays(current.day.toLong()) == date &&
                before.name == suggestion.before?.name &&
                before.text == suggestion.before?.text
        if (!unchanged) return AcceptResult.Stale
        // The applied plan is re-applied from the start it is applied at, so the edit never moves its calendar; without
        // a Monday applied start there is no start to re-apply it from that is not a guess (docs/DOMAIN.md).
        val appliedStart =
            if (pre.trainingPlanId == ctx.folderId) {
                pre.trainingPlanStartDate
                    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    ?.takeIf { it.dayOfWeek == DayOfWeek.MONDAY }
                    ?: return AcceptResult.NotWritable(noMondayAppliedStartReason(pre.trainingPlanStartDate))
            } else {
                null
            }
        // Re-applying a plan whose workouts were moved by hand could add their events again (move SPEC AC 135, 153), and one
        // with a deleted workout could bring it back (availability SPEC-6).
        if (appliedStart != null && read.record?.let { it.movedWorkouts.isNotEmpty() || it.movedEvents.isNotEmpty() } == true) {
            return AcceptResult.NotWritable(MOVED_PLAN_REASON)
        }
        if (appliedStart != null && read.record?.deletedWorkouts?.isNotEmpty() == true) {
            return AcceptResult.NotWritable(PLAN_DELETION_REASON)
        }

        val workoutCall = "PUT /athlete/$ownerId/workouts/$workoutId"
        val workout = WrittenObject(WrittenObject.WORKOUT, workoutId.toString())
        try {
            session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = after.text))
        } catch (e: IntervalsApiException) {
            return writeFailure(workoutCall, emptyList(), workout, e)
        }
        val written = mutableListOf(workout)
        // The record follows the written workout before the read-back, so its report neither lists nor is waived by a
        // deviation the edit ends; failing, it stops neither the re-apply nor the read-back, and the result says so.
        val dropped =
            try {
                dropDeviations(ctx, workoutId)
                true
            } catch (e: PreferencesException) {
                session.services.logger("Accepted deviations of workout $workoutId not dropped: ${e.message}")
                false
            }
        // Once the workout is written, every later failure is reported with it rather than thrown past it.
        val result =
            try {
                afterWorkoutPut(ctx, workoutId, athleteId, pre, appliedStart, written)
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                AcceptResult.Failure(call, written.toList(), "$call failed after the workout was written (${e.message}).")
            }
        return if (dropped) result else result.withDeviationsUnstored()
    }

    /** This result once the edited workout's accepted deviations could not be dropped from its plan record. */
    private fun AcceptResult.withDeviationsUnstored(): AcceptResult =
        when (this) {
            is AcceptResult.Success -> copy(warning = DEVIATIONS_NOT_DROPPED)
            is AcceptResult.VerificationFailed -> copy(warning = DEVIATIONS_NOT_DROPPED)
            is AcceptResult.Failure -> copy(message = "$message $DEVIATIONS_NOT_DROPPED")
            else -> this
        }

    /**
     * Removes from [ctx]'s plan record the deviations that involve workout [workoutId], as their slot or a target of their
     * rule, whose session the edit just written changed (move SPEC AC 152); the file is not touched when it holds none.
     */
    private suspend fun dropDeviations(
        ctx: AcceptContext,
        workoutId: Long,
    ) {
        val involves = { d: AcceptedDeviationRecord -> d.workoutId == workoutId || workoutId in d.targets }
        if (ctx.analysedRecord
                ?.acceptedDeviations
                .orEmpty()
                .none(involves)
        ) {
            return
        }
        val key = ctx.folderId.toString()
        session.services.prefsIo("write") { store ->
            store.update { p ->
                val record = p.plans[key] ?: return@update p
                p.copy(plans = p.plans + (key to record.copy(acceptedDeviations = record.acceptedDeviations.filterNot(involves))))
            }
        }
    }

    /** The re-apply, when [appliedStart], the applied plan's start, is set, then the read-back. */
    private suspend fun afterWorkoutPut(
        ctx: AcceptContext,
        workoutId: Long,
        athleteId: String,
        pre: TrainingPlanDto,
        appliedStart: LocalDate?,
        written: MutableList<WrittenObject>,
    ): AcceptResult {
        if (appliedStart != null) {
            val applyCall = "PUT /athlete/$athleteId/training-plan"
            // Another client may have applied a different plan since the pre-edit read; re-applying would undo it.
            val current = session.trainingPlan(athleteId)
            if (current.trainingPlanId != pre.trainingPlanId || current.trainingPlanStartDate != pre.trainingPlanStartDate) {
                val message = "$applyCall was not sent (the applied plan changed during the edit)."
                return AcceptResult.Failure(applyCall, written.toList(), message)
            }
            try {
                session.client.applyTrainingPlan(athleteId, ctx.folderId, appliedStart)
            } catch (e: IntervalsApiException) {
                return writeFailure(applyCall, written.toList(), WrittenObject(WrittenObject.TRAINING_PLAN, athleteId), e)
            }
            written += WrittenObject(WrittenObject.TRAINING_PLAN, athleteId)
        }

        val report =
            verifier.run(
                ctx.folderId,
                ctx.expectedWorkoutCount,
                ctx.method,
                ctx.raceDate,
                VerificationScope.AfterAccept(workoutId, ctx.preEditLongRunFlagged, ctx.preEditStartDate),
                athleteId,
            )
        val list = written.toList()
        return if (report.passed) AcceptResult.Success(list, report) else AcceptResult.VerificationFailed(list, report)
    }

    companion object {
        /** [AcceptResult.NotWritable.reason] for a workout dated before today, or undated (AC 104). */
        const val PAST_WORKOUT_REASON = "workout is dated before today"

        /** [AcceptResult.NotWritable.reason] for the applied plan once a workout of it was moved (move SPEC AC 135). */
        const val MOVED_PLAN_REASON =
            "this plan has manually moved workouts, so re-applying it could duplicate calendar events; move it in intervals.icu or " +
                "replace the plan"

        /** Why an Accept on the applied plan is refused once a workout of it was deleted (availability SPEC-6). */
        const val PLAN_DELETION_REASON = "this plan has a deleted workout, so re-applying it could bring it back; replace the plan instead"

        /** What an Accept says when the workout was written but its accepted deviations could not be dropped (move SPEC AC 152). */
        const val DEVIATIONS_NOT_DROPPED = "Change applied; couldn't update its accepted deviations in the preferences file."

        /** [AcceptResult.NotWritable.reason] for the applied plan when its applied start, [applied], is missing or not a Monday. */
        fun noMondayAppliedStartReason(applied: String?): String {
            val start = if (applied == null) "has no start date" else "starts on $applied, not a Monday"
            return "the applied plan $start, so re-applying it after the edit could move its workouts; apply it from a " +
                "Monday in intervals.icu, then analyse again"
        }
    }
}
