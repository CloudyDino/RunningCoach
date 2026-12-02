package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutSnapshot
import kotlinx.coroutines.withContext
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

    /**
     * [failedCall] failed and nothing was written after it; [written] lists what was written before it (AC 100), and
     * [uncertain] what the failed call may still have changed (a transport failure or server error after sending).
     */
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
     * Writes [suggestion]'s edit for [athleteId], by default the selected athlete, under that athlete's write lock: the workout PUT under the owner, then, when
     * [ctx]'s folder is the athlete's applied plan, the apply PUT with the plan id and start date read before the edit
     * (AC 97, 99), so the calendar shows the edited workout, unless a re-read shows another plan or start was applied
     * meanwhile; then verifies the folder read back. Calendar events are never written (AC 98). The first failed
     * request stops the sequence, and a failure after the workout PUT lists what was written. The workout's notes (its
     * non-step description lines) are kept. An advisory suggestion, or one whose workout is undated or dated before
     * today (AC 104), is [AcceptResult.NotWritable]; one whose folder, settings or plan record changed since
     * [ctx]'s analysis is [AcceptResult.Stale]. Nothing is written in either case. Every request goes to [athleteId]
     * even if another athlete is selected meanwhile, so pass the athlete [ctx] was analysed for.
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
        // The edit was built from the inputs as analysed: after any workout was added, removed, moved or edited
        // (notes included), or for a suggestion from another analysis than [ctx], it must not be written.
        val folder = session.ownerFolders().firstOrNull { it.id == ctx.folderId } ?: return AcceptResult.Stale
        val workouts = session.folderWorkouts(folder.id)
        val current = workouts.firstOrNull { it.id == workoutId } ?: return AcceptResult.Stale
        val before = RulesEngine.snapshot(current)
        val unchanged =
            folder.startDate == ctx.preEditStartDate &&
                workouts == ctx.analysedWorkouts &&
                folder.startDate?.plusDays(current.day.toLong()) == date &&
                before.name == suggestion.before?.name &&
                before.text == suggestion.before?.text
        if (!unchanged) return AcceptResult.Stale
        // So are the athlete's settings (ceiling, races, injury reports) and the folder's record (method, race date).
        val prefs = withContext(session.services.ioDispatcher) { session.services.prefs.load() }
        val settings = (prefs.athletes[athleteId] ?: AthleteSettings()).forAccept()
        if (settings != ctx.analysedSettings || prefs.plans[ctx.folderId.toString()] != ctx.analysedRecord) return AcceptResult.Stale

        val workoutCall = "PUT /athlete/$ownerId/workouts/$workoutId"
        val workout = WrittenObject(WrittenObject.WORKOUT, workoutId.toString())
        try {
            val description = withNotes(after.text, current.description)
            session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = description))
        } catch (e: IntervalsApiException) {
            return failure(workoutCall, emptyList(), workout, e)
        }
        val written = mutableListOf(workout)
        // Once the workout is written, every later failure is reported with it rather than thrown past it.
        return try {
            afterWorkoutPut(ctx, workoutId, athleteId, pre, folder, written)
        } catch (e: IntervalsApiException) {
            val call = "${e.method} ${e.path}"
            AcceptResult.Failure(call, written.toList(), "$call failed after the workout was written (${e.message}).")
        }
    }

    private suspend fun afterWorkoutPut(
        ctx: AcceptContext,
        workoutId: Long,
        athleteId: String,
        pre: TrainingPlanDto,
        folder: FolderSnapshot,
        written: MutableList<WrittenObject>,
    ): AcceptResult {
        if (pre.trainingPlanId == ctx.folderId) {
            val applyCall = "PUT /athlete/$athleteId/training-plan"
            // Another client may have applied a different plan since the pre-edit read; re-applying would undo it.
            val current = session.trainingPlan(athleteId)
            if (current.trainingPlanId != pre.trainingPlanId || current.trainingPlanStartDate != pre.trainingPlanStartDate) {
                val message = "$applyCall was not sent (the applied plan changed during the edit)."
                return AcceptResult.Failure(applyCall, written.toList(), message)
            }
            val startDate =
                pre.trainingPlanStartDate?.let(LocalDate::parse)
                    ?: folder.startDate
                    ?: return AcceptResult.Failure(applyCall, written.toList(), "$applyCall was not sent (the plan has no start date).")
            try {
                session.client.applyTrainingPlan(athleteId, ctx.folderId, startDate)
            } catch (e: IntervalsApiException) {
                return failure(applyCall, written.toList(), WrittenObject(WrittenObject.TRAINING_PLAN, athleteId), e)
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
        val list = written.toList()
        return if (report.passed) AcceptResult.Success(list, report) else AcceptResult.VerificationFailed(list, report)
    }

    /**
     * [call] failed with [e] after [written]: [target] counts as written when the call answered 2xx, and as uncertain
     * when it may have reached the server before failing.
     */
    private fun failure(
        call: String,
        written: List<WrittenObject>,
        target: WrittenObject,
        e: IntervalsApiException,
    ): AcceptResult.Failure =
        when {
            e.answeredSuccess -> AcceptResult.Failure(call, written + target, "$call failed (${e.message}).")
            e.mayHaveLanded ->
                AcceptResult.Failure(call, written, "$call failed (${e.message}); it may still have been applied.", listOf(target))
            else -> AcceptResult.Failure(call, written, "$call failed (${e.message}).")
        }

    /**
     * [steps] as the new description, keeping every line of [description] that is not a step (a note, such as an
     * easy run's heart-rate instruction): notes before the first step stay before the steps, the rest follow them.
     */
    private fun withNotes(
        steps: String,
        description: String?,
    ): String {
        val lines = description.orEmpty().lines()
        val firstStep = lines.indexOfFirst(::isStepLine).let { if (it < 0) lines.size else it }
        val notesBefore = lines.take(firstStep).filter { it.isNotBlank() }
        val notesAfter = lines.drop(firstStep).filter { it.isNotBlank() && !isStepLine(it) }
        return listOf(notesBefore, listOf(steps), notesAfter)
            .filter { it.isNotEmpty() }
            .joinToString("\n\n") { it.joinToString("\n") }
    }

    private fun isStepLine(line: String): Boolean = line.trimStart().startsWith("-") || REPEAT_HEADER.matches(line.trim())

    companion object {
        /** [AcceptResult.NotWritable.reason] for a workout dated before today, or undated (AC 104). */
        const val PAST_WORKOUT_REASON = "workout is dated before today"

        private val REPEAT_HEADER = Regex("""\d+x""")
    }
}
