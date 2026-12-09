package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DeleteCheck
import com.runningcoach.domain.DeleteCheckInput
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.sha256Hex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * Deletes a planned workout of the athlete's applied plan, today or later (availability SPEC F2): the athlete's
 * calendar event, then the owner's folder workout, each by id with no query, after a move-style check and a
 * confirmation bound to what it showed. The only caller of `IntervalsClient.deleteWorkout`, and its one call of
 * `IntervalsClient.deleteEvent` is the only one outside a plan replace.
 */
class WorkoutDeleteService(
    private val session: CalendarEditSession,
    private val recovery: WorkoutDeleteRecovery? = defaultWorkoutDeleteRecovery(),
) {
    /** Whether [athleteId] may delete folder [folderId]'s workout [workoutId] (AC 80–85). */
    suspend fun entryStatus(
        folderId: Long,
        workoutId: Long,
        athleteId: String = session.selectedAthleteId.value,
    ): MoveEntryStatus =
        try {
            val read = session.readPlan(folderId, athleteId)
            val workout = read?.plan?.workouts?.firstOrNull { it.workout.id == workoutId }
            val today = read?.today
            when {
                read == null || workout == null -> MoveEntryStatus.Failure(NOT_FOUND)
                read.refusal != null || today == null -> MoveEntryStatus.Disabled(read.refusal ?: NO_TIME_ZONE)
                workout.date < today -> MoveEntryStatus.Disabled(MoveCheck.PAST)
                workout.kind == WorkoutKind.RACE -> MoveEntryStatus.Disabled(MoveCheck.RACE_FIXED)
                workout.date == today &&
                    session.ranToday(
                        today,
                        athleteId,
                    ) -> MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY)
                else -> MoveEntryStatus.Enabled
            }
        } catch (e: IntervalsApiException) {
            MoveEntryStatus.Failure(e.message.orEmpty())
        } catch (e: PreferencesException) {
            MoveEntryStatus.Failure(e.message.orEmpty())
        }

    /** The deletion of [workoutId] checked against fresh reads, with GET requests only (AC 87); it may hold hard blocks. */
    suspend fun check(
        folderId: Long,
        workoutId: Long,
        athleteId: String = session.selectedAthleteId.value,
    ): DeletePreviewResult {
        val selection = session.selectionEpoch
        return try {
            val read = session.readPlan(folderId, athleteId)
            val refusal = read?.refusal
            when {
                read == null -> DeletePreviewResult.Failure(NOT_FOUND)
                refusal != null -> DeletePreviewResult.Disabled(refusal)
                else ->
                    checked(read, workoutId, selection)?.let { DeletePreviewResult.Ready(it.preview) }
                        ?: DeletePreviewResult.Failure(NOT_FOUND)
            }
        } catch (e: IntervalsApiException) {
            DeletePreviewResult.Failure(e.message.orEmpty())
        } catch (e: PreferencesException) {
            DeletePreviewResult.Failure(e.message.orEmpty())
        }
    }

    /**
     * Sends [preview]'s deletion for [athleteId] under their write lock, once it reads exactly as shown again (AC 93–104,
     * SPEC-1, 4, 5): a pending deletion stored in the plan record, the athlete's calendar event removed, the deletion
     * recorded, the owner's folder workout removed, then a GET-only read-back; the deletion is complete only once both
     * read back gone. Any read failing before the event is removed sends nothing.
     */
    suspend fun confirm(
        preview: DeletePreview,
        athleteId: String = session.selectedAthleteId.value,
    ): DeleteResult {
        if (preview.athleteId != athleteId || preview.selection != session.selectionEpoch) return DeleteResult.NotWritable(OTHER_ATHLETE)
        preview.check.hardBlocks
            .firstOrNull()
            ?.let { return DeleteResult.NotWritable(it) }
        return session.writes.runOrBusy(athleteId, DeleteResult.Busy) {
            tracked(athleteId, preview.folderId, preview.workoutId, preview.eventId) { progress ->
                try {
                    confirmExclusive(preview, athleteId, progress)
                } catch (e: IntervalsApiException) {
                    progress.settled(DeleteResult.Failure("${e.message} $NOTHING_REMOVED"))
                } catch (e: PreferencesException) {
                    progress.settled(DeleteResult.Failure("${e.message} $NOTHING_REMOVED"))
                }
            }
        }
    }

    /**
     * [confirm] under the lock: what is removed comes from the deletion checked again now, which must equal [preview];
     * a block, a missing event and then any other difference each stop it before anything is sent.
     */
    private suspend fun confirmExclusive(
        preview: DeletePreview,
        athleteId: String,
        progress: Progress?,
    ): DeleteResult {
        val read = session.readPlan(preview.folderId, athleteId) ?: return progress.settled(DeleteResult.NotWritable(NOT_FOUND))
        read.refusal?.let { return progress.settled(DeleteResult.NotWritable(it)) }
        val fresh =
            checked(read, preview.workoutId, session.selectionEpoch) ?: return progress.settled(DeleteResult.NotWritable(NOT_FOUND))
        fresh.preview.check.hardBlocks
            .firstOrNull()
            ?.let { return progress.settled(DeleteResult.NotWritable(it)) }
        val event = fresh.event ?: return progress.settled(DeleteResult.NotWritable(NO_EVENT))
        if (fresh.preview != preview) return progress.settled(DeleteResult.Stale(fresh.preview))
        val folderId = read.folder.id
        val workoutId = preview.workoutId
        // Stored before the first removal, with what the check accepts, so one that lands without the app learning it is
        // settled, its bookkeeping done, by the next read that finds the event gone (SPEC-5, COR-3).
        val pending = deletion(preview, event, DeletionState.PENDING, accepted(preview, read))
        return progress.advance(WorkoutDeletePhase.EVENT, pending, DeleteResult.Failure(NOT_RECORDED)) {
            record(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts + (workoutId to pending)) }
            val today = checkNotNull(read.today) { "A plan with no refusal has the athlete's today" }
            val record = checkNotNull(read.record) { "A plan with no refusal has a record" }
            val removal = suspend { remove(folderId, fresh.preview, event, pending, Proof(record, today), athleteId, progress) }
            // Once the event is removed it cannot be put back, so the sequence then finishes, even once cancelled (D17). In a
            // browser the recorded progress covers a cancellation or crash instead.
            if (progress == null) withContext(NonCancellable) { removal() } else removal()
        }
    }

    /**
     * The removals of [preview]'s deletion of the [event], stored as [pending] in folder [folderId]'s record: the event,
     * unless another athlete was selected since the check; then, once [proof] finds no event of the workout anywhere the
     * app reads (RR-1), the deletion recorded with the check's findings, the folder workout and the read-back. An event
     * removal whose outcome no read tells keeps the pending deletion, whose workout every reader still shows, for a later
     * read to settle (COR-1); one after which the event is still there drops it; one after which another event of the
     * workout is there records the event removed but leaves the folder workout, to retry once that is gone.
     */
    private suspend fun remove(
        folderId: Long,
        preview: DeletePreview,
        event: EventDto,
        pending: DeletedWorkoutRecord,
        proof: Proof,
        athleteId: String,
        progress: Progress?,
    ): DeleteResult {
        val workoutId = preview.workoutId
        val dropPending =
            suspend {
                recordQuietly(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
            }
        if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != preview.selection) {
            dropPending()
            return progress.settled(DeleteResult.NotWritable(OTHER_ATHLETE))
        }
        val failed =
            try {
                session.client.deleteEvent(athleteId, event.id)
                null
            } catch (e: IntervalsApiException) {
                e
            }
        // Answered or not, the removal may have landed or not: it goes on only once no event of the workout is found
        // anywhere the app reads, as one moved to another date is not gone (RR-1).
        val left =
            try {
                eventsOf(proof.record, folderId, workoutId, pending, athleteId, proof.today)
            } catch (e: IntervalsApiException) {
                // Unread, the pending deletion stays, and the calendar offers to check again (SPEC-5, COR-1).
                return progress.unresolved(DeleteResult.Failure("$NOT_KNOWN${(failed ?: e).message}"))
            }
        if (left.any { it.id == event.id }) {
            // In a browser a removal that failed may still land, so its pending deletion stays until it is reconciled.
            if (progress != null && failed != null) return progress.unresolved(DeleteResult.Failure("$COULD_NOT_REMOVE${failed.message}"))
            dropPending()
            return progress.settled(DeleteResult.Failure(failed?.let { "$COULD_NOT_REMOVE${it.message}" } ?: EVENT_STILL_THERE))
        }
        recordQuietly(folderId) { r ->
            val held = if (workoutId in r.deletedWorkouts) r else r.copy(deletedWorkouts = r.deletedWorkouts + (workoutId to pending))
            held.settled(workoutId, DeletionState.EVENT_REMOVED)
        }
        // Another event of the workout is there: its folder workout stays until a retry finds none.
        if (left.isNotEmpty()) return progress.settled(DeleteResult.FolderFailed(EVENT_STILL_THERE))
        return progress.advance(WorkoutDeletePhase.WORKOUT, pending, DeleteResult.FolderFailed(NOT_RECORDED)) {
            removeFromFolder(folderId, workoutId, athleteId, pending, proof, progress)
        }
    }

    /** What proves a deletion's events gone: the plan [record] and the athlete's [today] its event read spans (RR-1). */
    private class Proof(
        val record: PlanRecord,
        val today: LocalDate,
    )

    /**
     * Removes the owner's folder [folderId]'s workout [workoutId], whose [deletion] is recorded and whose events [proof]
     * found gone, then reads both back ([verified]). A failed removal whose workout a GET still finds, or cannot read, is
     * [DeleteResult.FolderFailed].
     */
    private suspend fun removeFromFolder(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
        deletion: DeletedWorkoutRecord,
        proof: Proof,
        progress: Progress?,
    ): DeleteResult {
        try {
            session.client.deleteWorkout(session.ownerId, workoutId)
        } catch (e: IntervalsApiException) {
            if (runCatchingApi { inFolder(folderId, workoutId) } != false) {
                return progress.unresolved(DeleteResult.FolderFailed("$NOT_FROM_FOLDER${e.message}"))
            }
        }
        return verified(folderId, workoutId, athleteId, deletion, proof, progress)
    }

    /**
     * The GET-only read-back (AC 104): `delete-event` passes with no event of the workout, by [deletion]'s event id, its
     * links or the record's map, anywhere the app reads for [athleteId] (RR-1), and `delete-workout` with no workout
     * [workoutId] in folder [folderId]; once both pass the deletion is complete.
     */
    private suspend fun verified(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
        deletion: DeletedWorkoutRecord,
        proof: Proof,
        progress: Progress?,
    ): DeleteResult {
        val eventId = deletion.eventId
        val report =
            try {
                val left = eventsOf(proof.record, folderId, workoutId, deletion, athleteId, proof.today)
                VerificationReport(
                    listOf(
                        gone(CheckNames.EVENT_REMOVED, left.isEmpty(), "event $eventId, and any other of workout $workoutId,"),
                        gone(CheckNames.WORKOUT_REMOVED, !inFolder(folderId, workoutId), "workout $workoutId in folder $folderId"),
                    ),
                )
            } catch (e: IntervalsApiException) {
                return progress.unresolved(DeleteResult.Failure("$NOT_CHECKED${e.message}"))
            }
        if (!report.passed) return progress.unresolved(DeleteResult.VerificationFailed(report))
        recordQuietly(folderId) { it.settled(workoutId, DeletionState.COMPLETE) }
        return progress.settled(DeleteResult.Success(report))
    }

    private fun gone(
        name: String,
        passed: Boolean,
        what: String,
    ) = CheckResult(name, if (passed) CheckStatus.PASS else CheckStatus.FAIL, if (passed) "$what gone" else "$what still there")

    /**
     * Removes again the folder workout [workoutId] of [athleteId]'s applied plan [folderId], whose calendar event is gone
     * (SPEC-5), under their write lock, from reads made now that fail closed (SPEC-1): the plan as a deletion's check
     * reads it; the workout still deletable, not the race nor past nor today's once run; and no WORKOUT event of the
     * athlete's, on any date of the deletion's event read, linked to the workout, mapped to it by the plan record or
     * holding the deleted event's id (SEC-1). For a workout the folder no longer holds it sends nothing, only reading it
     * back.
     */
    suspend fun retry(
        folderId: Long,
        workoutId: Long,
        athleteId: String = session.selectedAthleteId.value,
    ): DeleteResult =
        session.writes.runOrBusy(athleteId, DeleteResult.Busy) {
            tracked(athleteId, folderId, workoutId, null) { progress ->
                try {
                    retryExclusive(folderId, workoutId, athleteId, progress)
                } catch (e: IntervalsApiException) {
                    progress.settled(DeleteResult.Failure("${e.message} $NOTHING_REMOVED"))
                } catch (e: PreferencesException) {
                    progress.settled(DeleteResult.Failure("${e.message} $NOTHING_REMOVED"))
                }
            }
        }

    /** [retry] under the lock. */
    private suspend fun retryExclusive(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
        progress: Progress?,
    ): DeleteResult {
        val read = session.readPlan(folderId, athleteId) ?: return progress.settled(DeleteResult.NotWritable(NOT_FOUND))
        read.refusal?.let { return progress.settled(DeleteResult.NotWritable(it)) }
        val record = checkNotNull(read.record) { "A plan with no refusal has a record" }
        val today = checkNotNull(read.today) { "A plan with no refusal has the athlete's today" }
        val deletion =
            record.deletedWorkouts[workoutId]
                ?.takeIf { it.state == DeletionState.EVENT_REMOVED && it.athleteId == athleteId }
                ?: return progress.settled(DeleteResult.NotWritable(NOT_FOUND))
        val listed = read.workouts.any { it.id == workoutId }
        if (listed) {
            // The workout as the plan held it before its deletion was recorded, to judge it as a check would.
            val workout =
                AnalysisService
                    .classify(read.folder, read.workouts, record.copy(deletedWorkouts = record.deletedWorkouts - workoutId))
                    .workouts
                    .firstOrNull { it.workout.id == workoutId }
                    ?: return progress.settled(DeleteResult.NotWritable(NOT_FOUND))
            when {
                // The app changes no past workout: the leftover is the user's to remove in intervals.icu (RR-3).
                workout.date < today -> return progress.settled(DeleteResult.NotWritable(LEFTOVER_PAST))
                workout.kind == WorkoutKind.RACE -> return progress.settled(DeleteResult.NotWritable(MoveCheck.RACE_FIXED))
                workout.date == today &&
                    session.ranToday(
                        today,
                        athleteId,
                    ) -> return progress.settled(DeleteResult.NotWritable(MoveCheck.RAN_TODAY))
            }
        }
        if (eventsOf(
                record,
                folderId,
                workoutId,
                deletion,
                athleteId,
                today,
            ).isNotEmpty()
        ) {
            return progress.settled(DeleteResult.NotWritable(EVENT_STILL_THERE))
        }
        val proof = Proof(record, today)
        val finishing =
            suspend {
                if (listed) {
                    progress.advance(WorkoutDeletePhase.WORKOUT, deletion, DeleteResult.FolderFailed(NOT_RECORDED)) {
                        removeFromFolder(folderId, workoutId, athleteId, deletion, proof, progress)
                    }
                } else {
                    verified(folderId, workoutId, athleteId, deletion, proof, progress)
                }
            }
        return if (progress == null) withContext(NonCancellable) { finishing() } else finishing()
    }

    /**
     * A browser deletion's recorded progress: [pending] as last stored, which the writes run under. Desktop has none, and
     * each helper below then returns its result unchanged.
     */
    private class Progress(
        val recovery: WorkoutDeleteRecovery,
        var pending: PendingWorkoutDelete,
    )

    /**
     * [block] with the browser's deletion of folder [folderId]'s workout [workoutId] reserved, with its event [eventId] if
     * known, from before the first read; on desktop with none.
     */
    private suspend fun tracked(
        athleteId: String,
        folderId: Long,
        workoutId: Long,
        eventId: Long?,
        block: suspend (Progress?) -> DeleteResult,
    ): DeleteResult {
        val recovery = recovery ?: return block(null)
        val pending =
            try {
                recovery.begin(athleteId, session.ownerId, folderId, workoutId, eventId)
                    ?: return DeleteResult.NotWritable(PENDING_CALENDAR_EDIT)
            } catch (e: CalendarEditRecoveryException) {
                return DeleteResult.NotWritable(e.message.orEmpty())
            }
        return recovery.withPending(pending) { block(Progress(recovery, pending)) }
    }

    /** [result] of a deletion whose outcome is established, once its browser record is released. */
    private suspend fun Progress?.settled(result: DeleteResult): DeleteResult {
        if (this == null) return result
        val released =
            try {
                recovery.finish(pending)
            } catch (e: CalendarEditRecoveryException) {
                false
            }
        return if (released) result else result.stillPending()
    }

    /**
     * [result] of a deletion whose last request may still land: in a browser it stays pending, unless nothing has been
     * sent yet.
     */
    private suspend fun Progress?.unresolved(result: DeleteResult): DeleteResult {
        if (this == null) return result
        if (pending.phase == WorkoutDeletePhase.CHECKING) return settled(result)
        return result.stillPending()
    }

    /**
     * [block], which sends [phase]'s removal, once a browser deletion records that it is about to, with [deletion] as the
     * plan record stores it; [refused] when that cannot be recorded.
     */
    private suspend fun Progress?.advance(
        phase: String,
        deletion: DeletedWorkoutRecord,
        refused: DeleteResult,
        block: suspend () -> DeleteResult,
    ): DeleteResult {
        if (this == null) return block()
        val next =
            try {
                recovery.advance(pending, phase, deletion) ?: return settled(refused)
            } catch (e: CalendarEditRecoveryException) {
                // Either record may have been stored. Before the first removal nothing was sent, so whichever it is is
                // released now; after it, the event removal may still arrive.
                if (pending.phase != WorkoutDeletePhase.CHECKING) return refused.stillPending()
                val unsent = pending.copy(phase = phase, deletion = deletion)
                val released = withContext(NonCancellable) { finishQuietly(recovery, unsent) || finishQuietly(recovery, pending) }
                return if (released) refused else refused.stillPending()
            }
        pending = next
        return recovery.withPending(next) { block() }
    }

    private suspend fun finishQuietly(
        recovery: WorkoutDeleteRecovery,
        pending: PendingWorkoutDelete,
    ): Boolean =
        try {
            recovery.finish(pending)
        } catch (e: CalendarEditRecoveryException) {
            false
        }

    /** This result for a browser deletion that stays pending until it is reconciled. */
    private fun DeleteResult.stillPending(): DeleteResult =
        when (this) {
            is DeleteResult.Failure -> copy(message = "$message $PENDING_CALENDAR_EDIT", uncertain = true)
            is DeleteResult.FolderFailed -> DeleteResult.Failure("$message $PENDING_CALENDAR_EDIT", uncertain = true)
            is DeleteResult.VerificationFailed -> copy(warning = PENDING_CALENDAR_EDIT)
            is DeleteResult.Success -> DeleteResult.Failure("$REMOVED_UNRELEASED $PENDING_CALENDAR_EDIT", uncertain = true)
            else -> this
        }

    /**
     * The browser deletions whose outcome is not yet established, [athleteId]'s or, when null, every athlete's; none on
     * desktop.
     */
    suspend fun pendingDeletions(athleteId: String? = null): PendingEdits<PendingWorkoutDelete> =
        try {
            PendingEdits.Listed(recovery?.pending(athleteId).orEmpty())
        } catch (e: CalendarEditRecoveryException) {
            PendingEdits.Failure(e.message.orEmpty())
        }

    /**
     * Only after the user has checked intervals.icu and accepts that the request could still arrive: releases pending
     * deletion [id] with no write, under its athlete's write lock. A removal read back as landed is recorded; an event
     * still there drops the pending deletion, and a folder workout still there is left for Retry.
     */
    suspend fun confirmCheckedDeletion(id: String): PendingEditResult {
        val recovery = recovery ?: return PendingEditResult.NotPending
        val athleteId =
            when (val listed = pendingDeletions()) {
                is PendingEdits.Failure -> return PendingEditResult.Failure(listed.message)
                is PendingEdits.Listed -> listed.pending.firstOrNull { it.id == id }?.athleteId ?: return PendingEditResult.NotPending
            }
        return session.writes.runOrBusy(athleteId, PendingEditResult.Busy) {
            val pending =
                try {
                    recovery.pending(athleteId).firstOrNull { it.id == id }
                } catch (e: CalendarEditRecoveryException) {
                    return@runOrBusy PendingEditResult.Failure(e.message.orEmpty())
                }
            pending?.let { settlePending(recovery, it, checked = true) } ?: PendingEditResult.NotPending
        }
    }

    /**
     * Settles every athlete's pending browser deletions from fresh reads, each under that athlete's write lock
     * ([settlePending]); the user confirms any that stay [PendingEditResult.Unresolved]. Desktop has none.
     */
    suspend fun reconcilePending(): List<PendingEditResult> {
        val recovery = recovery ?: return emptyList()
        val athletes =
            when (val listed = pendingDeletions()) {
                is PendingEdits.Failure -> return listOf(PendingEditResult.Failure(listed.message))
                is PendingEdits.Listed -> listed.pending.map { it.athleteId }.distinct()
            }
        return athletes.flatMap { athleteId ->
            session.writes.runOrBusy(athleteId, listOf(PendingEditResult.Busy)) {
                val pending =
                    try {
                        recovery.pending(athleteId)
                    } catch (e: CalendarEditRecoveryException) {
                        return@runOrBusy listOf(PendingEditResult.Failure(e.message.orEmpty()))
                    }
                pending.map { settlePending(recovery, it, checked = false) }
            }
        }
    }

    /**
     * Settles browser deletion [pending] from fresh reads, with no request but GETs: one that sent nothing is released;
     * one whose removal reads back as landed is recorded as a confirmed one is, and released. Any other stays pending
     * unless the user [checked] intervals.icu.
     */
    private suspend fun settlePending(
        recovery: WorkoutDeleteRecovery,
        pending: PendingWorkoutDelete,
        checked: Boolean,
    ): PendingEditResult =
        recovery.withPending(pending) {
            try {
                settlePendingExclusive(recovery, pending, checked)
            } catch (e: IntervalsApiException) {
                PendingEditResult.Failure("$COULD_NOT_READ${e.message}")
            } catch (e: PreferencesException) {
                PendingEditResult.Failure(e.message.orEmpty())
            }
        }

    private suspend fun settlePendingExclusive(
        recovery: WorkoutDeleteRecovery,
        pending: PendingWorkoutDelete,
        checked: Boolean,
    ): PendingEditResult {
        val released =
            suspend { result: PendingEditResult ->
                val finished =
                    try {
                        recovery.finish(pending)
                    } catch (e: CalendarEditRecoveryException) {
                        false
                    }
                if (finished) result else PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
            }
        if (pending.phase == WorkoutDeletePhase.CHECKING) return released(PendingEditResult.Released)
        val folderId = pending.folderId
        val workoutId = pending.workoutId
        val read = session.readPlan(folderId, pending.athleteId)
        val record = read?.record ?: return settleWithoutPlan(pending, checked, released)
        // The event removal is sent only once its pending deletion is stored, so without one nothing was sent.
        val deletion =
            record.deletedWorkouts[workoutId]?.takeIf { it.athleteId == pending.athleteId }
                ?: return released(PendingEditResult.Released)
        val today = read.today ?: LocalDate.parse(deletion.date)
        val left = eventsOf(record, folderId, workoutId, deletion, pending.athleteId, today)
        val inFolder = read.workouts.any { it.id == workoutId }
        if (pending.phase == WorkoutDeletePhase.EVENT && deletion.state == DeletionState.PENDING) {
            if (left.isNotEmpty()) {
                if (!checked) return PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
                record(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
                return released(PendingEditResult.Checked("$EVENT_STILL_THERE $CHECKED_CALENDAR_EDIT"))
            }
            record(folderId) { it.settled(workoutId, if (inFolder) DeletionState.EVENT_REMOVED else DeletionState.COMPLETE) }
            session.calendarEditLog("Workout $workoutId's pending browser deletion in plan $folderId settled: its calendar event is gone")
            return released(PendingEditResult.Settled)
        }
        // A folder removal not read back done, or an event of the workout found again, is the user's to check.
        if (pending.phase == WorkoutDeletePhase.WORKOUT && (inFolder || left.isNotEmpty())) {
            if (!checked) return PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
            val found = if (inFolder) "$NOT_FROM_FOLDER$STILL_IN_FOLDER" else EVENT_STILL_THERE
            return released(PendingEditResult.Checked("$found $CHECKED_CALENDAR_EDIT"))
        }
        // The removal this phase sent is read back done, or was never sent: nothing of it is still in flight.
        if (!inFolder && left.isEmpty() && deletion.state != DeletionState.COMPLETE) {
            record(folderId) { it.settled(workoutId, DeletionState.COMPLETE) }
        }
        return released(PendingEditResult.Settled)
    }

    /**
     * [settlePendingExclusive] for a pending deletion whose plan folder intervals.icu no longer lists, or whose plan
     * record is gone: settled once its event and folder workout both read back gone, as far as the app can read them;
     * otherwise released only once the user has [checked] intervals.icu, its pending entry dropped when its event is still
     * there. It sends nothing.
     */
    private suspend fun settleWithoutPlan(
        pending: PendingWorkoutDelete,
        checked: Boolean,
        released: suspend (PendingEditResult) -> PendingEditResult,
    ): PendingEditResult {
        val folderId = pending.folderId
        val workoutId = pending.workoutId
        val scope = setOf(PreferenceResources.plan("$folderId"))
        val record =
            session.verificationPreferences
                .preferencesIo("read") { it.loadScoped(scope) }
                .plans["$folderId"]
                ?.takeIf { it.ownerId == session.ownerId }
        val deletion = record?.deletedWorkouts?.get(workoutId)?.takeIf { it.athleteId == pending.athleteId } ?: pending.deletion
        val left = deletion?.let { eventsOf(record, folderId, workoutId, it, pending.athleteId, LocalDate.parse(it.date)) }
        val inFolder = inFolder(folderId, workoutId)
        if (left != null && left.isEmpty() && !inFolder) {
            if (record?.deletedWorkouts?.containsKey(workoutId) == true) record(folderId) { it.settled(workoutId, DeletionState.COMPLETE) }
            return released(PendingEditResult.Settled)
        }
        if (!checked) return PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
        if (!left.isNullOrEmpty() && record?.deletedWorkouts?.get(workoutId)?.state == DeletionState.PENDING) {
            record(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
        }
        return released(PendingEditResult.Checked("$PLAN_GONE $CHECKED_CALENDAR_EDIT"))
    }

    /**
     * The browser's [reconcile], for every athlete: their pending deletions settled ([reconcilePending]), then the
     * unfinished ones the plan records hold without a browser reservation, as on desktop, each reserved while it is
     * settled and released however that ends. Each plan's record is read on its own, scoped to that plan, so a pending
     * write elsewhere does not stop it; a plan with a pending write of its own waits for that write to settle.
     */
    private suspend fun reconcileRecovered(recovery: WorkoutDeleteRecovery): Boolean {
        var changed = false
        reconcilePending().forEach { result ->
            when (result) {
                PendingEditResult.Settled -> changed = true
                is PendingEditResult.Unresolved, is PendingEditResult.Failure, PendingEditResult.Busy ->
                    session.calendarEditLog("A browser workout deletion was not settled: $result")
                else -> Unit
            }
        }
        val folders =
            try {
                session.ownerFolders().map { it.id }
            } catch (e: IntervalsApiException) {
                session.calendarEditLog("Workout deletions not settled: ${e.message}")
                return changed
            }
        val records =
            folders.mapNotNull { folderId ->
                val scope = setOf(PreferenceResources.plan("$folderId"), WriteReservations.plan(session.ownerId, folderId))
                try {
                    session.verificationPreferences.preferencesIo("read") { it.loadScoped(scope) }.plans["$folderId"]
                } catch (e: PreferencesException) {
                    session.calendarEditLog("Workout deletions in plan $folderId not settled: ${e.message}")
                    null
                }
            }
        for ((athleteId, deletions) in unfinished(records).groupBy({ it.first }, { it.second })) {
            val settled =
                session.writes.runOrBusy(athleteId, false) {
                    var any = false
                    for ((folderId, workoutId) in deletions) {
                        if (settleImported(recovery, athleteId, folderId, workoutId)) any = true
                    }
                    any
                }
            if (settled) changed = true
        }
        return changed
    }

    /** Settles [athleteId]'s unfinished deletion of folder [folderId]'s workout [workoutId], reserved while it is read. */
    private suspend fun settleImported(
        recovery: WorkoutDeleteRecovery,
        athleteId: String,
        folderId: Long,
        workoutId: Long,
    ): Boolean {
        val held =
            try {
                recovery.begin(athleteId, session.ownerId, folderId, workoutId, null)
            } catch (e: CalendarEditRecoveryException) {
                session.calendarEditLog("Workout $workoutId's deletion in plan $folderId not settled: ${e.message}")
                return false
            }
        if (held == null) {
            session.calendarEditLog("Workout $workoutId's deletion in plan $folderId not settled: another write holds it")
            return false
        }
        return try {
            recovery.withPending(held) { settle(folderId, workoutId, athleteId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            session.calendarEditLog("Workout $workoutId's deletion in plan $folderId not settled: ${e.message ?: e}")
            false
        } finally {
            // Settling sends GET requests only, so the reservation is released however it ends.
            if (!withContext(NonCancellable) { finishQuietly(recovery, held) }) {
                session.calendarEditLog("Workout $workoutId's deletion check stays reserved until the next reconcile")
            }
        }
    }

    /** The unfinished deletions of the owner's [records], as athlete to folder and workout ids. */
    private fun unfinished(records: Collection<PlanRecord>): List<Pair<String, Pair<Long, Long>>> =
        records
            .filter { it.ownerId == session.ownerId }
            .flatMap { r -> r.deletedWorkouts.map { (id, d) -> d.athleteId to (r.folderId to id) to d } }
            .filter { (_, d) -> d.state != DeletionState.COMPLETE }
            .map { it.first }

    /**
     * Settles [athleteId]'s unfinished deletions in every plan record, each under their write lock and from GET reads
     * only (SPEC-5): a pending one whose event the deletion's event read still finds, on any date, never happened and is
     * dropped; one whose event it does not find is recorded as removed from the calendar, with its bookkeeping (AC
     * 108–110, COR-3); one whose folder workout is gone too is complete. One whose reads fail, or that fails in any other
     * way, is logged and left as it is (SEC-2). Nothing is done while another write runs, nor when none is unfinished or
     * the preferences cannot be read. Returns whether any deletion changed, so the plan read now differs (COR-6). In a
     * browser it settles every athlete's, as a pending one blocks reads for all of them ([reconcileRecovered]).
     */
    suspend fun reconcile(athleteId: String = session.selectedAthleteId.value): Boolean {
        recovery?.let { return reconcileRecovered(it) }
        val prefs =
            try {
                session.verificationPreferences.preferencesIo("read") { it.load() }
            } catch (e: PreferencesException) {
                session.calendarEditLog("Workout deletions not settled: ${e.message}")
                return false
            }
        val unfinished =
            prefs.plans.values
                .filter { it.ownerId == session.ownerId }
                .flatMap { r -> r.deletedWorkouts.map { (id, d) -> Triple(r.folderId, id, d) } }
                .filter { (_, _, d) -> d.athleteId == athleteId && d.state != DeletionState.COMPLETE }
        if (unfinished.isEmpty()) return false
        return session.writes.runOrBusy(athleteId, false) {
            var changed = false
            for ((folderId, workoutId) in unfinished) {
                try {
                    if (settle(folderId, workoutId, athleteId)) changed = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    session.calendarEditLog("Workout $workoutId's deletion in plan $folderId not settled: ${e.message ?: e}")
                }
            }
            changed
        }
    }

    /** [reconcile]'s settling of folder [folderId]'s deletion of workout [workoutId], as read now; whether it changed. */
    private suspend fun settle(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
    ): Boolean {
        val read = session.readPlan(folderId, athleteId) ?: return false
        val record = read.record ?: return false
        val deletion =
            record.deletedWorkouts[workoutId]?.takeIf { it.athleteId == athleteId && it.state != DeletionState.COMPLETE }
                ?: return false
        var state = deletion.state
        val today = read.today ?: LocalDate.parse(deletion.date)
        val inFolder = read.workouts.any { it.id == workoutId }
        // Settled only once no event of the workout is found anywhere the app reads (RR-1); a read that fails throws, and
        // the deletion stays as it was.
        val left =
            if (state == DeletionState.PENDING ||
                !inFolder
            ) {
                eventsOf(record, folderId, workoutId, deletion, athleteId, today)
            } else {
                null
            }
        if (state == DeletionState.PENDING) {
            if (left.orEmpty().isNotEmpty()) {
                record(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
                return true
            }
            state = DeletionState.EVENT_REMOVED
        }
        if (!inFolder && left.isNullOrEmpty()) state = DeletionState.COMPLETE
        if (state == deletion.state) return false
        record(folderId) { it.settled(workoutId, state) }
        if (deletion.state == DeletionState.PENDING) {
            session.calendarEditLog(
                "Workout $workoutId's pending deletion in plan $folderId settled as $state: its calendar event is gone; " +
                    "${deletion.accepted.size} finding(s) accepted",
            )
        }
        return true
    }

    /**
     * [athleteId]'s WORKOUT events of folder [folderId]'s workout [workoutId], whose [deletion] is stored in [record]: one
     * linked to the workout, one the record maps to it, or one holding the deleted event's id. The client has no
     * single-event read, so they are read over every date the app reads events for: [FUTURE_EVENT_YEARS] years before the
     * earlier of the deletion's date and [today] to as many after the later, so one moved to another date in
     * intervals.icu is found too (SEC-1, RR-1).
     */
    private suspend fun eventsOf(
        record: PlanRecord?,
        folderId: Long,
        workoutId: Long,
        deletion: DeletedWorkoutRecord,
        athleteId: String,
        today: LocalDate,
    ): List<EventDto> {
        val date = LocalDate.parse(deletion.date)
        val raw =
            session.client.getEvents(
                athleteId,
                minOf(date, today).minus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR),
                maxOf(date, today).plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR),
            )
        val mapped = MovedEvents.of(record, folderId, session.ownerId, athleteId, raw.map(DtoMapping::event))
        return raw.filter { e ->
            e.category == CalendarEvent.WORKOUT &&
                ((e.planFolderId == folderId && e.planWorkoutId == workoutId) || e.id == deletion.eventId || mapped[e.id] == workoutId)
        }
    }

    /**
     * The first day of a deletion's event reads for a workout on [date] when the athlete's today is [today]: as far back
     * as the analysis reads, and a span's lookback before that, so an external plan's history basis sees the same spans
     * as a move's.
     */
    private fun eventsFrom(
        today: LocalDate,
        date: LocalDate,
    ): LocalDate =
        minOf(today.minus(ANALYSIS_EVENTS_BACK_DAYS, DateTimeUnit.DAY), date).minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY)

    /** Whether the owner's folder [folderId] holds workout [workoutId]. */
    private suspend fun inFolder(
        folderId: Long,
        workoutId: Long,
    ): Boolean = session.folderWorkouts(folderId).any { it.id == workoutId }

    /** Stores [transform] of folder [folderId]'s record, when there is one. */
    private suspend fun record(
        folderId: Long,
        transform: (PlanRecord) -> PlanRecord,
    ) {
        val key = folderId.toString()
        retryingUpdate(recovery != null) {
            session.verificationPreferences.preferencesIo("write") { store ->
                store.update { p ->
                    val record = p.plans[key] ?: return@update p
                    p.copy(plans = p.plans + (key to transform(record)))
                }
            }
        }
    }

    /**
     * [record], once something was removed: a file that cannot be written is logged and the sequence goes on, as every
     * reader already leaves a pending deletion's workout out and the next load settles it ([reconcile]).
     */
    private suspend fun recordQuietly(
        folderId: Long,
        transform: (PlanRecord) -> PlanRecord,
    ) {
        try {
            record(folderId, transform)
        } catch (e: PreferencesException) {
            session.calendarEditLog("Workout deletion not recorded in plan $folderId: ${e.message}")
        }
    }

    /** [preview]'s deletion of [event], as the plan record stores it in [state], with the deviations it [accepted]. */
    private fun deletion(
        preview: DeletePreview,
        event: EventDto,
        state: String,
        accepted: List<AcceptedDeviationRecord>,
    ) = DeletedWorkoutRecord(preview.date.toString(), preview.athleteId, event.id, state, accepted)

    /**
     * Each finding [preview]'s check listed, accepted for the workout it is stored for, on its date in [read], with the
     * reason [PlanDeviations.DELETION_REASON] (AC 110).
     */
    private fun accepted(
        preview: DeletePreview,
        read: PlanRead,
    ): List<AcceptedDeviationRecord> {
        val dates = read.plan.workouts.associate { it.workout.id to it.date }
        return preview.check.violations.flatMap { v ->
            v.workoutIds.mapNotNull { id ->
                dates[id]?.let { date ->
                    DtoMapping.acceptedDeviationRecord(
                        AcceptedDeviation(
                            id,
                            date,
                            v.label,
                            v.weekMonday,
                            PlanDeviations.DELETION_REASON,
                            v.targets,
                        ),
                    )
                }
            }
        }
    }

    /** Why [this] plan's workouts may not be deleted, if so (AC 82–84): only the athlete's own applied plan's may. */
    private val PlanRead.refusal: String?
        get() =
            when {
                record == null -> NO_RECORD
                today == null -> NO_TIME_ZONE
                sharedWith != null -> "This plan is also applied to ${name(sharedWith)}; deleting would leave their calendar out of step."
                !applied -> NOT_APPLIED
                else -> null
            }

    /** A deletion checked from a read: its [preview], and the athlete's calendar [event] of the workout, if found. */
    private class Checked(
        val preview: DeletePreview,
        val event: EventDto?,
    )

    /**
     * The deletion of [workoutId] checked from [read] (which has a record and a today) and the athlete's events and
     * today's run read now, for the selection epoch [selection]; null when the plan does not hold the workout. Its event
     * is the athlete's one WORKOUT event on its date that names it by its plan link or, without one, by the plan record's
     * map (AC 94); its fingerprint covers the check's whole input, the record, the event's every field, the athlete and
     * the epoch (SPEC-4).
     */
    private suspend fun checked(
        read: PlanRead,
        workoutId: Long,
        selection: Long,
    ): Checked? {
        val record = checkNotNull(read.record) { "A deletion is checked only with a plan record" }
        val today = checkNotNull(read.today) { "A deletion is checked only with the athlete's today" }
        val athleteId = read.athleteId
        val plan = read.plan
        val workout = plan.workouts.firstOrNull { it.workout.id == workoutId } ?: return null
        val date = workout.date
        val raw = session.client.getEvents(athleteId, eventsFrom(today, date), maxOf(date, today))
        val events = raw.map(DtoMapping::event)
        val historyEvents =
            if (record.external) {
                (
                    events +
                        session.analysisInjuryEvents(
                            today.minus(InjuryCalendarReport.MAX_REPORT_AGE_DAYS, DateTimeUnit.DAY),
                            today,
                            athleteId,
                        )
                ).distinctBy { it.id }
            } else {
                events
            }
        val mapped = MovedEvents.of(record, read.folder.id, session.ownerId, athleteId, events)
        val event =
            raw
                .filter { it.category == CalendarEvent.WORKOUT && DtoMapping.event(it).date == date }
                .filter { e ->
                    val linked = e.planFolderId != null && e.planWorkoutId != null
                    if (linked) e.planFolderId == read.folder.id && e.planWorkoutId == workoutId else mapped[e.id] == workoutId
                }.singleOrNull()
        val unit = plan.method.volumeUnit
        val input =
            DeleteCheckInput(
                plan = plan,
                workoutId = workoutId,
                today = today,
                completedRunToday = date == today && session.ranToday(today, athleteId),
                raceDate = record.goalRaceDate?.let(LocalDate::parse),
                intent = record.takeUnless { it.external }?.let(DtoMapping::planIntent) ?: PlanIntent.NONE,
                external = record.external,
                runsPerWeek = runsPerWeek(record, plan),
                effectiveCeiling = planCeiling(read.settings, unit, plan, read.applied, record, asBuilt = true),
                basis =
                    if (record.external) {
                        historyBasis(
                            session.analysisBasisActivities(athleteId, today),
                            today,
                            unit,
                            read.settings,
                            historyEvents,
                            sharedInjuryReports(read.settings, historyEvents, today),
                        )
                    } else {
                        record.basis?.let(DtoMapping::progressionBasis) ?: ProgressionBasis()
                    },
            )
        val check = DeleteCheck.check(input)
        val fingerprint = sha256Hex(listOf(input, record, read.applied, event, athleteId, selection, check).joinToString("\n"))
        val preview =
            DeletePreview(
                read.folder.id,
                athleteId,
                selection,
                workoutId,
                workout.workout.name,
                date,
                event?.id,
                check,
                fingerprint,
            )
        return Checked(preview, event)
    }

    companion object {
        const val NO_RECORD = "Choose this plan's method to delete its workouts."
        const val NO_TIME_ZONE = "Set your time zone in intervals.icu to delete workouts."
        const val NOT_APPLIED = "Only the applied plan's workouts can be deleted."
        const val NOT_FOUND = "This workout is no longer in the plan; refresh the calendar."
        const val OTHER_ATHLETE = OTHER_SELECTED_ATHLETE
        const val NO_EVENT = "This workout's calendar event wasn't found on its date; check it in intervals.icu."
        const val COULD_NOT_REMOVE = "Couldn't delete the workout: "
        const val NOT_KNOWN = "Couldn't tell whether the workout was deleted; check again above the calendar. "
        const val EVENT_STILL_THERE = "This workout's calendar event is still there; check it in intervals.icu."
        const val NOT_FROM_FOLDER = "Removed from the calendar, but not from the plan folder: "
        const val NOT_CHECKED = "Deleted, but it couldn't be read back: "
        const val NOTHING_REMOVED = "Nothing was deleted."
        const val COULD_NOT_READ = "Couldn't read intervals.icu: "
        const val NOT_RECORDED = "Browser safety history could not record the deletion. Nothing more was sent."
        const val STILL_IN_FOLDER = "it is still there; use Retry."
        const val PLAN_GONE = "This workout's plan is no longer in intervals.icu; check its calendar event and workout there."
        const val REMOVED_UNRELEASED = "Deleted and read back, but its browser safety record could not be released."

        /** Why Retry leaves a deleted workout's folder workout whose date has passed (RR-3). */
        const val LEFTOVER_PAST = "This workout's date has passed; remove it in intervals.icu."
    }
}

/**
 * This record with workout [workoutId]'s deletion in [state]. A pending one leaving [DeletionState.PENDING], its event
 * known gone, is recorded as a confirmed deletion is, whichever read found that out (AC 106–110, COR-3): the workout's
 * moved entry and its event's moved-event entry dropped, the deviations involving the workout dropped, and the ones its
 * check accepted stored, each replacing one stored for the same slot, date and label.
 */
private fun PlanRecord.settled(
    workoutId: Long,
    state: String,
): PlanRecord {
    val deletion = deletedWorkouts[workoutId] ?: return this
    if (deletion.state != DeletionState.PENDING || state == DeletionState.PENDING) {
        return copy(deletedWorkouts = deletedWorkouts + (workoutId to deletion.copy(state = state)))
    }
    val accepted = deletion.accepted
    val kept =
        acceptedDeviations
            .filterNot { d -> d.workoutId == workoutId || workoutId in d.targets }
            .filterNot { d -> accepted.any { it.workoutId == d.workoutId && it.date == d.date && it.label == d.label } }
    return copy(
        deletedWorkouts = deletedWorkouts + (workoutId to deletion.copy(state = state, accepted = emptyList())),
        movedWorkouts = movedWorkouts - workoutId,
        movedEvents = movedEvents - deletion.eventId,
        acceptedDeviations = kept + accepted,
    )
}
