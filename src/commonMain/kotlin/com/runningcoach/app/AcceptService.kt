package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.data.loadScoped
import com.runningcoach.data.updateScoped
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
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * Writes an accepted suggestion back to its plan workout in the owner's library and verifies the folder afterwards. With
 * [recovery], as in a browser, every request is recorded before it is sent and an outcome that is not established stays
 * pending ([reconcile], [confirmCheckedAccept]); without it, as on desktop, a failed Accept restores what it wrote.
 */
class AcceptService(
    private val session: AcceptSession,
    private val verifier: VerificationRunner,
    private val recovery: AcceptRecovery? = defaultAcceptRecovery(),
    private val batchRecovery: AcceptBatchRecovery? = null,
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
        selectionEpoch: Long? = null,
    ): AcceptResult {
        if (!suggestion.writable) return AcceptResult.NotWritable("the suggestion is advisory only")
        if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return AcceptResult.Stale
        if (suggestion.action == SuggestionAction.TrimWeek) {
            if (batchRecovery != null) {
                return session.writes.runOrBusy(athleteId, AcceptResult.Busy) {
                    if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return@runOrBusy AcceptResult.Stale
                    acceptRecoveredWeek(batchRecovery, suggestion, ctx, athleteId)
                }
            }
            if (recovery != null) return AcceptResult.NotWritable("Week Accept is not yet available in the browser.")
            return acceptWeek(suggestion, ctx, athleteId)
        }
        val after = suggestion.after
        val workoutId = suggestion.targetWorkoutId
        if (after == null || workoutId == null) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) {
            if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return@runOrBusy AcceptResult.Stale
            if (recovery != null) {
                return@runOrBusy acceptRecovered(recovery, suggestion, after, workoutId, ctx, athleteId, selectionEpoch)
            }
            acceptExclusive(suggestion, after, workoutId, ctx, athleteId)
        }
    }

    private suspend fun recordBatchAccepted(
        recovery: AcceptBatchRecovery,
        pending: PendingAcceptBatch,
        workoutWriteIndices: Set<Int>? = null,
    ): Boolean =
        try {
            val current = recovery.pending(pending.athleteId).firstOrNull { it.id == pending.id } ?: return false
            recovery.withPending(current) { recordBatchAccepted(current, workoutWriteIndices = workoutWriteIndices) }
        } catch (e: AcceptRecoveryException) {
            false
        }

    private suspend fun acceptExclusive(
        suggestion: Suggestion,
        after: WorkoutSnapshot,
        workoutId: Long,
        ctx: AcceptContext,
        athleteId: String,
    ): AcceptResult {
        val ownerId = session.analysisOwnerId
        val ready =
            when (val checked = check(suggestion, workoutId, ctx, athleteId)) {
                is Checked.Refused -> return checked.result
                is Checked.Ready -> checked
            }
        val event = ready.event
        val workout = WrittenObject(WrittenObject.WORKOUT, workoutId.toString())
        if (event == null) {
            try {
                session.client.updateWorkout(ownerId, workoutId, WorkoutUpdateDto(name = after.name, description = after.text))
            } catch (e: IntervalsApiException) {
                return writeFailure("PUT /athlete/$ownerId/workouts/$workoutId", emptyList(), workout, e)
            }
        } else {
            var unverified = false
            val failure = writeInPlace(InPlaceEdit(athleteId, ready.pre, ready.current, ready.before, after, event)) { unverified = true }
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
                session.acceptLog("Accepted deviations of workout $workoutId not dropped: ${e.message}")
                false
            }
        val result = verified(ctx, workoutId, written, athleteId)
        return if (dropped) result else result.withDeviationsUnstored()
    }

    /** What [check] found: a result that writes nothing, or what the Accept writes from. */
    private sealed interface Checked {
        class Refused(
            val result: AcceptResult,
        ) : Checked

        /** Plan [pre] applied, the workout read as [current] and [before], and, for the applied plan, its [event]. */
        class Ready(
            val pre: TrainingPlanDto,
            val current: PlanWorkout,
            val before: WorkoutSnapshot,
            val event: EventDto?,
        ) : Checked
    }

    /** [accept]'s reads and checks under the lock, which send nothing. */
    private suspend fun check(
        suggestion: Suggestion,
        workoutId: Long,
        ctx: AcceptContext,
        athleteId: String,
    ): Checked {
        val refused = { result: AcceptResult -> Checked.Refused(result) }
        val pre = session.verificationTrainingPlan(athleteId)
        // Checked under the lock, so a Busy accept sends nothing; today reuses the pre-edit read.
        val date = suggestion.targetDate
        val today = session.verificationToday(pre)
        if (date == null || date < today) return refused(AcceptResult.NotWritable(PAST_WORKOUT_REASON))
        // An edit built from inputs that changed since [ctx]'s analysis (any workout, notes included, the athlete's settings
        // or the folder's record) must not be written, nor one whose workout no longer reads as the suggestion saw it.
        val read =
            try {
                session.analysedFolder(ctx, athleteId)
            } catch (e: PreferencesException) {
                return refused(AcceptResult.Failure(PREFERENCES_CALL, emptyList(), "${e.message}; nothing was written."))
            } ?: return refused(AcceptResult.Stale)
        val current = read.workouts.firstOrNull { it.id == workoutId } ?: return refused(AcceptResult.Stale)
        val before = RulesEngine.snapshot(current)
        val unchanged =
            read.folder.startDate?.plus(current.day.toLong(), DateTimeUnit.DAY) == date &&
                before.name == suggestion.before?.name &&
                before.text == suggestion.before.text
        if (!unchanged) return refused(AcceptResult.Stale)
        // The applied plan's calendar is edited in the workout's own event, found before anything is written. Both are
        // restored to [before] on failure, so a workout of steps alone whose text would not read back as the same steps is
        // refused, and so is an event changed apart from its workout, whose own edit the Accept would overwrite unseen.
        val event =
            if (pre.trainingPlanId == ctx.folderId) {
                if (!restorable(current, before)) return refused(AcceptResult.NotWritable(UNRESTORABLE_REASON))
                val events =
                    try {
                        workoutEvents(read, workoutId, today, athleteId)
                    } catch (e: IntervalsApiException) {
                        return refused(AcceptResult.NotWritable(EVENTS_UNREAD_REASON))
                    }
                val found = events.singleOrNull() ?: return refused(AcceptResult.NotWritable(eventCountReason(events.size)))
                if (!found.holds(before, current)) return refused(AcceptResult.NotWritable(EVENT_CHANGED_REASON))
                found
            } else {
                null
            }
        return Checked.Ready(pre, current, before, event)
    }

    /** [ctx]'s folder read back and verified once [written] holds the edit of workout [workoutId]. */
    private suspend fun verified(
        ctx: AcceptContext,
        workoutId: Long,
        written: List<WrittenObject>,
        athleteId: String,
    ): AcceptResult =
        // Once the workout is written, every later failure is reported with it rather than thrown past it.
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
        } catch (e: PreferencesException) {
            AcceptResult.Failure(PREFERENCES_CALL, written, "${e.message}; the workout was written but could not be verified.")
        }

    /**
     * A browser [accept] under the lock, with [recovery] holding it from before its first read until its outcome is
     * established: the workout, plan record and analysis calendar window are reserved, the Accept is checked as on
     * desktop, and its workout PUT and, for the applied plan, its event, reserved by its plan link, and that event's PUT
     * are recorded before the first is sent. A PUT that fails is read once: shown landed, the Accept goes on; otherwise
     * nothing is restored or sent again and it stays pending, for a fresh read to settle ([reconcile]) or, when it cannot
     * tell, the user ([confirmCheckedAccept]). A stop leaves it pending as well.
     */
    private suspend fun acceptRecovered(
        recovery: AcceptRecovery,
        suggestion: Suggestion,
        after: WorkoutSnapshot,
        workoutId: Long,
        ctx: AcceptContext,
        athleteId: String,
        selectionEpoch: Long?,
    ): AcceptResult {
        if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return AcceptResult.Stale
        val pending =
            try {
                recovery.begin(athleteId, session.analysisOwnerId, ctx.folderId, workoutId, ctx.analysedToday)
                    ?: return AcceptResult.NotWritable(PENDING_CALENDAR_EDIT)
            } catch (e: AcceptRecoveryException) {
                return AcceptResult.NotWritable(e.message.orEmpty())
            }
        val checked =
            try {
                recovery.withPending(pending) { check(suggestion, workoutId, ctx, athleteId) }
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                return released(
                    recovery,
                    pending,
                    AcceptResult.Failure(call, emptyList(), "$call failed (${e.message}); nothing was written."),
                )
            }
        if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) {
            return released(recovery, pending, AcceptResult.Stale)
        }
        val ready =
            when (checked) {
                is Checked.Refused -> return released(recovery, pending, checked.result)
                is Checked.Ready -> checked
            }
        val next =
            pending.copy(
                workoutPut =
                    PendingWorkoutPut(
                        workoutId,
                        WorkoutUpdateDto(name = after.name, description = after.text),
                        // Its description, or its steps encoded as the app writes them, from which intervals.icu rebuilds them.
                        WorkoutUpdateDto(name = ready.before.name, description = ready.before.text),
                    ),
                event =
                    ready.event?.let {
                        PendingAcceptEvent(
                            it.id,
                            DtoMapping.event(it).date,
                            EventUpdateDto(
                                name = after.name,
                                description = after.text,
                                planFolderId = it.planFolderId,
                                planWorkoutId = it.planWorkoutId,
                            ),
                            EventUpdateDto(
                                name = it.name,
                                description = it.description,
                                planFolderId = it.planFolderId,
                                planWorkoutId = it.planWorkoutId,
                            ),
                        )
                    },
            )
        val sending =
            try {
                recovery.expand(pending, next) ?: return released(recovery, pending, AcceptResult.NotWritable(PENDING_CALENDAR_EDIT))
            } catch (e: AcceptRecoveryException) {
                // Either record may have been stored, and nothing was sent: whichever it is is released now.
                val released = withContext(NonCancellable) { finish(recovery, next) || finish(recovery, pending) }
                if (released) return AcceptResult.NotWritable("${e.message} Nothing was written.")
                return AcceptResult.Failure(PREFERENCES_CALL, emptyList(), "${e.message} Nothing was written. $UNRELEASED", pending = true)
            }
        val edit = ready.event?.let { InPlaceEdit(athleteId, ready.pre, ready.current, ready.before, after, it) }
        if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) {
            return released(recovery, sending, AcceptResult.Stale)
        }
        sendRecorded(recovery, sending, ready.current, after, edit, selectionEpoch)?.let { return it }
        return verified(ctx, workoutId, writtenBy(sending), athleteId)
    }

    /**
     * [acceptRecovered]'s PUTs, plan record and read-back, with [pending] recording them; null once both read back as
     * written, the record is stored and the Accept is released.
     */
    private suspend fun sendRecorded(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        workout: PlanWorkout,
        after: WorkoutSnapshot,
        edit: InPlaceEdit?,
        selectionEpoch: Long?,
    ): AcceptResult? {
        val put = checkNotNull(pending.workoutPut)
        val workoutCall = "PUT /athlete/${pending.ownerId}/workouts/${pending.workoutId}"
        if (selectionEpoch != null && !selected(pending.athleteId, selectionEpoch)) {
            return released(recovery, pending, AcceptResult.Stale)
        }
        try {
            session.client.updateWorkout(pending.ownerId, pending.workoutId, put.after)
        } catch (e: IntervalsApiException) {
            // A failed PUT may still land: one read showing it landed lets the Accept go on, and nothing is sent again.
            if (runCatchingApi { workoutState(pending, session.folderWorkouts(pending.folderId).firstOrNull { it.id == workout.id }) } !=
                SENT
            ) {
                return pendingFailure(workoutCall, emptyList(), "$workoutCall failed (${e.message}).", writtenBy(pending).take(1))
            }
        }
        if (selectionEpoch != null && !selected(pending.athleteId, selectionEpoch)) {
            return pendingFailure(
                workoutCall,
                writtenBy(pending).take(1),
                "The selected athlete changed after the workout was written.",
            )
        }
        val current =
            if (edit == null) {
                pending
            } else {
                when (val step = sendEvent(recovery, pending, edit)) {
                    is EventStep.Stopped -> return step.result
                    is EventStep.Done -> step.pending
                }
            }
        val written = writtenBy(current)
        val mismatch =
            try {
                if (edit == null) workoutMismatch(workout, after) else readBackMismatch(edit)
            } catch (e: IntervalsApiException) {
                val failed = "${e.method} ${e.path}"
                return pendingFailure(failed, written, "The edit was written, but $failed failed (${e.message}), so it is unverified.")
            }
        mismatch?.let { (call, what) ->
            return pendingFailure(call, written, "${what.replaceFirstChar { it.uppercase() }} did not read back as written.")
        }
        if (!recovery.withPending(current) { recordAccepted(current) }) {
            return pendingFailure(PREFERENCES_CALL, written, "The edit was written, but its plan record could not be stored.")
        }
        if (!finish(recovery, current)) return pendingFailure(PREFERENCES_CALL, written, "The edit was written and read back.")
        return null
    }

    /** What [sendEvent] did: stopped with [EventStep.Stopped.result], or done, the Accept then recorded as [EventStep.Done.pending]. */
    private sealed interface EventStep {
        class Stopped(
            val result: AcceptResult,
        ) : EventStep

        class Done(
            val pending: PendingAccept,
        ) : EventStep
    }

    /**
     * [edit]'s event PUT, once the plan applied and the event, read again, are as [writeInPlace] requires; otherwise the
     * workout, whose PUT landed, is put back ([restoreRecorded]). An event that already holds the edit, as when it followed
     * its workout, is not written: that is recorded instead, so every PUT sent starts from the event as before and a read
     * showing the edit proves it landed. A failed PUT is read once, as the workout's is. Done once the event holds the edit.
     */
    private suspend fun sendEvent(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        edit: InPlaceEdit,
    ): EventStep {
        val athleteId = edit.athleteId
        val planCall = "GET /athlete/$athleteId/training-plan"
        val plan =
            try {
                session.verificationTrainingPlan(athleteId)
            } catch (e: IntervalsApiException) {
                return EventStep.Stopped(
                    restoreRecorded(
                        recovery,
                        pending,
                        edit,
                        planCall,
                        "$planCall failed (${e.message}), so the calendar event was not written.",
                    ),
                )
            }
        if (plan.trainingPlanId != edit.pre.trainingPlanId || plan.trainingPlanStartDate != edit.pre.trainingPlanStartDate) {
            return EventStep.Stopped(
                restoreRecorded(
                    recovery,
                    pending,
                    edit,
                    planCall,
                    "The plan applied to the athlete's calendar changed during the Accept, so its calendar event was not written.",
                ),
            )
        }
        val eventsCall = "GET /athlete/$athleteId/events"
        val now =
            try {
                eventNow(edit)
            } catch (e: IntervalsApiException) {
                return EventStep.Stopped(
                    restoreRecorded(
                        recovery,
                        pending,
                        edit,
                        eventsCall,
                        "$eventsCall failed (${e.message}), so the calendar event was not written.",
                    ),
                )
            }
        val originalEvent = checkNotNull(edit.event)
        if (now == null || !(now.sameAs(originalEvent) || now.holdsEdit(edit))) {
            return EventStep.Stopped(
                restoreRecorded(recovery, pending, edit, eventsCall, "${EVENT_CHANGED_REASON.replaceFirstChar { it.uppercase() }}."),
            )
        }
        if (!now.sameAs(originalEvent)) {
            // It already holds the edit: nothing is sent, and that is recorded, so no PUT starts from an event already as sent.
            val skipped =
                try {
                    recovery.expand(pending, pending.copy(eventSkipped = true))
                } catch (e: AcceptRecoveryException) {
                    null
                } ?: return EventStep.Stopped(
                    pendingFailure(
                        eventsCall,
                        writtenBy(pending).take(1),
                        "The calendar event already held the edit, but that could not be recorded.",
                    ),
                )
            return EventStep.Done(skipped)
        }
        val event = checkNotNull(pending.event)
        val eventCall = "PUT /athlete/$athleteId/events/${event.eventId}"
        try {
            putEvent(edit, event.after)
        } catch (e: IntervalsApiException) {
            if (runCatchingApi { eventNow(edit)?.holdsEdit(edit) } != true) {
                val (workout, calendar) = writtenBy(pending).let { it[0] to it[1] }
                return EventStep.Stopped(pendingFailure(eventCall, listOf(workout), "$eventCall failed (${e.message}).", listOf(calendar)))
            }
        }
        return EventStep.Done(pending)
    }

    /**
     * [failedCall] failed as [head] says once [pending]'s workout PUT had landed and before its event PUT was sent: the
     * restore is recorded first, then the workout is read and put back only while it holds what this Accept wrote. Put
     * back, already as before or changed since, nothing more can arrive and [pending] is released; otherwise it stays.
     */
    private suspend fun restoreRecorded(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        edit: InPlaceEdit,
        failedCall: String,
        head: String,
    ): AcceptResult {
        val workout = WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}")
        val name = "workout ${edit.workout.id}"
        val disagree = "The workout and its calendar event may disagree; check them in intervals.icu."
        val restoring =
            try {
                recovery.expand(pending, pending.copy(restoring = true))
            } catch (e: AcceptRecoveryException) {
                null
            }
                ?: return pendingFailure(
                    failedCall,
                    listOf(workout),
                    "$head Its restore could not be recorded, so $name was not restored. $disagree",
                )
        val restore = checkNotNull(restoring.workoutPut).before
        val readWorkout = suspend { session.folderWorkouts(edit.workout.folderId).firstOrNull { it.id == edit.workout.id } }
        val outcome =
            try {
                when (workoutState(restoring, readWorkout())) {
                    SENT ->
                        try {
                            session.client.updateWorkout(session.analysisOwnerId, edit.workout.id, restore)
                            Restore.RESTORED
                        } catch (e: IntervalsApiException) {
                            // Like any PUT, a failed restore is read once and never sent again.
                            if (runCatchingApi { workoutState(restoring, readWorkout()) } == AS_BEFORE) Restore.RESTORED else Restore.FAILED
                        }
                    AS_BEFORE -> Restore.UNCHANGED
                    else -> Restore.CHANGED_SINCE
                }
            } catch (e: IntervalsApiException) {
                Restore.UNREAD
            }
        val sentence = outcome.sentence(name)
        return when (outcome) {
            Restore.RESTORED, Restore.UNCHANGED ->
                if (finish(recovery, restoring)) {
                    AcceptResult.Failure(failedCall, emptyList(), "$head $sentence")
                } else {
                    pendingFailure(failedCall, emptyList(), "$head $sentence")
                }
            Restore.CHANGED_SINCE ->
                if (finish(recovery, restoring)) {
                    AcceptResult.Failure(failedCall, listOf(workout), "$head $sentence $disagree")
                } else {
                    pendingFailure(failedCall, listOf(workout), "$head $sentence $disagree")
                }
            Restore.FAILED, Restore.UNREAD -> pendingFailure(failedCall, emptyList(), "$head $sentence $disagree", listOf(workout))
        }
    }

    /** How [workout], as read, holds [pending]'s workout PUT: as sent, as before, or otherwise (changed or missing). */
    private fun workoutState(
        pending: PendingAccept,
        workout: PlanWorkout?,
    ): String {
        val put = checkNotNull(pending.workoutPut)
        return when {
            workout == null -> OTHERWISE
            workout.name == put.after.name && workout.description == put.after.description -> SENT
            RulesEngine.snapshot(workout).let { it.name == put.before.name && it.text == put.before.description } -> AS_BEFORE
            else -> OTHERWISE
        }
    }

    /** How [event], as read, holds [put]: as sent, as before, or otherwise (changed, moved or missing). */
    private fun eventState(
        put: PendingAcceptEvent,
        event: EventDto?,
    ): String {
        val holds = { body: EventUpdateDto ->
            event != null &&
                event.name == body.name &&
                event.description == body.description &&
                event.planFolderId == body.planFolderId &&
                event.planWorkoutId == body.planWorkoutId
        }
        return when {
            holds(put.after) -> SENT
            holds(put.before) -> AS_BEFORE
            else -> OTHERWISE
        }
    }

    /** What [pending] writes: its workout, then its calendar event when it has one. */
    private fun writtenBy(pending: PendingAccept): List<WrittenObject> =
        listOfNotNull(
            WrittenObject(WrittenObject.WORKOUT, "${pending.workoutId}"),
            pending.event?.let { WrittenObject(WrittenObject.EVENT, "${it.eventId}") },
        )

    /** A browser Accept's [failedCall] failure that stays pending, as a request may still arrive. */
    private fun pendingFailure(
        failedCall: String,
        written: List<WrittenObject>,
        message: String,
        uncertain: List<WrittenObject> = emptyList(),
    ): AcceptResult.Failure = AcceptResult.Failure(failedCall, written, "$message $PENDING_CALENDAR_EDIT", uncertain, pending = true)

    /**
     * Drops from [pending]'s plan record the deviations involving its workout, as an Accept does once written (move SPEC
     * AC 152), unless it holds none; false when they could not be dropped.
     */
    private suspend fun recordAccepted(pending: PendingAccept): Boolean {
        val key = pending.folderId.toString()
        val involves = { d: AcceptedDeviationRecord -> d.workoutId == pending.workoutId || pending.workoutId in d.targets }
        return try {
            val stored = session.verificationPreferences.preferencesIo("read") { it.loadScoped(setOf(PreferenceResources.plan(key))) }
            if (stored.plans[key]
                    ?.acceptedDeviations
                    .orEmpty()
                    .any(involves)
            ) {
                retryingUpdate(true) {
                    session.verificationPreferences.preferencesIo("write") { store ->
                        store.updateScoped(setOf(PreferenceResources.plan(key))) { p ->
                            val record = p.plans[key] ?: return@updateScoped p
                            p.copy(
                                plans =
                                    p.plans + (key to record.copy(acceptedDeviations = record.acceptedDeviations.filterNot(involves))),
                            )
                        }
                    }
                }
            }
            true
        } catch (e: PreferencesException) {
            session.acceptLog("Accept ${pending.id} not recorded: ${e.message}")
            false
        }
    }

    private suspend fun finish(
        recovery: AcceptRecovery,
        pending: PendingAccept,
    ): Boolean =
        try {
            recovery.finish(pending)
        } catch (e: AcceptRecoveryException) {
            false
        }

    /** [result] of an Accept that sent nothing, once [pending] is released; an unreleased one the next reconcile releases. */
    private suspend fun released(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        result: AcceptResult,
    ): AcceptResult {
        if (!finish(recovery, pending)) session.acceptLog("Accept ${pending.id} sent nothing but stays reserved until reconciled")
        return result
    }

    /** The browser Accepts whose outcome is not yet established, [athleteId]'s or, when null, every athlete's; none on desktop. */
    suspend fun pendingAccepts(athleteId: String? = null): PendingEdits<PendingAccept> =
        try {
            PendingEdits.Listed(recovery?.pending(athleteId).orEmpty())
        } catch (e: AcceptRecoveryException) {
            PendingEdits.Failure(e.message.orEmpty())
        }

    /**
     * Settles every athlete's pending browser Accepts from fresh reads, each under that athlete's write lock and with GET
     * requests only: one that sent nothing is released, one whose writes all read back as sent is recorded and released,
     * and one whose workout was put back before its event was sent is released once the workout reads as before. Any
     * other stays pending, as a request may still arrive; [confirmCheckedAccept] releases it once the user has checked
     * intervals.icu. Desktop has none.
     */
    suspend fun reconcile(): List<PendingEditResult> {
        val recovery = recovery ?: return emptyList()
        val athletes =
            when (val listed = pendingAccepts()) {
                is PendingEdits.Failure -> return listOf(PendingEditResult.Failure(listed.message))
                is PendingEdits.Listed -> listed.pending.map { it.athleteId }.distinct()
            }
        return athletes.flatMap { athleteId ->
            session.writes.runOrBusy(athleteId, listOf(PendingEditResult.Busy)) {
                val pending =
                    try {
                        recovery.pending(athleteId)
                    } catch (e: AcceptRecoveryException) {
                        return@runOrBusy listOf(PendingEditResult.Failure(e.message.orEmpty()))
                    }
                pending.map { settle(recovery, it, checked = false) }
            }
        }
    }

    /**
     * Only after the user has checked intervals.icu and accepts that the request could still arrive: releases pending
     * Accept [id] with no write, under its athlete's write lock, dropping its workout's deviations first when the workout
     * reads back as written. Suggestions are then reviewed again from what intervals.icu holds.
     */
    suspend fun confirmCheckedAccept(id: String): PendingEditResult {
        val recovery = recovery ?: return PendingEditResult.NotPending
        val athleteId =
            when (val listed = pendingAccepts()) {
                is PendingEdits.Failure -> return PendingEditResult.Failure(listed.message)
                is PendingEdits.Listed -> listed.pending.firstOrNull { it.id == id }?.athleteId ?: return PendingEditResult.NotPending
            }
        return session.writes.runOrBusy(athleteId, PendingEditResult.Busy) {
            val pending =
                try {
                    recovery.pending(athleteId).firstOrNull { it.id == id }
                } catch (e: AcceptRecoveryException) {
                    return@runOrBusy PendingEditResult.Failure(e.message.orEmpty())
                }
            pending?.let { settle(recovery, it, checked = true) } ?: PendingEditResult.NotPending
        }
    }

    /** Browser week/calendar Accepts whose outcome is not yet established. */
    suspend fun pendingAcceptBatches(athleteId: String? = null): PendingEdits<PendingAcceptBatch> =
        try {
            PendingEdits.Listed(batchRecovery?.pending(athleteId).orEmpty())
        } catch (e: AcceptRecoveryException) {
            PendingEdits.Failure(e.message.orEmpty())
        }

    /** Reconciles browser Accept batches using reads only. */
    suspend fun reconcileAcceptBatches(): List<PendingEditResult> {
        val recovery = batchRecovery ?: return emptyList()
        val athletes =
            when (val listed = pendingAcceptBatches()) {
                is PendingEdits.Failure -> return listOf(PendingEditResult.Failure(listed.message))
                is PendingEdits.Listed -> listed.pending.map { it.athleteId }.distinct()
            }
        return athletes.flatMap { athleteId ->
            session.writes.runOrBusy(athleteId, listOf(PendingEditResult.Busy)) {
                val pending =
                    try {
                        recovery.pending(athleteId)
                    } catch (e: AcceptRecoveryException) {
                        return@runOrBusy listOf(PendingEditResult.Failure(e.message.orEmpty()))
                    }
                pending.map { settleBatch(recovery, it, checked = false) }
            }
        }
    }

    /** Explicitly releases a batch only after the user has checked intervals.icu. */
    suspend fun confirmCheckedAcceptBatch(id: String): PendingEditResult {
        val recovery = batchRecovery ?: return PendingEditResult.NotPending
        val athleteId =
            when (val listed = pendingAcceptBatches()) {
                is PendingEdits.Failure -> return PendingEditResult.Failure(listed.message)
                is PendingEdits.Listed ->
                    listed.pending.firstOrNull { it.id == id }?.athleteId ?: return PendingEditResult.NotPending
            }
        return session.writes.runOrBusy(athleteId, PendingEditResult.Busy) {
            val pending =
                try {
                    recovery.pending(athleteId).firstOrNull { it.id == id }
                } catch (e: AcceptRecoveryException) {
                    return@runOrBusy PendingEditResult.Failure(e.message.orEmpty())
                }
            pending?.let { settleBatch(recovery, it, checked = true) } ?: PendingEditResult.NotPending
        }
    }

    private suspend fun settleBatch(
        recovery: AcceptBatchRecovery,
        pending: PendingAcceptBatch,
        checked: Boolean,
    ): PendingEditResult =
        recovery.withPending(pending) {
            val states =
                try {
                    readBatchStates(pending, selection = null)
                } catch (e: IntervalsApiException) {
                    return@withPending PendingEditResult.Failure("Couldn't read intervals.icu: ${e.message}")
                }
            if (states == null) return@withPending PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
            val allAfter = states.all { it == SENT }
            if (allAfter) {
                if (!recordBatchAccepted(pending)) {
                    return@withPending PendingEditResult.Failure("The Accept landed, but its plan record could not be stored.")
                }
                return@withPending if (finishBatch(recovery, pending)) {
                    PendingEditResult.Settled
                } else {
                    PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
                }
            }
            if (pending.completedWrites == 0 && pending.inFlightWrite == null && states.all { it == AS_BEFORE }) {
                return@withPending if (finishBatch(recovery, pending)) {
                    PendingEditResult.Released
                } else {
                    PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
                }
            }
            if (!checked) return@withPending PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
            if (!recordBatchAccepted(pending, states)) {
                return@withPending PendingEditResult.Failure("The Accept was not released: its plan record could not be stored.")
            }
            if (!finishBatch(recovery, pending)) return@withPending PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
            val found =
                pending.writes
                    .mapIndexed { index, write ->
                        "${write.target.name.lowercase()} ${write.id} ${states[index]}"
                    }.joinToString()
            PendingEditResult.Checked("Read back: $found. Fix any that disagree in intervals.icu. $CHECKED_CALENDAR_EDIT")
        }

    private suspend fun recordBatchAccepted(
        pending: PendingAcceptBatch,
        states: List<String>? = null,
        workoutWriteIndices: Set<Int>? = null,
    ): Boolean {
        val folderId = pending.folderId ?: return true
        val writtenWorkoutIds =
            pending.writes
                .withIndex()
                .filter { (index, write) ->
                    write.target == PendingAcceptTarget.WORKOUT &&
                        (workoutWriteIndices?.contains(index) ?: (states == null || states[index] == SENT))
                }.map { (_, write) -> write.id }
                .distinct()
        return try {
            writtenWorkoutIds.forEach { id ->
                val key = folderId.toString()
                val resources = setOf(PreferenceResources.plan(key))
                val stored =
                    session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
                val involves = { d: AcceptedDeviationRecord -> d.workoutId == id || id in d.targets }
                if (stored.plans[key]
                        ?.acceptedDeviations
                        .orEmpty()
                        .any(involves)
                ) {
                    retryingUpdate(true) {
                        session.verificationPreferences.preferencesIo("write") { access ->
                            access.updateScoped(resources) { prefs ->
                                val record = prefs.plans[key] ?: return@updateScoped prefs
                                prefs.copy(
                                    plans =
                                        prefs.plans +
                                            (key to record.copy(acceptedDeviations = record.acceptedDeviations.filterNot(involves))),
                                )
                            }
                        }
                    }
                }
            }
            true
        } catch (e: PreferencesException) {
            session.acceptLog("Accept ${pending.id} not recorded: ${e.message}")
            false
        }
    }

    private suspend fun finishBatch(
        recovery: AcceptBatchRecovery,
        pending: PendingAcceptBatch,
    ): Boolean =
        try {
            recovery
                .pending(pending.athleteId)
                .firstOrNull { it.id == pending.id }
                ?.let { recovery.finish(it) } == true
        } catch (e: AcceptRecoveryException) {
            false
        }

    private suspend fun settle(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        checked: Boolean,
    ): PendingEditResult = recovery.withPending(pending) { settleExclusive(recovery, pending, checked) }

    private suspend fun settleExclusive(
        recovery: AcceptRecovery,
        pending: PendingAccept,
        checked: Boolean,
    ): PendingEditResult {
        val unreleased = PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
        if (!pending.sending) return if (finish(recovery, pending)) PendingEditResult.Released else unreleased
        // Once a restore is recorded the event PUT was never sent, so only the workout is read.
        val put = pending.event?.takeUnless { pending.restoring }
        val workout: PlanWorkout?
        val event: EventDto?
        try {
            workout =
                session.client
                    .getWorkouts(pending.ownerId, pending.folderId)
                    .firstOrNull { it.id == pending.workoutId }
                    ?.let(DtoMapping::workout)
            event = put?.let { e -> session.client.getEvents(pending.athleteId, e.date, e.date).firstOrNull { it.id == e.eventId } }
        } catch (e: IntervalsApiException) {
            return PendingEditResult.Failure("Couldn't read intervals.icu: ${e.message}")
        }
        val workoutState = workoutState(pending, workout)
        val eventState = put?.let { eventState(it, event) }
        val landed = workoutState == SENT && (eventState == null || eventState == SENT)
        when {
            // The workout PUT had landed before its restore was recorded: read as before, nothing of the Accept remains.
            pending.restoring && workoutState == AS_BEFORE ->
                return if (finish(recovery, pending)) PendingEditResult.Released else unreleased
            !pending.restoring && landed -> {
                if (!recordAccepted(
                        pending,
                    )
                ) {
                    return PendingEditResult.Failure("The Accept landed, but its plan record could not be stored.")
                }
                return if (finish(recovery, pending)) PendingEditResult.Settled else unreleased
            }
        }
        if (!checked) return PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
        // Once a restore is recorded the Accept is being undone, so its deviations stay.
        if (!pending.restoring && workoutState == SENT && !recordAccepted(pending)) {
            return PendingEditResult.Failure("Accept ${pending.id} not released: its plan record could not be stored.")
        }
        if (!finish(recovery, pending)) return unreleased
        val found =
            listOfNotNull(
                "workout ${pending.workoutId} $workoutState",
                put?.let { "event ${it.eventId} $eventState" },
            ).joinToString()
        return PendingEditResult.Checked("Read back: $found. Fix any that disagree in intervals.icu. $CHECKED_CALENDAR_EDIT")
    }

    /** Browser Accept for a plan week. Its full multi-workout intent is durable before the first PUT. */
    private suspend fun acceptRecoveredWeek(
        recovery: AcceptBatchRecovery,
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String,
    ): AcceptResult {
        val selection = session.selectionEpoch
        if (!selected(athleteId, selection)) return AcceptResult.Stale
        val edits = suggestion.weekEdits.filter { it.writable }.sortedBy { it.date }
        if (edits.isEmpty()) return AcceptResult.NotWritable("the suggestion has no workout edit")
        val pending =
            try {
                recovery.begin(
                    PendingAcceptBatch(
                        id = "",
                        athleteId = athleteId,
                        ownerId = session.analysisOwnerId,
                        folderId = ctx.folderId,
                        planResourceFolderId = ctx.folderId,
                        analysedToday = ctx.analysedToday,
                        workoutIds = edits.map { it.workoutId },
                        dates = edits.map { it.date },
                    ),
                ) ?: return AcceptResult.NotWritable(PENDING_CALENDAR_EDIT)
            } catch (e: AcceptRecoveryException) {
                return AcceptResult.NotWritable(e.message.orEmpty())
            }
        return recovery.withPending(pending) {
            val prepared =
                try {
                    prepareWeek(edits, ctx, athleteId, selection)
                } catch (e: IntervalsApiException) {
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending,
                        AcceptResult.Failure(
                            "${e.method} ${e.path}",
                            emptyList(),
                            "${e.method} ${e.path} failed (${e.message}); nothing was written.",
                        ),
                    )
                }
            if (prepared.refusal != null) return@withPending releaseUnsentBatch(recovery, pending, prepared.refusal)
            val editDates = edits.associate { it.workoutId to it.date }
            val writes = prepared.edits.flatMap { edit -> batchWrites(edit, checkNotNull(editDates[edit.workout.id])) }
            val expanded =
                try {
                    recovery.expand(pending, pending.copy(writes = writes, eventIds = writes.filterEvents().map { it.id }))
                        ?: return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.NotWritable(PENDING_CALENDAR_EDIT))
                } catch (e: AcceptRecoveryException) {
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending.copy(writes = writes, eventIds = writes.filterEvents().map { it.id }),
                        AcceptResult.NotWritable("${e.message} Nothing was written."),
                    )
                }
            val executed =
                when (val result = executeBatch(recovery, expanded, selection)) {
                    is BatchExecution.Failed -> return@withPending result.result
                    is BatchExecution.Completed -> result.pending
                }
            val states =
                try {
                    readBatchStates(executed, selection)
                } catch (e: IntervalsApiException) {
                    val deviationsDropped = recordBatchAccepted(recovery, executed)
                    return@withPending batchFailure(
                        executed,
                        "${e.method} ${e.path}",
                        "The workouts were written, but ${e.method} ${e.path} failed (${e.message}), so they are unverified." +
                            if (deviationsDropped) "" else " $DEVIATIONS_NOT_DROPPED",
                    )
                }
                    ?: return@withPending batchFailure(
                        executed,
                        PREFERENCES_CALL,
                        "The selected athlete changed before the workouts could be verified.",
                    )
            if (states.any { it != SENT }) {
                return@withPending batchFailure(
                    executed,
                    "GET /athlete/${executed.ownerId}/workouts",
                    "The week Accept did not read back as written.",
                )
            }
            if (!selected(athleteId, selection)) {
                return@withPending batchFailure(
                    executed,
                    PREFERENCES_CALL,
                    "The selected athlete changed before the plan record was updated.",
                )
            }
            if (!recordBatchAccepted(recovery, executed)) {
                return@withPending batchFailure(
                    executed,
                    PREFERENCES_CALL,
                    "The workouts were written, but their accepted deviations could not be stored.",
                )
            }
            if (!selected(athleteId, selection)) {
                return@withPending batchFailure(executed, PREFERENCES_CALL, "The selected athlete changed before verification.")
            }
            val report =
                try {
                    if (!selected(athleteId, selection)) {
                        return@withPending batchFailure(executed, PREFERENCES_CALL, "The selected athlete changed before verification.")
                    }
                    val current =
                        recovery.pending(athleteId).firstOrNull { it.id == executed.id }
                            ?: return@withPending batchFailure(executed, PREFERENCES_CALL, PENDING_CALENDAR_EDIT)
                    recovery.withPending(current) {
                        verifier.run(
                            ctx.folderId,
                            ctx.expectedWorkoutCount,
                            ctx.method,
                            ctx.raceDate,
                            VerificationScope.AfterAccept(
                                executed.workoutIds.toSet(),
                                ctx.preEditLongRunFlagged,
                                ctx.preEditStartDate,
                            ),
                            athleteId,
                        )
                    }
                } catch (e: IntervalsApiException) {
                    val failed = "${e.method} ${e.path}"
                    return@withPending batchFailure(executed, failed, "$failed failed after the workouts were written (${e.message}).")
                } catch (e: PreferencesException) {
                    return@withPending batchFailure(executed, PREFERENCES_CALL, "${e.message}; the workouts remain pending.")
                }
            if (!selected(athleteId, selection)) {
                return@withPending batchFailure(executed, PREFERENCES_CALL, "The selected athlete changed before the Accept was recorded.")
            }
            if (!finishBatch(recovery, executed)) {
                return@withPending batchFailure(executed, PREFERENCES_CALL, "The workouts were written and read back.")
            }
            val written = executed.writes.map(::writtenObject)
            if (report.passed) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
        }
    }

    /** Browser Accept for one loose calendar workout. */
    private suspend fun acceptRecoveredCalendar(
        recovery: AcceptBatchRecovery,
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
    ): AcceptResult {
        val before = suggestion.before ?: return AcceptResult.NotWritable("the suggestion has no workout edit")
        val after = suggestion.after ?: return AcceptResult.NotWritable("the suggestion has no workout edit")
        val eventId = suggestion.targetWorkoutId ?: return AcceptResult.NotWritable("the suggestion has no workout edit")
        val date = suggestion.targetDate ?: return AcceptResult.NotWritable("the suggestion has no workout edit")
        val edit = CalendarEventEdit(athleteId, eventId, date, before, after)
        return acceptRecoveredCalendarBatch(recovery, listOf(edit), check, athleteId, "calendar workout")
    }

    /** Browser Accept for all loose calendar workouts on one week card. */
    private suspend fun acceptRecoveredCalendarWeek(
        recovery: AcceptBatchRecovery,
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
    ): AcceptResult {
        val edits =
            suggestion.weekEdits.filter { it.writable }.sortedBy { it.date }.map {
                CalendarEventEdit(athleteId, it.workoutId, it.date, it.before, it.after)
            }
        if (edits.isEmpty()) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return acceptRecoveredCalendarBatch(recovery, edits, check, athleteId, "calendar workouts")
    }

    private suspend fun acceptRecoveredCalendarBatch(
        recovery: AcceptBatchRecovery,
        edits: List<CalendarEventEdit>,
        check: CalendarCheck,
        athleteId: String,
        label: String,
    ): AcceptResult {
        val selection = session.selectionEpoch
        if (!selected(athleteId, selection)) return AcceptResult.Stale
        val pending =
            try {
                recovery.begin(
                    PendingAcceptBatch(
                        id = "",
                        athleteId = athleteId,
                        ownerId = session.analysisOwnerId,
                        planResourceFolderId = check.appliedFolderId,
                        analysedToday = check.analysedToday,
                        eventIds = edits.map { it.eventId },
                        dates = edits.map { it.date },
                    ),
                ) ?: return AcceptResult.NotWritable(PENDING_CALENDAR_EDIT)
            } catch (e: AcceptRecoveryException) {
                return AcceptResult.NotWritable(e.message.orEmpty())
            }
        return recovery.withPending(pending) {
            val today =
                try {
                    if (!selected(athleteId, selection)) return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
                    session.verificationToday(session.verificationTrainingPlan(athleteId))
                } catch (e: IntervalsApiException) {
                    val failed = "${e.method} ${e.path}"
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending,
                        AcceptResult.Failure(failed, emptyList(), "$failed failed (${e.message}); nothing was written."),
                    )
                }
            if (!selected(athleteId, selection)) return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
            if (edits.first().date < today) {
                return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.NotWritable(PAST_WORKOUT_REASON))
            }
            val resources =
                buildSet {
                    add(PreferenceResources.athlete(athleteId))
                    check.appliedFolderId?.let { add(PreferenceResources.plan("$it")) }
                }
            val settings =
                try {
                    session.verificationPreferences
                        .preferencesIo("read") { it.loadScoped(resources) }
                        .settings(athleteId)
                        .forAccept()
                } catch (e: PreferencesException) {
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending,
                        AcceptResult.Failure(PREFERENCES_CALL, emptyList(), "${e.message}; nothing was written."),
                    )
                }
            if (!selected(athleteId, selection)) return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
            if (settings != check.analysedSettings) {
                return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
            }
            val now =
                try {
                    session.client.getEvents(athleteId, edits.first().date, edits.last().date)
                } catch (e: IntervalsApiException) {
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending,
                        AcceptResult.NotWritable(CALENDAR_UNREAD_REASON),
                    )
                }
            if (!selected(athleteId, selection)) return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
            if (edits.any { edit ->
                    val event = now.eventOf(edit)
                    event == null || event.name.orEmpty() != edit.before.name || event.description != edit.before.text
                }
            ) {
                return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.Stale)
            }
            val writes =
                edits.map { edit ->
                    val event = checkNotNull(now.eventOf(edit))
                    PendingAcceptWrite(
                        target = PendingAcceptTarget.EVENT,
                        id = event.id,
                        date = edit.date,
                        eventAfter = edit.body(edit.after),
                        eventBefore =
                            EventUpdateDto(
                                name = event.name,
                                description = event.description,
                                planFolderId = event.planFolderId,
                                planWorkoutId = event.planWorkoutId,
                            ),
                    )
                }
            val expanded =
                try {
                    recovery.expand(pending, pending.copy(writes = writes))
                        ?: return@withPending releaseUnsentBatch(recovery, pending, AcceptResult.NotWritable(PENDING_CALENDAR_EDIT))
                } catch (e: AcceptRecoveryException) {
                    return@withPending releaseUnsentBatch(
                        recovery,
                        pending.copy(writes = writes),
                        AcceptResult.NotWritable("${e.message} Nothing was written."),
                    )
                }
            val executed =
                when (val result = executeBatch(recovery, expanded, selection)) {
                    is BatchExecution.Failed -> return@withPending result.result
                    is BatchExecution.Completed -> result.pending
                }
            val states =
                try {
                    readBatchStates(executed, selection)
                } catch (e: IntervalsApiException) {
                    val failed = "${e.method} ${e.path}"
                    return@withPending batchFailure(
                        executed,
                        failed,
                        "The $label were written, but $failed failed (${e.message}), so they are unverified.",
                    )
                }
                    ?: return@withPending batchFailure(
                        executed,
                        PREFERENCES_CALL,
                        "The selected athlete changed before the calendar could be verified.",
                    )
            if (states.any { it != SENT }) {
                return@withPending batchFailure(executed, "GET /athlete/$athleteId/events", "The $label did not read back as written.")
            }
            if (!selected(athleteId, selection)) {
                return@withPending batchFailure(executed, PREFERENCES_CALL, "The selected athlete changed before the Accept was recorded.")
            }
            if (!finishBatch(recovery, executed)) {
                return@withPending batchFailure(executed, PREFERENCES_CALL, "The $label were written and read back.")
            }
            val report =
                VerificationReport(
                    listOf(
                        if (edits.size == 1) CALENDAR_READ_BACK else CALENDAR_WEEK_READ_BACK,
                    ),
                )
            AcceptResult.Success(edits.map { WrittenObject(WrittenObject.EVENT, "${it.eventId}") }, report)
        }
    }

    private data class WeekPreparation(
        val edits: List<InPlaceEdit> = emptyList(),
        val refusal: AcceptResult? = null,
    )

    private sealed interface BatchExecution {
        data class Completed(
            val pending: PendingAcceptBatch,
        ) : BatchExecution

        data class Failed(
            val result: AcceptResult,
        ) : BatchExecution
    }

    private suspend fun prepareWeek(
        edits: List<WeekEdit>,
        ctx: AcceptContext,
        athleteId: String,
        selection: Long,
    ): WeekPreparation {
        if (!selected(athleteId, selection)) return WeekPreparation(refusal = AcceptResult.Stale)
        val pre = session.verificationTrainingPlan(athleteId)
        if (!selected(athleteId, selection)) return WeekPreparation(refusal = AcceptResult.Stale)
        val today = session.verificationToday(pre)
        if (edits.first().date < today) return WeekPreparation(refusal = AcceptResult.NotWritable(PAST_WORKOUT_REASON))
        val read = session.analysedFolder(ctx, athleteId) ?: return WeekPreparation(refusal = AcceptResult.Stale)
        if (!selected(athleteId, selection)) return WeekPreparation(refusal = AcceptResult.Stale)
        val slots =
            edits.map { edit ->
                val current = read.workouts.firstOrNull { it.id == edit.workoutId } ?: return WeekPreparation(refusal = AcceptResult.Stale)
                val before = RulesEngine.snapshot(current)
                val unchanged =
                    read.folder.startDate?.plus(current.day.toLong(), DateTimeUnit.DAY) == edit.date &&
                        before.name == edit.before.name &&
                        before.text == edit.before.text
                if (!unchanged) return WeekPreparation(refusal = AcceptResult.Stale)
                Triple(current, before, edit.after)
            }
        val planned =
            if (pre.trainingPlanId == ctx.folderId) {
                if (slots.any { (workout, before) -> !restorable(workout, before) }) {
                    return WeekPreparation(refusal = AcceptResult.NotWritable(UNRESTORABLE_REASON))
                }
                val events =
                    try {
                        if (!selected(athleteId, selection)) return WeekPreparation(refusal = AcceptResult.Stale)
                        session.client.getEvents(athleteId, today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR))
                    } catch (e: IntervalsApiException) {
                        return WeekPreparation(refusal = AcceptResult.NotWritable(EVENTS_UNREAD_REASON))
                    }
                if (!selected(athleteId, selection)) return WeekPreparation(refusal = AcceptResult.Stale)
                slots.map { (workout, before, after) ->
                    val found =
                        workoutEvents(read, workout.id, athleteId, events).singleOrNull()
                            ?: return WeekPreparation(
                                refusal =
                                    AcceptResult.NotWritable(
                                        eventCountReason(workoutEvents(read, workout.id, athleteId, events).size),
                                    ),
                            )
                    if (!found.holds(before, workout)) return WeekPreparation(refusal = AcceptResult.NotWritable(EVENT_CHANGED_REASON))
                    InPlaceEdit(athleteId, pre, workout, before, after, found)
                }
            } else {
                slots.map { (workout, before, after) -> InPlaceEdit(athleteId, pre, workout, before, after, null) }
            }
        return WeekPreparation(edits = planned)
    }

    private fun batchWrites(
        edit: InPlaceEdit,
        date: LocalDate,
    ): List<PendingAcceptWrite> =
        listOf(
            PendingAcceptWrite(
                target = PendingAcceptTarget.WORKOUT,
                id = edit.workout.id,
                date,
                workoutAfter = WorkoutUpdateDto(edit.after.name, edit.after.text),
                workoutBefore = WorkoutUpdateDto(edit.before.name, edit.before.text),
            ),
        ) +
            listOfNotNull(
                edit.event?.let { event ->
                    PendingAcceptWrite(
                        target = PendingAcceptTarget.EVENT,
                        id = event.id,
                        date = DtoMapping.event(event).date,
                        eventAfter =
                            EventUpdateDto(
                                name = edit.after.name,
                                description = edit.after.text,
                                planFolderId = event.planFolderId,
                                planWorkoutId = event.planWorkoutId,
                            ),
                        eventBefore =
                            EventUpdateDto(
                                name = event.name,
                                description = event.description,
                                planFolderId = event.planFolderId,
                                planWorkoutId = event.planWorkoutId,
                            ),
                    )
                },
            )

    private suspend fun executeBatch(
        recovery: AcceptBatchRecovery,
        initial: PendingAcceptBatch,
        selection: Long,
    ): BatchExecution {
        var pending = initial
        while (pending.completedWrites < pending.writes.size) {
            if (!selected(pending.athleteId, selection)) {
                return BatchExecution.Failed(batchFailure(pending, PREFERENCES_CALL, "The selected athlete changed before the next write."))
            }
            val index = pending.completedWrites
            val wasInFlight = pending.inFlightWrite == index
            val write = pending.writes[index]
            val before =
                try {
                    batchWriteState(pending, write, selection)
                } catch (e: IntervalsApiException) {
                    return BatchExecution.Failed(
                        batchFailure(
                            pending,
                            "${e.method} ${e.path}",
                            "Could not check the next change before writing it (${e.message}).",
                        ),
                    )
                }
                    ?: return BatchExecution.Failed(
                        batchFailure(pending, PREFERENCES_CALL, "The selected athlete changed before the next write."),
                    )
            if (before == SENT) {
                if (!selected(pending.athleteId, selection)) {
                    return BatchExecution.Failed(
                        batchFailure(pending, PREFERENCES_CALL, "The selected athlete changed before the write was recorded."),
                    )
                }
                pending = recovery.advance(pending, pending.copy(completedWrites = index + 1, inFlightWrite = null))
                    ?: return BatchExecution.Failed(
                        batchFailure(pending, PREFERENCES_CALL, "The Accept's browser safety record could not be updated."),
                    )
                continue
            }
            if (wasInFlight) {
                return BatchExecution.Failed(
                    batchFailure(pending, "GET intervals.icu", "The earlier request remains unresolved; it will not be resent."),
                )
            }
            if (before != AS_BEFORE) {
                return if (pending.completedWrites == 0 && pending.inFlightWrite == null) {
                    BatchExecution.Failed(releaseUnsentBatch(recovery, pending, AcceptResult.Stale))
                } else {
                    BatchExecution.Failed(batchFailure(pending, "GET intervals.icu", "A later target changed before it could be written."))
                }
            }
            val call =
                when (write.target) {
                    PendingAcceptTarget.WORKOUT -> "PUT /athlete/${pending.ownerId}/workouts/${write.id}"
                    PendingAcceptTarget.EVENT -> "PUT /athlete/${pending.athleteId}/events/${write.id}"
                }
            var requestFailure: IntervalsApiException? = null
            try {
                if (!selected(pending.athleteId, selection)) {
                    return BatchExecution.Failed(batchFailure(pending, call, "The selected athlete changed before the next write."))
                }
                pending =
                    recovery.advance(pending, pending.copy(inFlightWrite = index))
                        ?: return BatchExecution.Failed(
                            batchFailure(pending, PREFERENCES_CALL, "The Accept's browser safety record could not be updated."),
                        )
                when (write.target) {
                    PendingAcceptTarget.WORKOUT ->
                        session.client.updateWorkout(pending.ownerId, write.id, checkNotNull(write.workoutAfter))
                    PendingAcceptTarget.EVENT ->
                        session.client.updateEvent(pending.athleteId, write.id, checkNotNull(write.eventAfter))
                }
            } catch (e: IntervalsApiException) {
                requestFailure = e
            }
            var readBackFailure: IntervalsApiException? = null
            val after =
                try {
                    batchWriteState(pending, write, selection)
                } catch (e: IntervalsApiException) {
                    readBackFailure = e
                    null
                }
            if (readBackFailure != null) {
                val unverifiedWorkoutWrites =
                    (0 until pending.completedWrites).toSet() +
                        listOfNotNull(
                            index.takeIf { write.target == PendingAcceptTarget.WORKOUT },
                            pending.writes
                                .indexOfFirst {
                                    it.target == PendingAcceptTarget.WORKOUT &&
                                        it.id == (write.eventBefore?.planWorkoutId ?: write.eventAfter?.planWorkoutId)
                                }.takeIf { write.target == PendingAcceptTarget.EVENT && it >= 0 },
                        )
                val deviationsDropped =
                    if (pending.folderId != null) {
                        recordBatchAccepted(recovery, pending, unverifiedWorkoutWrites)
                    } else {
                        true
                    }
                val e = checkNotNull(readBackFailure)
                val failed = "${e.method} ${e.path}"
                return BatchExecution.Failed(
                    batchFailure(
                        pending,
                        failed,
                        "$failed failed after the writes; the batch is unverified." +
                            if (deviationsDropped) "" else " $DEVIATIONS_NOT_DROPPED",
                    ),
                )
            }
            if (after != SENT || !selected(pending.athleteId, selection)) {
                val failure = requestFailure
                return BatchExecution.Failed(
                    batchFailure(
                        pending,
                        call,
                        failure?.let { "$call failed (${it.message}); the batch is still pending and no request will be resent." }
                            ?: "The change did not read back as written; the batch remains pending.",
                    ),
                )
            }
            if (!selected(pending.athleteId, selection)) {
                return BatchExecution.Failed(
                    batchFailure(pending, call, "The selected athlete changed after the write; the batch remains pending."),
                )
            }
            pending =
                recovery.advance(pending, pending.copy(completedWrites = index + 1, inFlightWrite = null))
                    ?: return BatchExecution.Failed(
                        batchFailure(
                            pending,
                            PREFERENCES_CALL,
                            "The write completed, but its browser safety record could not be updated.",
                        ),
                    )
        }
        return BatchExecution.Completed(pending)
    }

    private suspend fun readBatchStates(
        pending: PendingAcceptBatch,
        selection: Long?,
    ): List<String>? {
        val states = mutableListOf<String>()
        for (write in pending.writes) {
            if (selection != null && !selected(pending.athleteId, selection)) return null
            states += batchWriteState(pending, write, selection) ?: return null
        }
        return states
    }

    private suspend fun batchWriteState(
        pending: PendingAcceptBatch,
        write: PendingAcceptWrite,
        selection: Long?,
    ): String? {
        if (selection != null && !selected(pending.athleteId, selection)) return null
        return when (write.target) {
            PendingAcceptTarget.WORKOUT -> {
                val folderId = checkNotNull(pending.folderId)
                val workout =
                    session.client
                        .getWorkouts(pending.ownerId, folderId)
                        .firstOrNull { it.id == write.id }
                        ?.let(DtoMapping::workout)
                if (selection != null && !selected(pending.athleteId, selection)) return null
                when {
                    workout == null -> OTHERWISE
                    workout.name == checkNotNull(write.workoutAfter).name &&
                        workout.description == write.workoutAfter.description -> SENT
                    RulesEngine.snapshot(workout).let {
                        it.name == checkNotNull(write.workoutBefore).name && it.text == write.workoutBefore.description
                    } -> AS_BEFORE
                    else -> OTHERWISE
                }
            }
            PendingAcceptTarget.EVENT -> {
                val event =
                    session.client
                        .getEvents(pending.athleteId, write.date, write.date)
                        .firstOrNull { it.id == write.id }
                if (selection != null && !selected(pending.athleteId, selection)) return null
                if (event == null || event.category != "WORKOUT" || DtoMapping.event(event).date != write.date) {
                    OTHERWISE
                } else {
                    val before = checkNotNull(write.eventBefore)
                    val loose = before.planFolderId == null && before.planWorkoutId == null
                    val validLink =
                        if (loose) {
                            event.planFolderId == null && event.planWorkoutId == null
                        } else {
                            event.planFolderId == before.planFolderId && event.planWorkoutId == before.planWorkoutId
                        }
                    if (!validLink) {
                        OTHERWISE
                    } else {
                        eventState(
                            PendingAcceptEvent(
                                write.id,
                                write.date,
                                checkNotNull(write.eventAfter),
                                checkNotNull(write.eventBefore),
                            ),
                            event,
                        )
                    }
                }
            }
        }
    }

    private fun batchFailure(
        pending: PendingAcceptBatch,
        failedCall: String,
        message: String,
    ): AcceptResult.Failure {
        val written = pending.writes.take(pending.completedWrites).map(::writtenObject)
        val uncertain = pending.inFlightWrite?.let { pending.writes.getOrNull(it)?.let(::writtenObject) }
        return AcceptResult.Failure(
            failedCall,
            written,
            "$message $PENDING_CALENDAR_EDIT",
            listOfNotNull(uncertain),
            pending = true,
        )
    }

    private fun writtenObject(write: PendingAcceptWrite): WrittenObject =
        when (write.target) {
            PendingAcceptTarget.WORKOUT -> WrittenObject(WrittenObject.WORKOUT, "${write.id}")
            PendingAcceptTarget.EVENT -> WrittenObject(WrittenObject.EVENT, "${write.id}")
        }

    private suspend fun releaseUnsentBatch(
        recovery: AcceptBatchRecovery,
        pending: PendingAcceptBatch,
        result: AcceptResult,
    ): AcceptResult =
        if (finishBatch(recovery, pending)) result else batchFailure(pending, PREFERENCES_CALL, "$UNRELEASED Nothing was written.")

    private fun selected(
        athleteId: String,
        selection: Long,
    ): Boolean = session.selectedAthleteId.value == athleteId && session.selectionEpoch == selection

    private fun List<PendingAcceptWrite>.filterEvents(): List<PendingAcceptWrite> = filter { it.target == PendingAcceptTarget.EVENT }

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
        selectionEpoch: Long? = null,
    ): AcceptResult {
        if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return AcceptResult.Stale
        if (suggestion.writable && suggestion.action == SuggestionAction.TrimWeek) {
            if (batchRecovery != null) {
                return session.writes.runOrBusy(athleteId, AcceptResult.Busy) {
                    if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return@runOrBusy AcceptResult.Stale
                    acceptRecoveredCalendarWeek(batchRecovery, suggestion, check, athleteId)
                }
            }
            if (recovery != null) return AcceptResult.NotWritable("Calendar workout Accept is not yet available in the browser.")
            return acceptCalendarWeek(suggestion, check, athleteId)
        }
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
        if (batchRecovery != null) {
            return session.writes.runOrBusy(athleteId, AcceptResult.Busy) {
                if (selectionEpoch != null && !selected(athleteId, selectionEpoch)) return@runOrBusy AcceptResult.Stale
                acceptRecoveredCalendar(batchRecovery, suggestion, check, athleteId)
            }
        }
        if (recovery != null) return AcceptResult.NotWritable("Calendar workout Accept is not yet available in the browser.")
        val edit = CalendarEventEdit(athleteId, eventId, date, before, after)
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) { acceptCalendarExclusive(edit, check) }
    }

    private suspend fun acceptCalendarExclusive(
        edit: CalendarEventEdit,
        check: CalendarCheck,
    ): AcceptResult {
        val athleteId = edit.athleteId
        if (edit.date <
            session.verificationToday(session.verificationTrainingPlan(athleteId))
        ) {
            return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        }
        val settings =
            session.verificationPreferences
                .preferencesIo("read") { it.loadScoped(setOf(PreferenceResources.athlete(athleteId))) }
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
            session.acceptLog("Accept stopped: ${failure.message}")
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
        if (edits.first().date < session.verificationToday(session.verificationTrainingPlan(athleteId))) {
            return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        }
        val settings =
            session.verificationPreferences
                .preferencesIo("read") { it.loadScoped(setOf(PreferenceResources.athlete(athleteId))) }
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
            session.acceptLog("Accept stopped: ${failure.message}")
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
        val pre = session.verificationTrainingPlan(athleteId)
        val today = session.verificationToday(pre)
        if (edits.first().date < today) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        val read = session.analysedFolder(ctx, athleteId) ?: return AcceptResult.Stale
        val slots =
            edits.map { edit ->
                val current = read.workouts.firstOrNull { it.id == edit.workoutId } ?: return AcceptResult.Stale
                val before = RulesEngine.snapshot(current)
                val unchanged =
                    read.folder.startDate?.plus(current.day.toLong(), DateTimeUnit.DAY) == edit.date &&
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
                        session.client.getEvents(athleteId, today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR))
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
            session.acceptLog("Accept stopped: ${failure.message}")
            throw e
        }
        val written = done.flatMap { it.objects() }
        val ids = done.map { it.workout.id }
        val dropped =
            try {
                ids.forEach { dropDeviations(ctx, it) }
                true
            } catch (e: PreferencesException) {
                session.acceptLog("Accepted deviations of workouts $ids not dropped: ${e.message}")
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
        val call = "PUT /athlete/${session.analysisOwnerId}/workouts/${edit.workout.id}"
        try {
            session.client.updateWorkout(
                session.analysisOwnerId,
                edit.workout.id,
                WorkoutUpdateDto(name = edit.after.name, description = edit.after.text),
            )
        } catch (e: IntervalsApiException) {
            if (!e.mayHaveLanded) return writeFailure(call, emptyList(), WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}"), e)
            return restored(edit, false, call, "$call failed (${e.message}).")
        } catch (e: Throwable) {
            val failure = restored(edit, false, call, "The Accept stopped (${e::class.simpleName}).")
            session.acceptLog("Accept stopped: ${failure.message}")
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
            restored = failure.restored + earlier.restored,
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
        workoutEvents(
            read,
            workoutId,
            athleteId,
            session.client.getEvents(athleteId, today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR)),
        )

    /** [workoutEvents] among [raw], the athlete's events from today on. */
    private fun workoutEvents(
        read: AnalysedRead,
        workoutId: Long,
        athleteId: String,
        raw: List<EventDto>,
    ): List<EventDto> {
        val mapped = MovedEvents.of(read.record, read.folder.id, session.analysisOwnerId, athleteId, raw.map(DtoMapping::event))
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
        val workoutCall = "PUT /athlete/${session.analysisOwnerId}/workouts/${edit.workout.id}"
        val eventCall = "PUT /athlete/$athleteId/events/${event.id}"
        var eventSent = false
        try {
            try {
                session.client.updateWorkout(
                    session.analysisOwnerId,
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
                    session.verificationTrainingPlan(athleteId)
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
                putEvent(edit, body)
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
            session.acceptLog("Accept stopped: ${failure.message}")
            throw e
        }
    }

    /** [edit]'s calendar event PUT in place with [body], the one send desktop and browser Accepts share. */
    private suspend fun putEvent(
        edit: InPlaceEdit,
        body: EventUpdateDto,
    ) {
        val athleteId = edit.athleteId
        session.client.updateEvent(athleteId, checkNotNull(edit.event).id, body)
    }

    /** The read-back call and the object, of [edit]'s workout then its event, that does not hold its after text, or null. */
    private suspend fun readBackMismatch(edit: InPlaceEdit): Pair<String, String>? {
        val (after, event) = edit.after to checkNotNull(edit.event)
        workoutMismatch(edit.workout, after)?.let { return it }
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

    /** The read-back call and [workout], when it does not hold [after]'s name and text, or null. */
    private suspend fun workoutMismatch(
        workout: PlanWorkout,
        after: WorkoutSnapshot,
    ): Pair<String, String>? {
        val back = session.folderWorkouts(workout.folderId).firstOrNull { it.id == workout.id }
        return if (back?.name != after.name || back.description != after.text) {
            "GET /athlete/${session.analysisOwnerId}/workouts" to "workout ${workout.id}"
        } else {
            null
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
        return AcceptResult.Failure(failedCall, left, "$head ${sentences.joinToString(" ")}", unread, restored = restored)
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
                Restore.of { session.client.updateWorkout(session.analysisOwnerId, edit.workout.id, original) }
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
            session.acceptLog("Accepted deviations of workouts $workoutIds not dropped: ${e.message}")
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
        session.verificationPreferences.preferencesIo("write") { store ->
            store.updateScoped(setOf(PreferenceResources.plan(key))) { p ->
                val record = p.plans[key] ?: return@updateScoped p
                p.copy(plans = p.plans + (key to record.copy(acceptedDeviations = record.acceptedDeviations.filterNot(involves))))
            }
        }
    }

    companion object {
        const val BROWSER_WRITE_RECOVERY = "Accept is unavailable until browser write recovery is configured."

        private const val UNRELEASED = "Its browser safety record could not be released; reconcile it before retrying."
        private const val SENT = "as written"
        private const val AS_BEFORE = "as before"
        private const val OTHERWISE = "changed or missing"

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
