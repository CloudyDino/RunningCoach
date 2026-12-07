package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.leaves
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

    /**
     * [failedCall] failed; [written] lists what was written before it and left so (AC 100), [uncertain] what it may still
     * have changed, and [restored] what it wrote and then put back as it was.
     */
    data class Failure(
        val failedCall: String,
        val written: List<WrittenObject>,
        val message: String,
        val uncertain: List<WrittenObject> = emptyList(),
        val restored: List<WrittenObject> = emptyList(),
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
     * calendar event in place ([writeInPlace]), then the read-back. The plan is never re-applied, so a moved or deleted
     * workout stays as it is; the first failed request stops the sequence. Advisory, past-dated (AC 104), or, on the
     * applied plan, a workout without exactly one calendar event, whose calendar could not be read, whose event no longer
     * holds its name and text, or that could not be restored exactly: NotWritable; inputs changed since [ctx]'s analysis:
     * Stale. Nothing is written in any of these cases.
     */
    suspend fun accept(
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String = session.selectedAthleteId.value,
    ): AcceptResult {
        if (!suggestion.writable) return AcceptResult.NotWritable("the suggestion is advisory only")
        if (suggestion.action == SuggestionAction.TrimWeek) return acceptWeek(suggestion, ctx, athleteId)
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
        // The applied plan's calendar is edited in the workout's own event, found before anything is written. Both are
        // restored to [before] on failure, so a workout of steps alone whose text would not read back as the same steps is
        // refused, and so is an event changed apart from its workout, whose own edit the Accept would overwrite unseen.
        val event =
            if (pre.trainingPlanId == ctx.folderId) {
                if (!restorable(current, before)) return AcceptResult.NotWritable(UNRESTORABLE_REASON)
                val events =
                    try {
                        workoutEvents(read, workoutId, today, athleteId)
                    } catch (e: IntervalsApiException) {
                        return AcceptResult.NotWritable(EVENTS_UNREAD_REASON)
                    }
                val found = events.singleOrNull() ?: return AcceptResult.NotWritable(eventCountReason(events.size))
                if (!found.holds(before, current)) return AcceptResult.NotWritable(EVENT_CHANGED_REASON)
                found
            } else {
                null
            }

        val workout = WrittenObject(WrittenObject.WORKOUT, workoutId.toString())
        if (event == null) {
            try {
                session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = after.text))
            } catch (e: IntervalsApiException) {
                return writeFailure("PUT /athlete/$ownerId/workouts/$workoutId", emptyList(), workout, e)
            }
        } else {
            var unverified = false
            val failure = writeInPlace(InPlaceEdit(athleteId, pre, current, before, after, event)) { unverified = true }
            // Written but not read back: its deviations end with the edit all the same (move SPEC AC 152).
            if (failure != null) return if (unverified) failure.withDeviationsDropped(ctx, listOf(workoutId)) else failure
        }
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
                        VerificationScope.AfterAccept(setOf(workoutId), ctx.preEditLongRunFlagged, ctx.preEditStartDate),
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
     * Writes [suggestion]'s edit of a calendar workout that is not part of a plan (DOMAIN "Calendar workouts") for
     * [athleteId], the athlete [check] was analysed for, under the athlete's write lock: one PUT of that calendar event's
     * name and description, nothing else; no plan, folder or workout is created or changed. The event is read again first
     * and is written only while it is still a run WORKOUT on its day with no plan link and the name and text the
     * suggestion showed, else Stale, as are settings changed since the analysis; then it is read back, and a PUT that
     * failed after it may have landed, a read-back that differs, or a stop restores the name and text it had, only while
     * the event still holds the edit, as the plan's in-place Accept restores. Advisory, not a calendar edit, or
     * past-dated: NotWritable; nothing is sent.
     */
    suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String = session.selectedAthleteId.value,
    ): AcceptResult {
        if (suggestion.writable && suggestion.action == SuggestionAction.TrimWeek) return acceptCalendarWeek(suggestion, check, athleteId)
        if (!suggestion.writable || suggestion.action != SuggestionAction.CalendarEdit) {
            return AcceptResult.NotWritable("the suggestion is advisory only")
        }
        val before = suggestion.before
        val after = suggestion.after
        val eventId = suggestion.targetWorkoutId
        val date = suggestion.targetDate
        if (before == null || after == null || eventId == null || date == null) {
            return AcceptResult.NotWritable("the suggestion has no workout edit")
        }
        val edit = CalendarEventEdit(athleteId, eventId, date, before, after)
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) { acceptCalendarExclusive(edit, check) }
    }

    private suspend fun acceptCalendarExclusive(
        edit: CalendarEventEdit,
        check: CalendarCheck,
    ): AcceptResult {
        val athleteId = edit.athleteId
        if (edit.date < session.today(session.trainingPlan(athleteId))) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        val settings =
            session.services
                .prefsIo("read") { it.load() }
                .settings(athleteId)
                .forAccept()
        if (settings != check.analysedSettings) return AcceptResult.Stale
        val read =
            try {
                calendarEventNow(edit)
            } catch (e: IntervalsApiException) {
                return AcceptResult.NotWritable(CALENDAR_UNREAD_REASON)
            }
        // The event as the suggestion showed it, so an edit made in intervals.icu since is never overwritten unseen.
        if (read == null || !read.isLooseRun() || read.name.orEmpty() != edit.before.name || read.description != edit.before.text) {
            return AcceptResult.Stale
        }
        val call = "PUT /athlete/$athleteId/events/${edit.eventId}"
        val event = WrittenObject(WrittenObject.EVENT, "${edit.eventId}")
        try {
            try {
                session.client.updateEvent(athleteId, edit.eventId, edit.body(edit.after))
            } catch (e: IntervalsApiException) {
                if (!e.mayHaveLanded) return writeFailure(call, emptyList(), event, e)
                return restoredCalendar(edit, call, "$call failed (${e.message}).")
            }
            val readCall = "GET /athlete/$athleteId/events"
            val back =
                try {
                    calendarEventNow(edit)
                } catch (e: IntervalsApiException) {
                    return AcceptResult.Failure(
                        readCall,
                        listOf(event),
                        "The calendar workout was written, but $readCall failed (${e.message}), so it is unverified.",
                    )
                }
            if (back != null && back.isLooseRun() && back.holds(edit.after)) {
                return AcceptResult.Success(listOf(event), VerificationReport(listOf(CALENDAR_READ_BACK)))
            }
            return restoredCalendar(edit, readCall, "Calendar event ${edit.eventId} did not read back as written.")
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call, it restores what it may have written before the lock goes.
            val failure = restoredCalendar(edit, call, "The Accept stopped (${e::class.simpleName}).")
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
    }

    /** [edit]'s calendar event as the athlete's calendar holds it now on its date, or null when it is not there. */
    private suspend fun calendarEventNow(edit: CalendarEventEdit): EventDto? =
        session.client.getEvents(edit.athleteId, edit.date, edit.date).firstOrNull { it.id == edit.eventId }

    /**
     * [failedCall] failed as [head] says after [edit]'s PUT may have landed: the event, read first, is restored to its
     * name and text before the edit only while it holds the edit, to the end even once cancelled; one changed since, or
     * whose restore failed, is listed as written, and one that could not be read as uncertain.
     */
    private suspend fun restoredCalendar(
        edit: CalendarEventEdit,
        failedCall: String,
        head: String,
    ): AcceptResult.Failure = restoredCalendar(listOf(edit), failedCall, head)

    /**
     * [restoredCalendar] for each of [sent], the last sent first: every one whose PUT may have landed is read and
     * restored only while it holds its edit, to the end even once cancelled.
     */
    private suspend fun restoredCalendar(
        sent: List<CalendarEventEdit>,
        failedCall: String,
        head: String,
    ): AcceptResult.Failure {
        val outcomes =
            withContext(
                NonCancellable,
            ) { sent.asReversed().map { WrittenObject(WrittenObject.EVENT, "${it.eventId}") to restoreCalendar(it) } }
        return restoreFailure(failedCall, head, outcomes)
    }

    /** [edit]'s event put back to its name and text before the edit while it holds the edit, as read first. */
    private suspend fun restoreCalendar(edit: CalendarEventEdit): Restore {
        val now =
            try {
                calendarEventNow(edit)
            } catch (e: IntervalsApiException) {
                return Restore.UNREAD
            }
        return when {
            now != null && now.isLooseRun() && now.holds(edit.after) ->
                Restore.of { session.client.updateEvent(edit.athleteId, edit.eventId, edit.body(edit.before)) }
            now != null && now.holds(edit.before) -> Restore.UNCHANGED
            else -> Restore.CHANGED_SINCE
        }
    }

    /**
     * Writes [suggestion], a calendar schedule's week card ([SuggestionAction.TrimWeek]), for [athleteId], the athlete
     * [check] was analysed for, under the athlete's write lock: each writable edit's calendar event, by date, gets one PUT
     * of its name and description, as [acceptCalendar] writes one. Every event is read again first and all are written
     * only while each is still a run WORKOUT on its day with no plan link and the name and text the card showed, else
     * Stale, as are settings changed since the analysis; then all are read back. A PUT that failed, one that may have
     * landed, a read-back that differs, or a stop restores those this Accept sent, the last first, each only while it
     * still holds its edit, as [acceptCalendar] restores one. Past-dated: NotWritable; nothing is sent.
     */
    private suspend fun acceptCalendarWeek(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
    ): AcceptResult {
        val edits =
            suggestion.weekEdits
                .filter { it.writable }
                .sortedBy { it.date }
                .map { CalendarEventEdit(athleteId, it.workoutId, it.date, it.before, it.after) }
        if (edits.isEmpty()) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) { acceptCalendarWeekExclusive(athleteId, edits, check) }
    }

    private suspend fun acceptCalendarWeekExclusive(
        athleteId: String,
        edits: List<CalendarEventEdit>,
        check: CalendarCheck,
    ): AcceptResult {
        if (edits.first().date < session.today(session.trainingPlan(athleteId))) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        val settings =
            session.services
                .prefsIo("read") { it.load() }
                .settings(athleteId)
                .forAccept()
        if (settings != check.analysedSettings) return AcceptResult.Stale
        val first = edits.first().date
        val last = edits.last().date
        val now =
            try {
                session.client.getEvents(athleteId, first, last)
            } catch (e: IntervalsApiException) {
                return AcceptResult.NotWritable(CALENDAR_UNREAD_REASON)
            }
        // Each event as the card showed it, on its own day, so an edit made in intervals.icu since is never overwritten unseen.
        val current = edits.all { edit -> now.eventOf(edit)?.holds(edit.before) == true }
        if (!current) return AcceptResult.Stale
        val sent = mutableListOf<CalendarEventEdit>()
        var sending: CalendarEventEdit? = null
        try {
            for (edit in edits) {
                val call = "PUT /athlete/$athleteId/events/${edit.eventId}"
                sending = edit
                try {
                    session.client.updateEvent(athleteId, edit.eventId, edit.body(edit.after))
                } catch (e: IntervalsApiException) {
                    if (e.mayHaveLanded) sent += edit
                    return restoredCalendar(sent, call, "$call failed (${e.message}).")
                }
                sent += edit
                sending = null
            }
            val readCall = "GET /athlete/$athleteId/events"
            val back =
                try {
                    session.client.getEvents(athleteId, first, last)
                } catch (e: IntervalsApiException) {
                    return AcceptResult.Failure(
                        readCall,
                        sent.map { WrittenObject(WrittenObject.EVENT, "${it.eventId}") },
                        "The calendar workouts were written, but $readCall failed (${e.message}), so they are unverified.",
                    )
                }
            val differ = edits.filterNot { edit -> back.eventOf(edit)?.holds(edit.after) == true }
            if (differ.isEmpty()) {
                return AcceptResult.Success(
                    edits.map { WrittenObject(WrittenObject.EVENT, "${it.eventId}") },
                    VerificationReport(listOf(CALENDAR_WEEK_READ_BACK)),
                )
            }
            val named = differ.joinToString(" and ") { "calendar event ${it.eventId}" }
            return restoredCalendar(sent, readCall, "${named.replaceFirstChar { it.uppercase() }} did not read back as written.")
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call, it restores what it may have written before the lock
            // goes: the event whose PUT was in flight too.
            val failure =
                restoredCalendar(
                    sent + listOfNotNull(sending),
                    "PUT /athlete/$athleteId/events",
                    "The Accept stopped (${e::class.simpleName}).",
                )
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
    }

    /**
     * Writes [suggestion], a plan's week card ([SuggestionAction.TrimWeek]), for [athleteId] from the folder [ctx]
     * analysed, under the athlete's write lock: each writable edit's workout, by date, as [accept] writes one, in place
     * with its one calendar event on the applied plan ([writeInPlace]), and alone on another folder. Every workout, and on
     * the applied plan every event, is checked first as [accept] checks one: past-dated, unrestorable, a calendar unread,
     * a workout without exactly one event or one whose event no longer holds it is NotWritable, and a workout that no
     * longer reads as the card showed it Stale, and then nothing is sent. Once one fails, the workouts written before it
     * are restored, the last first, each only while it holds what this Accept wrote; once all are written the folder is
     * read back and verified.
     */
    private suspend fun acceptWeek(
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String,
    ): AcceptResult {
        val edits = suggestion.weekEdits.filter { it.writable }.sortedBy { it.date }
        if (edits.isEmpty()) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) { acceptWeekExclusive(edits, ctx, athleteId) }
    }

    private suspend fun acceptWeekExclusive(
        edits: List<WeekEdit>,
        ctx: AcceptContext,
        athleteId: String,
    ): AcceptResult {
        val pre = session.trainingPlan(athleteId)
        val today = session.today(pre)
        if (edits.first().date < today) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        val read = session.analysedFolder(ctx, athleteId) ?: return AcceptResult.Stale
        val slots =
            edits.map { edit ->
                val current = read.workouts.firstOrNull { it.id == edit.workoutId } ?: return AcceptResult.Stale
                val before = RulesEngine.snapshot(current)
                val unchanged =
                    read.folder.startDate?.plusDays(current.day.toLong()) == edit.date &&
                        before.name == edit.before.name &&
                        before.text == edit.before.text
                if (!unchanged) return AcceptResult.Stale
                Triple(current, before, edit.after)
            }
        val writes =
            if (pre.trainingPlanId == ctx.folderId) {
                if (slots.any { (workout, before) -> !restorable(workout, before) }) return AcceptResult.NotWritable(UNRESTORABLE_REASON)
                val raw =
                    try {
                        session.client.getEvents(athleteId, today, today.plusYears(FUTURE_EVENT_YEARS))
                    } catch (e: IntervalsApiException) {
                        return AcceptResult.NotWritable(EVENTS_UNREAD_REASON)
                    }
                slots.map { (workout, before, after) ->
                    val events = workoutEvents(read, workout.id, athleteId, raw)
                    val found = events.singleOrNull() ?: return AcceptResult.NotWritable(eventCountReason(events.size))
                    if (!found.holds(before, workout)) return AcceptResult.NotWritable(EVENT_CHANGED_REASON)
                    InPlaceEdit(athleteId, pre, workout, before, after, found)
                }
            } else {
                slots.map { (workout, before, after) -> InPlaceEdit(athleteId, pre, workout, before, after, null) }
            }
        val done = mutableListOf<InPlaceEdit>()
        try {
            for (edit in writes) {
                var unverified = false
                val failure = if (edit.event != null) writeInPlace(edit) { unverified = true } else writeWorkout(edit)
                // A read-back GET that fails restores nothing, as for one workout or a calendar week: the slots before it,
                // read back as written, stay written too, and the later ones are not sent.
                if (failure != null && unverified) {
                    val around = aroundUnverified(done.size, writes.size - done.size - 1)
                    // The workouts written, the unverified one too, end their deviations as a full Accept would (review RR-3).
                    return failure
                        .copy(written = done.flatMap { it.objects() } + failure.written, message = "${failure.message}$around")
                        .withDeviationsDropped(ctx, done.map { it.workout.id } + edit.workout.id)
                }
                if (failure != null) return withEarlierRestored(failure, done)
                done += edit
            }
        } catch (e: Throwable) {
            // The slot in flight restored itself before rethrowing; the ones written before it are restored here.
            val failure = withEarlierRestored(AcceptResult.Failure("", emptyList(), "The Accept stopped (${e::class.simpleName})."), done)
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
        val written = done.flatMap { it.objects() }
        val ids = done.map { it.workout.id }
        val dropped =
            try {
                ids.forEach { dropDeviations(ctx, it) }
                true
            } catch (e: PreferencesException) {
                session.services.logger("Accepted deviations of workouts $ids not dropped: ${e.message}")
                false
            }
        val result =
            try {
                val report =
                    verifier.run(
                        ctx.folderId,
                        ctx.expectedWorkoutCount,
                        ctx.method,
                        ctx.raceDate,
                        VerificationScope.AfterAccept(ids.toSet(), ctx.preEditLongRunFlagged, ctx.preEditStartDate),
                        athleteId,
                    )
                if (report.passed) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                AcceptResult.Failure(call, written, "$call failed after the workouts were written (${e.message}).")
            }
        return if (dropped) result else result.withDeviationsUnstored()
    }

    /**
     * Writes [edit]'s after text into its workout alone, on a folder that is not the applied plan; a PUT that may have
     * landed, or a stop, restores it as [restored] does. Null once it answered.
     */
    private suspend fun writeWorkout(edit: InPlaceEdit): AcceptResult.Failure? {
        val call = "PUT /athlete/${session.ownerId}/workouts/${edit.workout.id}"
        try {
            session.client.updateWorkout(
                session.ownerId,
                edit.workout.id,
                WorkoutUpdateDto(name = edit.after.name, description = edit.after.text),
            )
        } catch (e: IntervalsApiException) {
            if (!e.mayHaveLanded) return writeFailure(call, emptyList(), WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}"), e)
            return restored(edit, false, call, "$call failed (${e.message}).")
        } catch (e: Throwable) {
            val failure = restored(edit, false, call, "The Accept stopped (${e::class.simpleName}).")
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
        return null
    }

    /**
     * What a week card's Failure adds about the workouts around one left unverified: the [before] it, written and read back,
     * and the [after] it, not sent; empty for none.
     */
    private fun aroundUnverified(
        before: Int,
        after: Int,
    ): String =
        listOfNotNull(
            when {
                before == 1 -> " The workout before it was written and read back."
                before > 1 -> " The $before workouts before it were written and read back."
                else -> null
            },
            when {
                after == 1 -> " The workout after it wasn't sent."
                after > 1 -> " The $after workouts after it weren't sent."
                else -> null
            },
        ).joinToString("")

    /**
     * [failure], of a week card's slot, with the slots [done] before it restored too, the last first, each object only
     * while it holds what this Accept wrote, to the end even once cancelled.
     */
    private suspend fun withEarlierRestored(
        failure: AcceptResult.Failure,
        done: List<InPlaceEdit>,
    ): AcceptResult.Failure {
        if (done.isEmpty()) return failure
        val outcomes = withContext(NonCancellable) { done.asReversed().flatMap { restoreSlot(it, eventToo = it.event != null) } }
        val earlier = restoreFailure(failure.failedCall, "Workouts written before it:", outcomes)
        return AcceptResult.Failure(
            failure.failedCall,
            failure.written + earlier.written,
            "${failure.message} ${earlier.message}",
            failure.uncertain + earlier.uncertain,
            failure.restored + earlier.restored,
        )
    }

    /** A calendar workout's Accept for [athleteId]: event [eventId] on [date], from [before] to [after]. */
    private class CalendarEventEdit(
        val athleteId: String,
        val eventId: Long,
        val date: LocalDate,
        val before: WorkoutSnapshot,
        val after: WorkoutSnapshot,
    ) {
        /** The PUT body giving the event [snapshot]'s name and text: no date, category or plan link is sent. */
        fun body(snapshot: WorkoutSnapshot): EventUpdateDto =
            EventUpdateDto(name = snapshot.name, description = snapshot.text, planFolderId = null, planWorkoutId = null)
    }

    /** [edit]'s event among these, while it is still a loose run WORKOUT on [CalendarEventEdit.date]; else null. */
    private fun List<EventDto>.eventOf(edit: CalendarEventEdit): EventDto? =
        firstOrNull { it.id == edit.eventId }?.takeIf { it.isLooseRun() && DtoMapping.event(it).date == edit.date }

    /** Whether this event is still a calendar run workout with no plan link, as a calendar suggestion targets. */
    private fun EventDto.isLooseRun(): Boolean = CalendarWorkouts.isLoose(DtoMapping.event(this), emptySet())

    /** Whether this event holds [snapshot]'s name and text. */
    private fun EventDto.holds(snapshot: WorkoutSnapshot): Boolean = name.orEmpty() == snapshot.name && description == snapshot.text

    /**
     * [athleteId]'s WORKOUT events from [today] on of [read]'s workout [workoutId]: linked to it, or, without a plan link
     * of their own, mapped to it by the plan record (move SPEC AC 101).
     */
    private suspend fun workoutEvents(
        read: AnalysedRead,
        workoutId: Long,
        today: LocalDate,
        athleteId: String,
    ): List<EventDto> =
        workoutEvents(read, workoutId, athleteId, session.client.getEvents(athleteId, today, today.plusYears(FUTURE_EVENT_YEARS)))

    /** [workoutEvents] among [raw], the athlete's events from today on. */
    private fun workoutEvents(
        read: AnalysedRead,
        workoutId: Long,
        athleteId: String,
        raw: List<EventDto>,
    ): List<EventDto> {
        val mapped = MovedEvents.of(read.record, read.folder.id, session.ownerId, athleteId, raw.map(DtoMapping::event))
        return raw.filter {
            it.category == CalendarEvent.WORKOUT &&
                ((it.planFolderId == read.folder.id && it.planWorkoutId == workoutId) || mapped[it.id] == workoutId)
        }
    }

    /**
     * Writes [edit]'s after text into its workout, then, once the plan applied is still the one read before it and the
     * event, read again, still holds the name, description and plan links it was read with, into that calendar event in
     * place, as MoveService does: the same event, its date, category and plan links kept, the links sent as it holds them.
     * Then reads both back. Once the workout PUT may have landed, a failed or uncertain write, a read-back that differs, a
     * plan applied since, an event changed or unread since, or a stop restores what this Accept wrote ([restored]); a
     * read-back GET that fails leaves both written and unverified. Null when both read back as written.
     */
    private suspend fun writeInPlace(
        edit: InPlaceEdit,
        onUnverified: () -> Unit = {},
    ): AcceptResult.Failure? {
        val athleteId = edit.athleteId
        val event = checkNotNull(edit.event) { "an in-place edit has its calendar event" }
        val workoutCall = "PUT /athlete/${session.ownerId}/workouts/${edit.workout.id}"
        val eventCall = "PUT /athlete/$athleteId/events/${event.id}"
        var eventSent = false
        try {
            try {
                session.client.updateWorkout(
                    session.ownerId,
                    edit.workout.id,
                    WorkoutUpdateDto(name = edit.after.name, description = edit.after.text),
                )
            } catch (e: IntervalsApiException) {
                if (!e.mayHaveLanded) {
                    return writeFailure(workoutCall, emptyList(), WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}"), e)
                }
                return restored(edit, false, workoutCall, "$workoutCall failed (${e.message}).")
            }
            // Another client may have applied another plan, or the same one from another start, since [InPlaceEdit.pre].
            val planCall = "GET /athlete/$athleteId/training-plan"
            val plan =
                try {
                    session.trainingPlan(athleteId)
                } catch (e: IntervalsApiException) {
                    return restored(edit, false, planCall, "$planCall failed (${e.message}), so the calendar event was not written.")
                }
            if (plan.trainingPlanId != edit.pre.trainingPlanId || plan.trainingPlanStartDate != edit.pre.trainingPlanStartDate) {
                return restored(
                    edit,
                    false,
                    planCall,
                    "The plan applied to the athlete's calendar changed during the Accept, so its calendar event was not written.",
                )
            }
            // The event may have been edited in intervals.icu since it was read before the workout PUT: that edit is not
            // overwritten, and the workout goes back with it unwritten. One that already holds the edit, as when it follows
            // its workout, has nothing of its own to lose.
            val eventsCall = "GET /athlete/$athleteId/events"
            val now =
                try {
                    eventNow(edit)
                } catch (e: IntervalsApiException) {
                    return restored(edit, false, eventsCall, "$eventsCall failed (${e.message}), so the calendar event was not written.")
                }
            if (now == null || !(now.sameAs(event) || now.holdsEdit(edit))) {
                return restored(edit, false, eventsCall, "${EVENT_CHANGED_REASON.replaceFirstChar { it.uppercase() }}.")
            }
            eventSent = true
            val body =
                EventUpdateDto(
                    name = edit.after.name,
                    description = edit.after.text,
                    planFolderId = event.planFolderId,
                    planWorkoutId = event.planWorkoutId,
                )
            try {
                session.client.updateEvent(athleteId, event.id, body)
            } catch (e: IntervalsApiException) {
                return restored(edit, e.mayHaveLanded, eventCall, "$eventCall failed (${e.message}).")
            }
            val (readCall, what) = readBackMismatch(edit) ?: return null
            return restored(edit, true, readCall, "$what did not read back as written.")
        } catch (e: IntervalsApiException) {
            // Only a read-back GET throws here: what it would have read is unknown, so nothing is restored.
            onUnverified()
            val failed = "${e.method} ${e.path}"
            val written = edit.objects()
            return AcceptResult.Failure(
                failed,
                written,
                "The workout and its calendar event were written, but $failed failed (${e.message}), so they are unverified.",
            )
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call, it restores what it wrote before the lock is released.
            val call = if (eventSent) eventCall else workoutCall
            val failure = restored(edit, eventSent, call, "The Accept stopped (${e::class.simpleName}).")
            session.services.logger("Accept stopped: ${failure.message}")
            throw e
        }
    }

    /** The read-back call and the object, of [edit]'s workout then its event, that does not hold its after text, or null. */
    private suspend fun readBackMismatch(edit: InPlaceEdit): Pair<String, String>? {
        val (workout, after, event) = Triple(edit.workout, edit.after, checkNotNull(edit.event))
        val back = session.folderWorkouts(workout.folderId).firstOrNull { it.id == workout.id }
        if (back?.name != after.name || back.description != after.text) {
            return "GET /athlete/${session.ownerId}/workouts" to "workout ${workout.id}"
        }
        val read = eventNow(edit)
        val kept =
            read?.category == event.category &&
                read.startDateLocal == event.startDateLocal &&
                read.planFolderId == event.planFolderId &&
                read.planWorkoutId == event.planWorkoutId
        return if (kept && read.name == after.name && read.description == after.text) {
            null
        } else {
            "GET /athlete/${edit.athleteId}/events" to "calendar event ${event.id}"
        }
    }

    /** [edit]'s event as [edit]'s athlete's calendar holds it now on its date, or null when it is not there. */
    private suspend fun eventNow(edit: InPlaceEdit): EventDto? {
        val event = checkNotNull(edit.event)
        val date = DtoMapping.event(event).date
        return session.client.getEvents(edit.athleteId, date, date).firstOrNull { it.id == event.id }
    }

    /**
     * [failedCall] failed as [head] says after [edit]'s workout PUT may have landed: its event when [eventToo], then its
     * workout, each read first and restored to [InPlaceEdit.before] only while it holds what this Accept wrote, to the end
     * even once cancelled, as MoveService restores. One changed since, or whose restore failed, is listed as written and
     * left; one that could not be read, as uncertain.
     */
    private suspend fun restored(
        edit: InPlaceEdit,
        eventToo: Boolean,
        failedCall: String,
        head: String,
    ): AcceptResult.Failure {
        val outcomes = withContext(NonCancellable) { restoreSlot(edit, eventToo) }
        val failure = restoreFailure(failedCall, head, outcomes)
        val check =
            " The workout and its calendar event may disagree; check them in intervals.icu.".takeIf {
                edit.event != null && (failure.written.isNotEmpty() || failure.uncertain.isNotEmpty())
            }
        return failure.copy(message = failure.message + check.orEmpty())
    }

    /** [edit]'s event when [eventToo], then its workout, each restored as [restoreEvent] and [restoreWorkout] restore it. */
    private suspend fun restoreSlot(
        edit: InPlaceEdit,
        eventToo: Boolean,
    ): List<Pair<WrittenObject, Restore>> =
        listOfNotNull(
            edit.event?.let { (WrittenObject(WrittenObject.EVENT, "${it.id}") to restoreEvent(edit)).takeIf { eventToo } },
            WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}") to restoreWorkout(edit),
        )

    /**
     * The Failure of [failedCall], as [head] says, once [outcomes] were restored: those put back said together, then each
     * other one; one changed since, or whose restore failed, listed as written, and one that could not be read as
     * uncertain.
     */
    private fun restoreFailure(
        failedCall: String,
        head: String,
        outcomes: List<Pair<WrittenObject, Restore>>,
    ): AcceptResult.Failure {
        val named = { o: WrittenObject -> if (o.type == WrittenObject.EVENT) "calendar event ${o.id}" else "workout ${o.id}" }
        val restored = outcomes.filter { it.second == Restore.RESTORED }.map { it.first }
        val sentences =
            listOfNotNull(
                restored.takeIf { it.isNotEmpty() }?.let { done ->
                    "Restored ${done.joinToString(" and ") { named(it) }} to the text before the edit."
                },
            ) +
                outcomes.filter { it.second != Restore.RESTORED }.map { (o, r) -> r.sentence(named(o)) }
        val left = outcomes.filter { it.second == Restore.CHANGED_SINCE || it.second == Restore.FAILED }.map { it.first }
        val unread = outcomes.filter { it.second == Restore.UNREAD }.map { it.first }
        return AcceptResult.Failure(failedCall, left, "$head ${sentences.joinToString(" ")}", unread, restored)
    }

    /** [edit]'s workout restored to its text before the edit when it holds what this Accept wrote, as read first. */
    private suspend fun restoreWorkout(edit: InPlaceEdit): Restore {
        val workout =
            try {
                session.folderWorkouts(edit.workout.folderId).firstOrNull { it.id == edit.workout.id }
            } catch (e: IntervalsApiException) {
                return Restore.UNREAD
            }
        return when {
            workout != null && workout.name == edit.after.name && workout.description == edit.after.text -> {
                // Its description, or its steps encoded as the app writes them, from which intervals.icu rebuilds them.
                val original = WorkoutUpdateDto(name = edit.before.name, description = edit.before.text)
                Restore.of { session.client.updateWorkout(session.ownerId, edit.workout.id, original) }
            }
            workout != null && RulesEngine.snapshot(workout).let { it.name == edit.before.name && it.text == edit.before.text } ->
                Restore.UNCHANGED
            else -> Restore.CHANGED_SINCE
        }
    }

    /**
     * [edit]'s event restored to its text before the edit when it holds what this Accept wrote, its name, description and
     * plan links, as read first.
     */
    private suspend fun restoreEvent(edit: InPlaceEdit): Restore {
        val event =
            try {
                eventNow(edit)
            } catch (e: IntervalsApiException) {
                return Restore.UNREAD
            }
        val read = checkNotNull(edit.event)
        // Its plan links are sent back with its text, so one whose links changed since is left as it is too.
        val linked = event?.takeIf { it.linkedAs(read) }
        return when {
            linked != null && linked.name == edit.after.name && linked.description == edit.after.text -> {
                // It held the workout's name and text ([holds]), so it gets them back, its name sent even when empty.
                val original =
                    EventUpdateDto(
                        name = edit.before.name,
                        description = edit.before.text,
                        planFolderId = read.planFolderId,
                        planWorkoutId = read.planWorkoutId,
                    )
                Restore.of { session.client.updateEvent(edit.athleteId, read.id, original) }
            }
            linked != null && linked.holds(edit.before, edit.workout) -> Restore.UNCHANGED
            else -> Restore.CHANGED_SINCE
        }
    }

    /**
     * The Accept of [after] for [athleteId] (plan [pre] applied): its [workout], read as [before], and on the applied plan
     * its [event]; null on another folder, whose workout alone is written.
     */
    private class InPlaceEdit(
        val athleteId: String,
        val pre: TrainingPlanDto,
        val workout: PlanWorkout,
        val before: WorkoutSnapshot,
        val after: WorkoutSnapshot,
        val event: EventDto?,
    ) {
        /** What writing it changes: the workout, then its event when it has one. */
        fun objects(): List<WrittenObject> =
            listOfNotNull(
                WrittenObject(WrittenObject.WORKOUT, "${workout.id}"),
                event?.let { WrittenObject(WrittenObject.EVENT, "${it.id}") },
            )
    }

    /** What a restore found and did to one object. */
    private enum class Restore {
        RESTORED,
        UNCHANGED,
        CHANGED_SINCE,
        FAILED,
        UNREAD,
        ;

        /** What happened to [name], said in a sentence; [RESTORED] ones are said together. */
        fun sentence(name: String): String =
            when (this) {
                RESTORED -> "Restored $name to the text before the edit."
                UNCHANGED -> "${name.cap()} still held the text before the edit."
                CHANGED_SINCE -> "${name.cap()} was changed in intervals.icu since this Accept wrote it, so it was not restored."
                FAILED -> "Restoring $name failed."
                UNREAD -> "${name.cap()} could not be read, so it was not restored and may still hold the edit."
            }

        private fun String.cap() = replaceFirstChar { it.uppercase() }

        companion object {
            /** [RESTORED] once [put] answered, else [FAILED]. */
            suspend fun of(put: suspend () -> Unit): Restore = if (runCatchingApi { put() } != null) RESTORED else FAILED
        }
    }

    /**
     * Whether this event holds [workout]'s name and text, read as [before]: its own description, or none when the workout
     * has none either, as a plan applies a workout of steps alone.
     */
    private fun EventDto.holds(
        before: WorkoutSnapshot,
        workout: PlanWorkout,
    ): Boolean =
        name.orEmpty() == before.name &&
            if (description.isNullOrBlank()) workout.description.isNullOrBlank() else description == before.text

    /** Whether this event still holds [read]'s name, description and plan links. */
    private fun EventDto.sameAs(read: EventDto): Boolean = name == read.name && description == read.description && linkedAs(read)

    /** Whether this event holds [edit]'s after name and text with the plan links it was read with. */
    private fun EventDto.holdsEdit(edit: InPlaceEdit): Boolean =
        name == edit.after.name && description == edit.after.text && linkedAs(checkNotNull(edit.event))

    /** Whether this event has [read]'s plan links. */
    private fun EventDto.linkedAs(read: EventDto): Boolean = planFolderId == read.planFolderId && planWorkoutId == read.planWorkoutId

    /**
     * This Failure, of an Accept that wrote [workoutIds] but could not read one back, once their accepted deviations are
     * dropped from [ctx]'s plan record; saying so when that fails.
     */
    private suspend fun AcceptResult.Failure.withDeviationsDropped(
        ctx: AcceptContext,
        workoutIds: List<Long>,
    ): AcceptResult.Failure =
        try {
            workoutIds.forEach { dropDeviations(ctx, it) }
            this
        } catch (e: PreferencesException) {
            session.services.logger("Accepted deviations of workouts $workoutIds not dropped: ${e.message}")
            copy(message = "$message $DEVIATIONS_NOT_DROPPED")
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
        /**
         * [AcceptResult.NotWritable.reason] for the applied plan's workout of steps alone that its encoded text would not
         * restore exactly.
         */
        const val UNRESTORABLE_REASON = "this workout can't be edited safely from RunningCoach; edit it in intervals.icu"

        /** [AcceptResult.NotWritable.reason] for the applied plan's workout whose calendar event no longer matches it. */
        const val EVENT_CHANGED_REASON = "this workout was changed in intervals.icu; analyse again"

        /**
         * Whether [workout], read as [before], can be restored exactly: it has a description, no steps, or steps whose text
         * [before] ([RulesEngine.snapshot]: the steps as the encoder writes them) reads back as the very same steps, every
         * amount, pace, label and repeat, nothing rounded ([EncodedSteps.reproduces]).
         */
        internal fun restorable(
            workout: PlanWorkout,
            before: WorkoutSnapshot = RulesEngine.snapshot(workout),
        ): Boolean {
            val doc = workout.doc
            return !workout.description.isNullOrBlank() ||
                doc == null ||
                doc.leaves().isEmpty() ||
                EncodedSteps.reproduces(doc, before.text)
        }

        /** [AcceptResult.NotWritable.reason] for a calendar workout whose calendar could not be read before writing it. */
        const val CALENDAR_UNREAD_REASON = "the athlete's calendar couldn't be read to check this workout; try again"

        /** The one check of a calendar week card's Accept: each of its events read back as written. */
        private val CALENDAR_WEEK_READ_BACK =
            CheckResult("calendar-read-back", CheckStatus.PASS, "Each calendar workout reads back with the name and text written.")

        /** The one check of a calendar workout's Accept: its event read back as written. */
        private val CALENDAR_READ_BACK =
            CheckResult("calendar-read-back", CheckStatus.PASS, "The calendar workout reads back with the name and text written.")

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
