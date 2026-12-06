package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutSnapshot
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
     * PUT under the owner with the suggestion's after text, then, for the applied plan, the PUT of the workout's one
     * calendar event in place ([writeEvent]), then the read-back. The plan is never re-applied, so a moved or deleted
     * workout stays as it is; the first failed request stops the sequence. Advisory, past-dated (AC 104), or the applied
     * plan's workout without exactly one calendar event, or whose calendar could not be read: NotWritable; inputs changed
     * since [ctx]'s analysis: Stale. Nothing is written in any of these cases.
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
        val today = session.today(pre)
        if (date == null || date < today) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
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
        // The applied plan's calendar is edited in the workout's own event, found before anything is written.
        val event =
            if (pre.trainingPlanId == ctx.folderId) {
                val events =
                    try {
                        workoutEvents(read, workoutId, today, athleteId)
                    } catch (e: IntervalsApiException) {
                        return AcceptResult.NotWritable(EVENTS_UNREAD_REASON)
                    }
                events.singleOrNull() ?: return AcceptResult.NotWritable(eventCountReason(events.size))
            } else {
                null
            }

        val workoutCall = "PUT /athlete/$ownerId/workouts/$workoutId"
        val workout = WrittenObject(WrittenObject.WORKOUT, workoutId.toString())
        try {
            session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = after.text))
        } catch (e: IntervalsApiException) {
            return writeFailure(workoutCall, emptyList(), workout, e)
        }
        event?.let { e -> writeEvent(athleteId, current, after, e)?.let { return it } }
        val written = listOfNotNull(workout, event?.let { WrittenObject(WrittenObject.EVENT, it.id.toString()) })
        // The record follows the written workout before the read-back, so its report neither lists nor is waived by a
        // deviation the edit ends; failing, it does not stop the read-back, and the result says so.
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
                val report =
                    verifier.run(
                        ctx.folderId,
                        ctx.expectedWorkoutCount,
                        ctx.method,
                        ctx.raceDate,
                        VerificationScope.AfterAccept(workoutId, ctx.preEditLongRunFlagged, ctx.preEditStartDate),
                        athleteId,
                    )
                if (report.passed) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                AcceptResult.Failure(call, written, "$call failed after the workout was written (${e.message}).")
            }
        return if (dropped) result else result.withDeviationsUnstored()
    }

    /**
     * [athleteId]'s WORKOUT events from [today] on of [read]'s workout [workoutId]: linked to it, or, without a plan link
     * of their own, mapped to it by the plan record (move SPEC AC 101).
     */
    private suspend fun workoutEvents(
        read: AnalysedRead,
        workoutId: Long,
        today: LocalDate,
        athleteId: String,
    ): List<EventDto> {
        val raw = session.client.getEvents(athleteId, today, today.plusYears(FUTURE_EVENT_YEARS))
        val mapped = MovedEvents.of(read.record, read.folder.id, session.ownerId, athleteId, raw.map(DtoMapping::event))
        return raw.filter {
            it.category == CalendarEvent.WORKOUT &&
                ((it.planFolderId == read.folder.id && it.planWorkoutId == workoutId) || mapped[it.id] == workoutId)
        }
    }

    /**
     * Writes [after] into [event], the applied plan's calendar event of [workout] (as read before its PUT), in place, as
     * MoveService does: the same event, its date, category and plan links kept, the links sent as it holds them. Then
     * reads both back. Once the event PUT fails, either reads back otherwise or the Accept stops, [workout] is restored to
     * its pre-edit text, and [event] too when it may have been written; the failure says what was restored. Null when
     * both read back as written.
     */
    private suspend fun writeEvent(
        athleteId: String,
        workout: PlanWorkout,
        after: WorkoutSnapshot,
        event: EventDto,
    ): AcceptResult.Failure? {
        val call = "PUT /athlete/$athleteId/events/${event.id}"
        val body =
            EventUpdateDto(
                name = after.name,
                description = after.text,
                planFolderId = event.planFolderId,
                planWorkoutId = event.planWorkoutId,
            )
        try {
            try {
                session.client.updateEvent(athleteId, event.id, body)
            } catch (e: IntervalsApiException) {
                return restored(athleteId, workout, event.takeIf { e.mayHaveLanded }, call, "$call failed (${e.message}).")
            }
            val (readCall, what) = readBackMismatch(athleteId, workout, after, event) ?: return null
            return restored(athleteId, workout, event, readCall, "$what did not read back as written.")
        } catch (e: IntervalsApiException) {
            val failed = "${e.method} ${e.path}"
            val written = listOf(WrittenObject(WrittenObject.WORKOUT, "${workout.id}"), WrittenObject(WrittenObject.EVENT, "${event.id}"))
            return AcceptResult.Failure(
                failed,
                written,
                "The workout and its calendar event were written, but $failed failed (${e.message}).",
            )
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call, it restores both before the lock is released.
            val failure = restored(athleteId, workout, event, call, "The Accept stopped (${e::class.simpleName}).")
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
    }

    /** The read-back call and the object, of [workout] then [event], that does not hold [after] as written, or null. */
    private suspend fun readBackMismatch(
        athleteId: String,
        workout: PlanWorkout,
        after: WorkoutSnapshot,
        event: EventDto,
    ): Pair<String, String>? {
        val back = session.folderWorkouts(workout.folderId).firstOrNull { it.id == workout.id }
        if (back?.name != after.name || back.description != after.text) {
            return "GET /athlete/${session.ownerId}/workouts" to "workout ${workout.id}"
        }
        val date = DtoMapping.event(event).date
        val read = session.client.getEvents(athleteId, date, date).firstOrNull { it.id == event.id }
        val kept =
            read?.category == event.category &&
                read.startDateLocal == event.startDateLocal &&
                read.planFolderId == event.planFolderId &&
                read.planWorkoutId == event.planWorkoutId
        return if (kept && read?.name == after.name && read.description == after.text) {
            null
        } else {
            "GET /athlete/$athleteId/events" to "calendar event ${event.id}"
        }
    }

    /**
     * [failedCall] failed as [head] says after [workout]'s PUT: [event], when given, then [workout] restored to what they
     * held before the edit, to the end even once cancelled, as MoveService restores. Whatever could not be restored is
     * listed as written.
     */
    private suspend fun restored(
        athleteId: String,
        workout: PlanWorkout,
        event: EventDto?,
        failedCall: String,
        head: String,
    ): AcceptResult.Failure {
        val ownerId = session.ownerId
        // A body without a description keeps the edited one, so one that had none is restored to an empty one.
        val left =
            withContext(NonCancellable) {
                val eventLeft =
                    event?.takeUnless {
                        val original =
                            EventUpdateDto(
                                name = it.name,
                                description = it.description.orEmpty(),
                                planFolderId = it.planFolderId,
                                planWorkoutId = it.planWorkoutId,
                            )
                        runCatchingApi { session.client.updateEvent(athleteId, it.id, original) } != null
                    }
                val original = WorkoutUpdateDto(workout.name, workout.description.orEmpty())
                val workoutLeft = runCatchingApi { session.client.updateWorkout(ownerId, workout.id, original) } == null
                listOfNotNull(
                    eventLeft?.let { WrittenObject(WrittenObject.EVENT, "${it.id}") },
                    WrittenObject(WrittenObject.WORKOUT, "${workout.id}").takeIf { workoutLeft },
                )
            }
        val restoredOnes = listOfNotNull(event?.let { "calendar event ${it.id}" }, "workout ${workout.id}")
        val message =
            if (left.isEmpty()) {
                "$head Restored ${restoredOnes.joinToString(" and ")} to the text before the edit."
            } else {
                "$head Restoring ${left.joinToString(" and ") { "${it.type} ${it.id}" }} failed, so the workout and its calendar " +
                    "event may disagree; check them in intervals.icu."
            }
        return AcceptResult.Failure(failedCall, left, message)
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

    companion object {
        /** [AcceptResult.NotWritable.reason] for a workout dated before today, or undated (AC 104). */
        const val PAST_WORKOUT_REASON = "workout is dated before today"

        /** [AcceptResult.NotWritable.reason] for the applied plan when the athlete's calendar could not be read. */
        const val EVENTS_UNREAD_REASON = "the athlete's calendar couldn't be read to find this workout's event; try again"

        /** What an Accept says when the workout was written but its accepted deviations could not be dropped (move SPEC AC 152). */
        const val DEVIATIONS_NOT_DROPPED = "Change applied; couldn't update its accepted deviations in the preferences file."

        /** [AcceptResult.NotWritable.reason] for the applied plan's workout with [count] calendar events, not one. */
        fun eventCountReason(count: Int): String {
            val found = if (count == 0) "has no calendar event" else "has $count calendar events"
            return "this workout $found, so the calendar can't be changed with it; check it in intervals.icu"
        }
    }
}
