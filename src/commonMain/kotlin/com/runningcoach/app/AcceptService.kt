package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.data.loadScoped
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
        val after = suggestion.after
        val workoutId = suggestion.targetWorkoutId
        if (after == null || workoutId == null) return AcceptResult.NotWritable("the suggestion has no workout edit")
        return session.writes.runOrBusy(athleteId, AcceptResult.Busy) {
            if (recovery != null) return@runOrBusy acceptRecovered(recovery, suggestion, after, workoutId, ctx, athleteId)
            acceptExclusive(suggestion, after, workoutId, ctx, athleteId)
        }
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
            writeInPlace(InPlaceEdit(athleteId, ready.pre, ready.current, ready.before, after, event))?.let { return it }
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
                before.text == suggestion.before?.text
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
    ): AcceptResult {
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
        sendRecorded(recovery, sending, ready.current, after, edit)?.let { return it }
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
    ): AcceptResult? {
        val put = checkNotNull(pending.workoutPut)
        val workoutCall = "PUT /athlete/${pending.ownerId}/workouts/${pending.workoutId}"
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
        if (now == null || !(now.sameAs(edit.event) || now.holdsEdit(edit))) {
            return EventStep.Stopped(
                restoreRecorded(recovery, pending, edit, eventsCall, "${EVENT_CHANGED_REASON.replaceFirstChar { it.uppercase() }}."),
            )
        }
        if (!now.sameAs(edit.event)) {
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
                        store.update { p ->
                            val record = p.plans[key] ?: return@update p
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
        if (recovery != null) return AcceptResult.NotWritable("Calendar workout Accept is not yet available in the browser.")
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
    ): AcceptResult.Failure {
        val event = WrittenObject(WrittenObject.EVENT, "${edit.eventId}")
        val outcome =
            withContext(NonCancellable) {
                val now =
                    try {
                        calendarEventNow(edit)
                    } catch (e: IntervalsApiException) {
                        return@withContext Restore.UNREAD
                    }
                when {
                    now != null && now.isLooseRun() && now.holds(edit.after) ->
                        Restore.of { session.client.updateEvent(edit.athleteId, edit.eventId, edit.body(edit.before)) }
                    now != null && now.holds(edit.before) -> Restore.UNCHANGED
                    else -> Restore.CHANGED_SINCE
                }
            }
        val name = "calendar event ${edit.eventId}"
        val left = listOf(event).takeIf { outcome == Restore.CHANGED_SINCE || outcome == Restore.FAILED }.orEmpty()
        val unread = listOf(event).takeIf { outcome == Restore.UNREAD }.orEmpty()
        return AcceptResult.Failure(failedCall, left, "$head ${outcome.sentence(name)}", unread)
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
    ): List<EventDto> {
        val raw = session.client.getEvents(athleteId, today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR))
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
    private suspend fun writeInPlace(edit: InPlaceEdit): AcceptResult.Failure? {
        val athleteId = edit.athleteId
        val workoutCall = "PUT /athlete/${session.analysisOwnerId}/workouts/${edit.workout.id}"
        val eventCall = "PUT /athlete/$athleteId/events/${edit.event.id}"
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
            if (now == null || !(now.sameAs(edit.event) || now.holdsEdit(edit))) {
                return restored(edit, false, eventsCall, "${EVENT_CHANGED_REASON.replaceFirstChar { it.uppercase() }}.")
            }
            eventSent = true
            val body =
                EventUpdateDto(
                    name = edit.after.name,
                    description = edit.after.text,
                    planFolderId = edit.event.planFolderId,
                    planWorkoutId = edit.event.planWorkoutId,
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
            val failed = "${e.method} ${e.path}"
            val written =
                listOf(WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}"), WrittenObject(WrittenObject.EVENT, "${edit.event.id}"))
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
        session.client.updateEvent(athleteId, edit.event.id, body)
    }

    /** The read-back call and the object, of [edit]'s workout then its event, that does not hold its after text, or null. */
    private suspend fun readBackMismatch(edit: InPlaceEdit): Pair<String, String>? {
        val (after, event) = edit.after to edit.event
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
        val date = DtoMapping.event(edit.event).date
        return session.client.getEvents(edit.athleteId, date, date).firstOrNull {
            it.id ==
                edit.event.id
        }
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
        val outcomes =
            withContext(NonCancellable) {
                listOfNotNull(
                    (WrittenObject(WrittenObject.EVENT, "${edit.event.id}") to restoreEvent(edit)).takeIf { eventToo },
                    WrittenObject(WrittenObject.WORKOUT, "${edit.workout.id}") to restoreWorkout(edit),
                )
            }
        val named = { o: WrittenObject -> if (o.type == WrittenObject.EVENT) "calendar event ${o.id}" else "workout ${o.id}" }
        val sentences =
            listOfNotNull(
                outcomes
                    .filter { it.second == Restore.RESTORED }
                    .takeIf { it.isNotEmpty() }
                    ?.let { done -> "Restored ${done.joinToString(" and ") { named(it.first) }} to the text before the edit." },
            ) +
                outcomes.filter { it.second != Restore.RESTORED }.map { (o, r) -> r.sentence(named(o)) }
        val left = outcomes.filter { it.second == Restore.CHANGED_SINCE || it.second == Restore.FAILED }.map { it.first }
        val unread = outcomes.filter { it.second == Restore.UNREAD }.map { it.first }
        val check =
            " The workout and its calendar event may disagree; check them in intervals.icu.".takeIf {
                left.isNotEmpty() ||
                    unread.isNotEmpty()
            }
        return AcceptResult.Failure(failedCall, left, "$head ${sentences.joinToString(" ")}${check.orEmpty()}", unread)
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
        // Its plan links are sent back with its text, so one whose links changed since is left as it is too.
        val linked = event?.takeIf { it.linkedAs(edit.event) }
        return when {
            linked != null && linked.name == edit.after.name && linked.description == edit.after.text -> {
                // It held the workout's name and text ([holds]), so it gets them back, its name sent even when empty.
                val original =
                    EventUpdateDto(
                        name = edit.before.name,
                        description = edit.before.text,
                        planFolderId = edit.event.planFolderId,
                        planWorkoutId = edit.event.planWorkoutId,
                    )
                Restore.of { session.client.updateEvent(edit.athleteId, edit.event.id, original) }
            }
            linked != null && linked.holds(edit.before, edit.workout) -> Restore.UNCHANGED
            else -> Restore.CHANGED_SINCE
        }
    }

    /** The applied plan's Accept of [after] for [athleteId] (plan [pre] applied): its [workout], read as [before], and [event]. */
    private class InPlaceEdit(
        val athleteId: String,
        val pre: TrainingPlanDto,
        val workout: PlanWorkout,
        val before: WorkoutSnapshot,
        val after: WorkoutSnapshot,
        val event: EventDto,
    )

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
        name == edit.after.name && description == edit.after.text && linkedAs(edit.event)

    /** Whether this event has [read]'s plan links. */
    private fun EventDto.linkedAs(read: EventDto): Boolean = planFolderId == read.planFolderId && planWorkoutId == read.planWorkoutId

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
            store.update { p ->
                val record = p.plans[key] ?: return@update p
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
