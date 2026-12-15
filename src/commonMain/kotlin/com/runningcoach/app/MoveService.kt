package com.runningcoach.app

import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.WorkoutDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.MoveCheckInput
import com.runningcoach.domain.MoveExpectedEvent
import com.runningcoach.domain.MoveExpectedSlot
import com.runningcoach.domain.MoveVerificationInput
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.VerificationInput
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.sha256Hex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * Moves a plan workout to another day, or swaps it with the one there, in place (move SPEC C1, REQUEST decision 2): the
 * owner's folder workout and, for the applied plan, the athlete's existing calendar event, never re-applying the plan or
 * creating or removing an event. With AcceptService, the only caller of `IntervalsClient.updateEvent`.
 */
class MoveService(
    private val session: CalendarEditSession,
    private val recovery: MoveRecovery? = defaultMoveRecovery(),
) {
    /** Whether [athleteId] may move folder [folderId]'s workout [workoutId] (AC 1–10). */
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
                read.refusal != null || today == null -> MoveEntryStatus.Disabled(read.refusal ?: MoveCheck.NO_TIME_ZONE)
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

    /** The move of [sourceWorkoutId] to [destination] checked against fresh reads; it may hold hard blocks (AC 21). */
    suspend fun preview(
        folderId: Long,
        sourceWorkoutId: Long,
        destination: LocalDate,
        athleteId: String = session.selectedAthleteId.value,
    ): MovePreviewResult =
        try {
            val read = session.readPlan(folderId, athleteId)
            val refusal = read?.refusal
            when {
                read == null -> MovePreviewResult.Failure(NOT_FOUND)
                refusal != null -> MovePreviewResult.Disabled(refusal)
                else -> MovePreviewResult.Ready(checked(read, sourceWorkoutId, destination, athleteId).preview)
            }
        } catch (e: IntervalsApiException) {
            MovePreviewResult.Failure(e.message.orEmpty())
        } catch (e: PreferencesException) {
            MovePreviewResult.Failure(e.message.orEmpty())
        }

    /**
     * Writes [preview]'s move for [athleteId] under their write lock, once every input it was checked from reads the same
     * again (AC 88–92, 156): the workout PUT(s) under the owner, then, for the applied plan, the event PUT(s) under the
     * athlete, restoring what was written if one fails (AC 93–96) or once another athlete has been selected since the save
     * began, then a GET-only read-back. Never with a hard block, nor with a violation unless [accepted] with a non-blank [reason]
     * (AC 28, 65).
     */
    suspend fun save(
        preview: MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String = session.selectedAthleteId.value,
    ): MoveSaveResult {
        if (preview.athleteId != athleteId) return MoveSaveResult.NotWritable(OTHER_ATHLETE)
        val selection = session.selectionEpoch
        preview.check.hardBlocks
            .firstOrNull()
            ?.let { return MoveSaveResult.NotWritable(it) }
        if (preview.check.violations.isNotEmpty() && (!accepted || reason.isBlank())) {
            return MoveSaveResult.NotWritable(DEVIATION_NEEDED)
        }
        return session.writes.runOrBusy(athleteId, MoveSaveResult.Busy) {
            if (recovery != null) return@runOrBusy saveRecovered(recovery, preview, accepted, reason, athleteId, selection)
            try {
                saveExclusive(preview, accepted, reason, athleteId, selection)
            } catch (e: IntervalsApiException) {
                MoveSaveResult.Failure("${e.method} ${e.path}", "${e.message} Nothing was written.")
            } catch (e: PreferencesException) {
                MoveSaveResult.Failure(PREFERENCES_CALL, "${e.message} Nothing was written.")
            }
        }
    }

    /**
     * [save] under the lock: what is written comes from the move checked again now, never from [preview]'s check, which is
     * only compared with it. A preview that is not exactly the fresh one, an input changed or its check altered, is Stale;
     * the fresh check's hard blocks and violations are gated again. [selection] is the session's selection epoch when the
     * save began.
     */
    private suspend fun saveExclusive(
        preview: MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
        selection: Long,
    ): MoveSaveResult {
        val ready =
            when (val prepared = prepare(preview, accepted, reason, athleteId)) {
                is Prepared.Refused -> return prepared.result
                is Prepared.Ready -> prepared
            }
        val writes = ready.writes
        val written = mutableListOf<Write>()
        // The PUT out now, which a cancellation may have landed.
        var sending: Write? = null
        try {
            for (write in writes) {
                // Once another athlete is selected, even if [athleteId] is selected again since, no write of this move goes
                // out: what it wrote is restored and the rest is never sent.
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != selection) {
                    return restored(write.call, "${write.call} was not sent: $SWITCHED", written, writes)
                }
                sending = write
                try {
                    write.send()
                } catch (e: IntervalsApiException) {
                    // A failed PUT is read once before anything is restored: if it shows the new values, it was written (AC 95).
                    // Every failure is read, as a retried PUT may have landed on an attempt before the one whose status failed.
                    val landed = runCatchingApi { write.landed() }
                    sending = null
                    if (landed == true) {
                        written += write
                        continue
                    }
                    // Unread, it may still land, so it is restored with the rest.
                    val toRestore = if (landed == null) written + write else written
                    return restored(write.call, "${write.call} failed (${e.message}).", toRestore, writes)
                }
                sending = null
                written += write
            }
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call, it restores what it wrote before the lock is released.
            stopped(e, sending, written, writes)
            throw e
        }
        // Every PUT landed: the move is recorded, even once cancelled, so the plan record holds what intervals.icu now does.
        withContext(NonCancellable) { recordMove(ready.read.folder.id, ready.changes, ready.violations, reason) }
            ?.let { return MoveSaveResult.Failure(PREFERENCES_CALL, it) }
        return readBack(ready.read, athleteId, ready.moves, ready.events, ready.swap, ready.recorded, ready.fresh.events)
    }

    /** A move checked again under the lock: ready to write, or refused with nothing sent. */
    private sealed interface Prepared {
        class Refused(
            val result: MoveSaveResult,
        ) : Prepared

        /** The [writes] in order, each moved slot's event as read ([events]), and the plan record once [recorded]. */
        class Ready(
            val read: PlanRead,
            val fresh: Checked,
            val changes: List<MoveChange>,
            val violations: List<MoveViolation>,
            val swap: Boolean,
            val moves: List<Move>,
            val events: Map<Long, EventDto>,
            val writes: List<Write>,
            val recorded: PlanRecord,
        ) : Prepared
    }

    /** [saveExclusive]'s reads and checks, which send nothing. */
    private suspend fun prepare(
        preview: MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
    ): Prepared {
        val refused = { result: MoveSaveResult -> Prepared.Refused(result) }
        val read = session.readPlan(preview.folderId, athleteId) ?: return refused(MoveSaveResult.NotWritable(NOT_FOUND))
        read.refusal?.let { return refused(MoveSaveResult.NotWritable(it)) }
        val fresh = checked(read, preview.sourceWorkoutId, preview.destination, athleteId)
        if (fresh.preview != preview) return refused(MoveSaveResult.Stale(fresh.preview))
        val check = fresh.preview.check
        check.hardBlocks.firstOrNull()?.let { return refused(MoveSaveResult.NotWritable(it)) }
        if (check.violations.isNotEmpty() && (!accepted || reason.isBlank())) return refused(MoveSaveResult.NotWritable(DEVIATION_NEEDED))
        val changes = check.changes
        val swap = changes.size > 1
        val workouts = read.workouts.associateBy { it.id }
        val dates = read.plan.workouts.associate { it.workout.id to it.date }
        val events =
            if (read.applied) {
                changes.associate { it.receivingWorkoutId to fresh.slotEvent(dates.getValue(it.receivingWorkoutId), it.receivingWorkoutId) }
            } else {
                emptyMap()
            }
        if (events.values.any { it == null }) return refused(MoveSaveResult.NotWritable(NO_EVENT))
        // A swap writes each session's text into the other slot; a slot without one would keep its own.
        if (swap &&
            (changes.any { workouts.getValue(it.workoutId).description == null } || events.values.any { it?.description == null })
        ) {
            return refused(MoveSaveResult.NotWritable(NO_DESCRIPTION))
        }
        val folderStart = checkNotNull(read.folder.startDate) { "A checked move's folder has a start" }
        // The source's own slot is written first, then the destination's (AC 80).
        val moves =
            changes
                .sortedBy { it.receivingWorkoutId != preview.sourceWorkoutId }
                .map { Move(it, workouts.getValue(it.workoutId), workouts.getValue(it.receivingWorkoutId), folderStart) }
        val eventOf = { id: Long -> checkNotNull(events[id]) }
        val eventWrites =
            if (read.applied) {
                moves.map { eventWrite(athleteId, it, eventOf(it.change.receivingWorkoutId), eventOf(it.change.workoutId), swap) }
            } else {
                emptyList()
            }
        val writes = moves.map { workoutWrite(read.folder.id, it, swap) } + eventWrites
        val recorded = movedRecord(checkNotNull(read.record), changes, check.violations, reason)
        return Prepared.Ready(read, fresh, changes, check.violations, swap, moves, events.mapValues { eventOf(it.key) }, writes, recorded)
    }

    /**
     * A browser [save] under the lock, with [recovery] holding the move from before its first read until its outcome is
     * established: the plan slots are reserved, the move is checked again as on desktop, and its writes and events are
     * recorded before the first PUT. Once one is sent the sequence is not stopped by another selection. A PUT that fails is
     * read once: shown landed, the sequence goes on; otherwise nothing is restored or sent again and the move stays
     * pending, for a fresh read to settle ([reconcile]) or, when it cannot tell, the user ([confirmCheckedMove]).
     */
    private suspend fun saveRecovered(
        recovery: MoveRecovery,
        preview: MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
        selection: Long,
    ): MoveSaveResult {
        val slots =
            preview.check.changes
                .flatMap { listOf(it.workoutId, it.receivingWorkoutId) }
                .distinct()
        val pending =
            try {
                recovery.begin(athleteId, session.ownerId, preview.folderId, preview.sourceWorkoutId, preview.destination, slots)
                    ?: return MoveSaveResult.NotWritable(PENDING_CALENDAR_EDIT)
            } catch (e: CalendarEditRecoveryException) {
                return MoveSaveResult.NotWritable(e.message.orEmpty())
            }
        val prepared =
            try {
                recovery.withPending(pending) { prepare(preview, accepted, reason, athleteId) }
            } catch (e: IntervalsApiException) {
                return released(recovery, pending, MoveSaveResult.Failure("${e.method} ${e.path}", "${e.message} Nothing was written."))
            } catch (e: PreferencesException) {
                return released(recovery, pending, MoveSaveResult.Failure(PREFERENCES_CALL, "${e.message} Nothing was written."))
            }
        val ready =
            when (prepared) {
                is Prepared.Refused -> return released(recovery, pending, prepared.result)
                is Prepared.Ready -> prepared
            }
        val first = ready.writes.first()
        if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != selection) {
            return released(
                recovery,
                pending,
                MoveSaveResult.Failure(first.call, "${first.call} was not sent: $SWITCHED Nothing was written."),
            )
        }
        val record = checkNotNull(ready.read.record)
        val next =
            pending.copy(
                swap = ready.swap,
                workoutPuts = ready.writes.mapNotNull { it.workoutPut },
                eventPuts = ready.writes.mapNotNull { it.eventPut },
                recordBefore = MoveBookkeeping(record.movedWorkouts, record.acceptedDeviations),
                recordAfter = MoveBookkeeping(ready.recorded.movedWorkouts, ready.recorded.acceptedDeviations),
            )
        val sending =
            try {
                recovery.expand(pending, next) ?: return released(recovery, pending, MoveSaveResult.NotWritable(PENDING_CALENDAR_EDIT))
            } catch (e: CalendarEditRecoveryException) {
                // Either record may have been stored, and nothing was sent: whichever it is is released now.
                val released = withContext(NonCancellable) { finish(recovery, next) || finish(recovery, pending) }
                if (released) return MoveSaveResult.NotWritable("${e.message} Nothing was written.")
                return MoveSaveResult.Failure(PREFERENCES_CALL, "${e.message} Nothing was written. $UNRELEASED", uncertain = true)
            }
        return recovery.withPending(sending) { sendRecorded(recovery, sending, ready, athleteId) }
    }

    /** [saveRecovered]'s PUTs, bookkeeping and read-back, with [pending] recording them; released only once verified. */
    private suspend fun sendRecorded(
        recovery: MoveRecovery,
        pending: PendingMove,
        ready: Prepared.Ready,
        athleteId: String,
    ): MoveSaveResult {
        for (write in ready.writes) {
            try {
                write.send()
            } catch (e: IntervalsApiException) {
                // A failed PUT may still land: one read showing it landed lets the rest go on, and nothing is sent again.
                if (runCatchingApi { write.landed() } == true) continue
                return MoveSaveResult.Failure(write.call, "${write.call} failed (${e.message}). $PENDING_CALENDAR_EDIT", uncertain = true)
            }
        }
        if (!recordSettled(pending)) {
            return MoveSaveResult.Failure(
                PREFERENCES_CALL,
                "The move was written, but its plan record could not be stored. $PENDING_CALENDAR_EDIT",
                uncertain = true,
            )
        }
        return when (
            val result =
                readBack(
                    ready.read,
                    athleteId,
                    ready.moves,
                    ready.events,
                    ready.swap,
                    ready.recorded,
                    ready.fresh.events,
                )
        ) {
            is MoveSaveResult.Success ->
                if (finish(recovery, pending)) {
                    result
                } else {
                    MoveSaveResult.Failure(PREFERENCES_CALL, "The move was written and read back. $PENDING_CALENDAR_EDIT", uncertain = true)
                }
            is MoveSaveResult.VerificationFailed -> result.copy(warning = PENDING_CALENDAR_EDIT)
            is MoveSaveResult.Failure -> result.copy(message = "${result.message} $PENDING_CALENDAR_EDIT", uncertain = true)
            else -> result
        }
    }

    /**
     * Stores [pending]'s bookkeeping in its plan record, the moved workouts and accepted deviations as the move records
     * them, unless the record already holds it; false when it could not be stored, or the record holds neither what the
     * move found nor what it records.
     */
    private suspend fun recordSettled(pending: PendingMove): Boolean {
        val before = checkNotNull(pending.recordBefore)
        val after = checkNotNull(pending.recordAfter)
        val key = pending.folderId.toString()
        var held = false
        try {
            retryingUpdate(recovery != null) {
                session.verificationPreferences.preferencesIo("write") { store ->
                    store.update { p ->
                        held = false
                        val record = p.plans[key] ?: return@update p
                        when (MoveBookkeeping(record.movedWorkouts, record.acceptedDeviations)) {
                            after -> p.also { held = true }
                            before -> {
                                held = true
                                val moved = record.copy(movedWorkouts = after.movedWorkouts, acceptedDeviations = after.acceptedDeviations)
                                p.copy(plans = p.plans + (key to moved))
                            }
                            else -> p
                        }
                    }
                }
            }
        } catch (e: PreferencesException) {
            session.calendarEditLog("Move ${pending.id} not recorded: ${e.message}")
            return false
        }
        return held
    }

    private suspend fun finish(
        recovery: MoveRecovery,
        pending: PendingMove,
    ): Boolean =
        try {
            recovery.finish(pending)
        } catch (e: CalendarEditRecoveryException) {
            false
        }

    /** [result] of a move that sent nothing, once [pending] is released; an unreleased one the next reconcile releases. */
    private suspend fun released(
        recovery: MoveRecovery,
        pending: PendingMove,
        result: MoveSaveResult,
    ): MoveSaveResult {
        if (!finish(recovery, pending)) session.calendarEditLog("Move ${pending.id} sent nothing but stays reserved until reconciled")
        return result
    }

    /**
     * The browser moves whose outcome is not yet established, [athleteId]'s or, when null, every athlete's; none on
     * desktop.
     */
    suspend fun pendingMoves(athleteId: String? = null): PendingEdits<PendingMove> =
        try {
            PendingEdits.Listed(recovery?.pending(athleteId).orEmpty())
        } catch (e: CalendarEditRecoveryException) {
            PendingEdits.Failure(e.message.orEmpty())
        }

    /**
     * Settles every athlete's pending browser moves from fresh reads, each under that athlete's write lock and with GET
     * requests only: one that sent nothing is released, and one whose every write reads back as sent is recorded and
     * released. Any other stays pending, as a request may still arrive; [confirmCheckedMove] releases it once the user
     * has checked intervals.icu. Desktop has none.
     */
    suspend fun reconcile(): List<PendingEditResult> {
        val recovery = recovery ?: return emptyList()
        val athletes =
            when (val listed = pendingMoves()) {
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
                pending.map { settle(recovery, it, checked = false) }
            }
        }
    }

    /**
     * Only after the user has checked intervals.icu and accepts that the request could still arrive: releases pending move
     * [id] with no write, under its athlete's write lock, recording it first when every write reads back as sent. The
     * calendar is then reviewed again from what intervals.icu holds.
     */
    suspend fun confirmCheckedMove(id: String): PendingEditResult {
        val recovery = recovery ?: return PendingEditResult.NotPending
        val athleteId =
            when (val listed = pendingMoves()) {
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
            pending?.let { settle(recovery, it, checked = true) } ?: PendingEditResult.NotPending
        }
    }

    private suspend fun settle(
        recovery: MoveRecovery,
        pending: PendingMove,
        checked: Boolean,
    ): PendingEditResult = recovery.withPending(pending) { settleExclusive(recovery, pending, checked) }

    private suspend fun settleExclusive(
        recovery: MoveRecovery,
        pending: PendingMove,
        checked: Boolean,
    ): PendingEditResult {
        val unreleased = PendingEditResult.Failure(PENDING_CALENDAR_EDIT)
        if (!pending.sending) return if (finish(recovery, pending)) PendingEditResult.Released else unreleased
        val workouts: List<WorkoutDto>
        val events: List<EventDto>
        try {
            workouts = session.client.getWorkouts(pending.ownerId, pending.folderId)
            val dates = pending.eventPuts.flatMap { listOf(it.from, it.to) }
            events = if (dates.isEmpty()) emptyList() else session.client.getEvents(pending.athleteId, dates.min(), dates.max())
        } catch (e: IntervalsApiException) {
            return PendingEditResult.Failure("Couldn't read intervals.icu: ${e.message}")
        }
        val workoutStates =
            pending.workoutPuts.map { put ->
                val read = workouts.firstOrNull { it.id == put.workoutId }
                "workout ${put.workoutId}" to putState(read?.holds(put.after), read?.holds(put.before))
            }
        val eventStates =
            pending.eventPuts.map { put ->
                val read = events.firstOrNull { it.id == put.eventId }
                "event ${put.eventId}" to putState(read?.holds(put.after, pending.swap), read?.holds(put.before, pending.swap))
            }
        val states = workoutStates + eventStates
        // An event read back without its plan link, or not read back, is mapped to its slot, as after a save (AC 101, 105).
        val unlinked =
            pending.eventPuts
                .filter { put ->
                    events.firstOrNull { it.id == put.eventId }?.let { it.planFolderId == null || it.planWorkoutId == null }
                        ?: true
                }.associate { it.eventId to it.slotId }
        if (states.all { it.second == SENT }) {
            if (!recordSettled(pending)) return PendingEditResult.Failure("The move landed, but its plan record could not be stored.")
            mapMoved(pending.folderId, pending.athleteId, unlinked)?.let { session.calendarEditLog("Move ${pending.id}:$it") }
            return if (finish(recovery, pending)) PendingEditResult.Settled else unreleased
        }
        if (!checked) return PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)
        mapMoved(
            pending.folderId,
            pending.athleteId,
            unlinked,
        )?.let { return PendingEditResult.Failure("Move ${pending.id} not released:$it") }
        if (!finish(recovery, pending)) return unreleased
        val found = states.joinToString { (what, state) -> "$what $state" }
        return PendingEditResult.Checked("Read back: $found. Fix any that disagree in intervals.icu. $CHECKED_CALENDAR_EDIT")
    }

    /** How a pending PUT's object reads back: as sent, as before, or otherwise (changed or missing). */
    private fun putState(
        sent: Boolean?,
        before: Boolean?,
    ): String =
        when {
            sent == true -> SENT
            before == true -> AS_BEFORE
            else -> OTHERWISE
        }

    /**
     * Stores in folder [folderId]'s record, once the writes landed, the move as [movedRecord] records it, every other
     * field and record kept (AC 113). A message saying it failed, else null.
     */
    private suspend fun recordMove(
        folderId: Long,
        changes: List<MoveChange>,
        violations: List<MoveViolation>,
        reason: String,
    ): String? {
        val key = folderId.toString()
        return try {
            session.verificationPreferences.preferencesIo("write") { store ->
                store.update { p ->
                    val record = p.plans[key] ?: return@update p
                    p.copy(plans = p.plans + (key to movedRecord(record, changes, violations, reason)))
                }
            }
            null
        } catch (e: PreferencesException) {
            "The move was written, but its plan record could not be stored (${e.message}), so it holds neither the moved " +
                "workouts nor an accepted deviation."
        }
    }

    /**
     * [record] with [changes]' receiving slots each on its resulting date (AC 109), and each of [violations], accepted with
     * [reason], as a deviation of each moved session it concerns, on its new date, with the workouts its rule targets
     * (AC 110). The deviations stored before follow their sessions, targets too: a moved session keeps its own on their
     * dates, where they lapse until it returns (AC 126), and a swap exchanges the two slots' (AC 111). A new one replaces
     * one stored for the same slot, date and label.
     */
    private fun movedRecord(
        record: PlanRecord,
        changes: List<MoveChange>,
        violations: List<MoveViolation>,
        reason: String,
    ): PlanRecord {
        val dates = changes.associate { it.receivingWorkoutId to it.to }
        // The slot each moved session leaves for the one receiving it: itself for a move, the other slot for a swap.
        val receiving = changes.associate { it.workoutId to it.receivingWorkoutId }
        val follow = { id: Long -> receiving[id] ?: id }
        val stored = PlanDeviations.storedReason(reason)
        val deviations =
            violations.flatMap { v ->
                v.workoutIds.map { id ->
                    DtoMapping.acceptedDeviationRecord(
                        AcceptedDeviation(
                            id,
                            dates.getValue(id),
                            v.label,
                            v.weekMonday,
                            stored,
                            v.targets,
                        ),
                    )
                }
            }
        val followed =
            record.acceptedDeviations
                .map { d -> d.copy(workoutId = follow(d.workoutId), targets = d.targets.mapKeys { follow(it.key) }) }
                .filterNot { d -> deviations.any { it.workoutId == d.workoutId && it.date == d.date && it.label == d.label } }
        return record.copy(
            movedWorkouts = record.movedWorkouts + dates.mapValues { it.value.toString() },
            acceptedDeviations = followed + deviations,
        )
    }

    /**
     * [failedCall] failed, or was not sent, as [head] says, after [written]: each of [written] restored in reverse order
     * (AC 93, 94), and the objects left disagreeing named with their dates when a restoring PUT fails (AC 96).
     */
    private suspend fun restored(
        failedCall: String,
        head: String,
        written: List<Write>,
        all: List<Write>,
    ): MoveSaveResult.Failure {
        // Restored last written first, to the end even once cancelled; those whose restoring PUT failed are left as written.
        val left = withContext(NonCancellable) { written.reversed().filter { runCatchingApi { it.restore() } == null } }
        val restoredOnes = written.filter { it !in left }
        val message =
            when {
                left.isNotEmpty() ->
                    "$head Restoring ${left.joinToString { it.label }} failed, so these now disagree: " +
                        "${all.joinToString { if (it in left) it.after else it.before }}. Fix them in intervals.icu."
                restoredOnes.isEmpty() -> "$head Nothing was written."
                else -> "$head Restored ${restoredOnes.joinToString { it.label }}."
            }
        return MoveSaveResult.Failure(failedCall, message)
    }

    /**
     * The write sequence stopped by [cause], a cancellation or an unexpected exception, after [written] landed, while
     * [sending] was out, if one was: under [NonCancellable], so it ends before the write lock is released, [sending] is
     * read once and restored with [written] unless it read back unchanged, as after a failed PUT ([restored]). [cause]
     * goes on to the caller, so the outcome is logged.
     */
    private suspend fun stopped(
        cause: Throwable,
        sending: Write?,
        written: List<Write>,
        all: List<Write>,
    ) {
        val failure =
            withContext(NonCancellable) {
                val mayHaveLanded = sending?.takeIf { s -> runCatchingApi { s.landed() } != false }
                val call = sending?.call ?: written.lastOrNull()?.call ?: all.first().call
                val head = "The move stopped${sending?.let { " during ${it.call}" }.orEmpty()} (${cause::class.simpleName})."
                restored(call, head, written + listOfNotNull(mayHaveLanded), all)
            }
        session.calendarEditLog("Move save stopped: ${failure.message}")
    }

    /**
     * The GET-only read-back (AC 97–108): the folder's workouts and, for the applied plan, the athlete's events over the
     * moved dates, verified ([PlanVerifier.verifyMove]) against each moved slot and event and the plan as [recorded] after
     * the move, and against [read] and the athlete's events read before it ([before]), so a check failing alike then is
     * reported as pre-existing; an event whose plan link read back dropped, or that did not read back, is mapped to its
     * workout in the plan record whatever the checks find, as is every moved event when the read-back fails.
     */
    private suspend fun readBack(
        read: PlanRead,
        athleteId: String,
        moves: List<Move>,
        events: Map<Long, EventDto>,
        swap: Boolean,
        recorded: PlanRecord,
        before: List<CalendarEvent>,
    ): MoveSaveResult {
        val ownerId = session.ownerId
        val dates = moves.flatMap { listOf(it.change.from, it.change.to) }
        var call = "GET /athlete/$ownerId/workouts"
        val everyMoved = events.map { (slot, event) -> event.id to slot }.toMap()
        val (workoutsBack, eventsBack) =
            try {
                val workouts = session.folderWorkouts(read.folder.id)
                call = "GET /athlete/$athleteId/events"
                workouts to
                    if (read.applied) {
                        session.client.getEvents(athleteId, dates.min(), dates.max())
                    } else {
                        emptyList()
                    }
            } catch (e: IntervalsApiException) {
                val unmapped = mapMoved(read.folder.id, athleteId, everyMoved)
                return MoveSaveResult.Failure(
                    call,
                    "The move was written but not verified: $call failed (${e.message}).${unmapped.orEmpty()}",
                )
            } catch (e: Throwable) {
                // Cancelled or stopped unread, every moved event is mapped as when the read-back fails (AC 105).
                withContext(NonCancellable) { mapMoved(read.folder.id, athleteId, everyMoved) }
                throw e
            }
        val intent = recorded.takeUnless { it.external }?.let(DtoMapping::planIntent) ?: PlanIntent.NONE
        val runHistory =
            recorded.basis
                ?.let(DtoMapping::progressionBasis)
                ?.recentRuns
                .orEmpty()
                .let { history ->
                    read.plan.method?.let { RunSpikeGuard.withPostRace(history, intent, it.volumeUnit) } ?: history
                }
        val base =
            VerificationInput(
                folder = read.folder,
                workouts = workoutsBack,
                expectedWorkoutCount = read.workouts.count { it.id !in recorded.recordedDeletions },
                method = read.plan.method,
                appliedPlan = read.appliedPlan,
                requestedStartDate = recorded.requestedStartDate?.let(LocalDate::parse),
                raceDate = recorded.goalRaceDate?.let(LocalDate::parse),
                futureEvents = eventsBack.map(DtoMapping::event).takeIf { read.applied },
                today = checkNotNull(read.today) { "A move is saved only with the athlete's today" },
                scope =
                    VerificationScope.AfterMove(
                        WorkoutClassifier.longRunShareViolations(read.plan, intent).size,
                        dates.min()..dates.max(),
                        dates.toSet(),
                    ),
                external = recorded.external,
                intent = intent,
                movedWorkoutIds = recorded.movedWorkouts.keys,
                acceptedDeviations = DtoMapping.acceptedDeviations(recorded),
                distanceUnit = recorded.planUnit,
                walksCounted = recorded.walksCountedIn,
                deletedWorkoutIds = recorded.recordedDeletions,
                runHistory = runHistory,
            )
        val expectedEvents =
            moves.mapNotNull { m ->
                val sent = events[m.change.receivingWorkoutId] ?: return@mapNotNull null
                val from = events.getValue(m.change.workoutId)
                MoveExpectedEvent(
                    sent.id,
                    m.change.receivingWorkoutId,
                    sent.planFolderId,
                    sent.planWorkoutId,
                    m.change.to,
                    (if (swap) from.name else sent.name).orEmpty(),
                    if (swap) from.description else sent.description,
                )
            }
        val report =
            PlanVerifier.verifyMove(
                MoveVerificationInput(
                    base = base,
                    // A swapped slot's steps, which the rules read it by, must follow its new description (M3 step 3).
                    expectedSlots =
                        moves.map { m ->
                            MoveExpectedSlot(m.slot.id, m.toDay, m.session.name, m.session.description, m.session.doc.takeIf { swap })
                        },
                    expectedEvents = expectedEvents,
                    applied = read.applied,
                    movedWorkoutIds = moves.map { it.change.receivingWorkoutId }.toSet(),
                    movedEvents = recorded.movedEventsOf(athleteId, eventsBack.map { it.id }),
                    beforeWorkouts = read.workouts,
                    beforeEvents =
                        before
                            .filter {
                                it.date in dates.min()..dates.max()
                            }.takeIf { read.applied },
                ),
            )
        // Every event read back without its link is mapped whatever else the report finds (AC 101), as is one that did not
        // read back (AC 105); a link to another workout is reported and left alone (AC 102).
        val eventsById = eventsBack.associateBy { it.id }
        val toMap =
            events
                .filterValues { sent -> eventsById[sent.id]?.let { it.planFolderId == null || it.planWorkoutId == null } ?: true }
                .map { (slot, sent) -> sent.id to slot }
                .toMap()
        mapMoved(read.folder.id, athleteId, toMap)?.let {
            val verdict = if (report.passed) "read back" else "read back otherwise (${report.failing.joinToString { c -> c.name }})"
            return MoveSaveResult.Failure(PREFERENCES_CALL, "The move was written and $verdict.$it")
        }
        return outcome(report)
    }

    private fun outcome(report: VerificationReport): MoveSaveResult =
        if (report.passed) MoveSaveResult.Success(report) else MoveSaveResult.VerificationFailed(report)

    /**
     * Adds [events] (event id to workout id) on [athleteId]'s calendar to folder [folderId]'s record, each with that
     * athlete, keeping every other field (AC 101, 105); a sentence saying it failed when the preferences file could not be
     * written, else null.
     */
    private suspend fun mapMoved(
        folderId: Long,
        athleteId: String,
        events: Map<Long, Long>,
    ): String? {
        if (events.isEmpty()) return null
        val key = folderId.toString()
        val moved = events.mapValues { (_, workoutId) -> MovedEventRecord(workoutId, athleteId) }
        return try {
            retryingUpdate(recovery != null) {
                session.verificationPreferences.preferencesIo("write") { store ->
                    store.update { p ->
                        val record = p.plans[key] ?: return@update p
                        p.copy(plans = p.plans + (key to record.copy(movedEvents = record.movedEvents + moved)))
                    }
                }
            }
            null
        } catch (e: PreferencesException) {
            " Its event ids ${events.keys.joinToString()} could not be stored (${e.message}); a later replace may leave them behind."
        }
    }

    /** One moved session: [change], the [session] it carries as read, the [slot] receiving it, and that slot's new day. */
    private class Move(
        val change: MoveChange,
        val session: PlanWorkout,
        val slot: PlanWorkout,
        folderStart: LocalDate,
    ) {
        val toDay: Int = folderStart.daysUntil(change.to)
    }

    /**
     * One PUT of the sequence: how it is [send]t, restored, and read back to tell whether it [landed]; as a browser move
     * records it, a [workoutPut] or an [eventPut].
     */
    private class Write(
        val call: String,
        val label: String,
        val before: String,
        val after: String,
        val send: suspend () -> Unit,
        val restore: suspend () -> Unit,
        val landed: suspend () -> Boolean,
        val workoutPut: PendingWorkoutPut? = null,
        val eventPut: PendingEventPut? = null,
    )

    /**
     * [move]'s workout PUT under the owner: a move sets its slot's day, keeping its name and description; a swap writes the
     * session's name and description into the slot and sends no day (AC 77, 80, 82).
     */
    private fun workoutWrite(
        folderId: Long,
        move: Move,
        swap: Boolean,
    ): Write {
        val ownerId = session.ownerId
        val slot = move.slot
        val source = move.session
        val body =
            if (swap) {
                WorkoutUpdateDto(
                    source.name,
                    source.description,
                )
            } else {
                WorkoutUpdateDto(slot.name, slot.description, move.toDay)
            }
        val original = if (swap) WorkoutUpdateDto(slot.name, slot.description) else WorkoutUpdateDto(slot.name, slot.description, slot.day)
        val date = move.change.to
        return Write(
            call = "PUT /athlete/$ownerId/workouts/${slot.id}",
            label = "workout ${slot.id}",
            before =
                if (swap) {
                    "workout ${slot.id} holding ${slot.name}"
                } else {
                    "workout ${slot.id} on ${formatDisplayDate(
                        move.change.from,
                    )}"
                },
            after = if (swap) "workout ${slot.id} holding ${source.name}" else "workout ${slot.id} on ${formatDisplayDate(date)}",
            send = { session.client.updateWorkout(ownerId, slot.id, body) },
            restore = { session.client.updateWorkout(ownerId, slot.id, original) },
            landed = {
                session.client
                    .getWorkouts(ownerId, folderId)
                    .firstOrNull { it.id == slot.id }
                    ?.holds(body) == true
            },
            workoutPut = PendingWorkoutPut(slot.id, body, original),
        )
    }

    /**
     * [move]'s event PUT under [athleteId] on the receiving slot's [event]: a move sets its start to the new date at the
     * same time of day, and shifts an end alike (AC 78, 79); a swap writes [from]'s name and description (AC 81). Either
     * way the body carries the event's own plan link and nothing else.
     */
    private fun eventWrite(
        athleteId: String,
        move: Move,
        event: EventDto,
        from: EventDto,
        swap: Boolean,
    ): Write {
        val shift = move.change.from.daysUntil(move.change.to)
        val folderId = event.planFolderId
        val workoutId = event.planWorkoutId
        val body =
            if (swap) {
                EventUpdateDto(name = from.name, description = from.description, planFolderId = folderId, planWorkoutId = workoutId)
            } else {
                EventUpdateDto(
                    shifted(event.startDateLocal, shift),
                    event.endDateLocal?.let { shifted(it, shift) },
                    null,
                    null,
                    folderId,
                    workoutId,
                )
            }
        val original =
            if (swap) {
                EventUpdateDto(name = event.name, description = event.description, planFolderId = folderId, planWorkoutId = workoutId)
            } else {
                EventUpdateDto(event.startDateLocal, event.endDateLocal, null, null, folderId, workoutId)
            }
        val dates = listOf(move.change.from, move.change.to)
        return Write(
            call = "PUT /athlete/$athleteId/events/${event.id}",
            label = "event ${event.id}",
            before = if (swap) "event ${event.id} holding ${event.name}" else "event ${event.id} on ${formatDisplayDate(move.change.from)}",
            after = if (swap) "event ${event.id} holding ${from.name}" else "event ${event.id} on ${formatDisplayDate(move.change.to)}",
            send = { session.client.updateEvent(athleteId, event.id, body) },
            restore = { session.client.updateEvent(athleteId, event.id, original) },
            landed = {
                session.client
                    .getEvents(athleteId, dates.min(), dates.max())
                    .firstOrNull { it.id == event.id }
                    ?.holds(body, swap) == true
            },
            eventPut = PendingEventPut(event.id, move.change.receivingWorkoutId, move.change.from, move.change.to, body, original),
        )
    }

    /** Whether this workout, read back, holds what [body] sends. */
    private fun WorkoutDto.holds(body: WorkoutUpdateDto): Boolean =
        day == (body.day ?: day) && name == body.name && description == body.description

    /** Whether this event, read back, holds what [body] sends: a swap's text, or a move's start. */
    private fun EventDto.holds(
        body: EventUpdateDto,
        swap: Boolean,
    ): Boolean = if (swap) name == body.name && description == body.description else startDateLocal == body.startDateLocal

    /** [local], a `YYYY-MM-DDThh:mm:ss` date-time, [days] later at the same time of day. */
    private fun shifted(
        local: String,
        days: Int,
    ): String = LocalDate.parse(local.take(DATE_LENGTH)).plus(days, DateTimeUnit.DAY).toString() + local.drop(DATE_LENGTH)

    /** Why [this] plan's workouts may not be moved, if so (AC 6–8, 10). */
    private val PlanRead.refusal: String?
        get() =
            when {
                record == null -> NO_RECORD
                today == null -> MoveCheck.NO_TIME_ZONE
                sharedWith != null -> "This plan is also applied to ${name(sharedWith)}; moving it would leave their calendar out of step."
                !applied && record.athleteId != athleteId ->
                    "This plan belongs to ${name(record.athleteId)}; select ${name(record.athleteId)} to move its workouts."
                else -> null
            }

    /**
     * A move checked from [read]: its [preview], the athlete's [events] as read for it, and their WORKOUT events of its
     * plan slots ([slotEvent]).
     */
    private class Checked(
        val preview: MovePreview,
        val events: List<CalendarEvent>,
        private val slotEvents: List<SlotEvent>,
    ) {
        /** Slot [workoutId]'s one event of the plan, dated [date] as its slot is; null when there is not exactly one so. */
        fun slotEvent(
            date: LocalDate,
            workoutId: Long,
        ): EventDto? =
            slotEvents
                .filter { it.workoutId == workoutId }
                .singleOrNull()
                ?.event
                ?.takeIf { DtoMapping.event(it).date == date }
    }

    /** The athlete's [event] of plan slot [workoutId]: by its plan link, or for one without a link by the plan record's map. */
    private data class SlotEvent(
        val workoutId: Long,
        val event: EventDto,
    )

    /**
     * The move of [sourceWorkoutId] to [destination] checked from [read] (which has a record and a today) and the
     * athlete's events, spans, away periods and today's run read now; its fingerprint covers the check's whole input,
     * the record, whether the plan is applied and every field of the slots' events.
     */
    private suspend fun checked(
        read: PlanRead,
        sourceWorkoutId: Long,
        destination: LocalDate,
        athleteId: String,
    ): Checked {
        val record = checkNotNull(read.record) { "A move is checked only with a plan record" }
        val today = checkNotNull(read.today) { "A move is checked only with the athlete's today" }
        val plan = read.plan
        val unit = plan.method.volumeUnit
        val sourceDate =
            plan.workouts
                .firstOrNull { it.workout.id == sourceWorkoutId }
                ?.date ?: destination
        val dates = setOf(sourceDate, destination)
        // As far back as the analysis reads, so an external plan's history basis sees the same spans (AC 64).
        val first = minOf(today.minus(ANALYSIS_EVENTS_BACK_DAYS, DateTimeUnit.DAY), sourceDate, destination)
        val raw =
            session.client.getEvents(
                athleteId,
                first.minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY),
                maxOf(sourceDate, destination),
            )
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
        // Only the moved sessions' dates are judged for availability, and only the destination for a race.
        val spans =
            (EventSpans.spans(events) + DtoMapping.awaySpans(read.settings.awayPeriods)).filter { s ->
                dates.any { s.covers(it) }
            }
        val races = events.filter { it.category in RACE_CATEGORIES && destination in it.date..it.lastDate }
        val slots =
            plan.workouts
                .filter { it.workout.id == sourceWorkoutId || it.date == destination }
                .map { it.workout.id }
                .toSet()
        // A plan workout's event names its slot by its plan link, or, once a move dropped the link, by the plan record's
        // map of this athlete's moved events, read on their own calendar (AC 101); an event linked elsewhere is not one.
        val mapped = MovedEvents.of(record, read.folder.id, session.ownerId, athleteId, events)
        val slotEvents =
            raw
                .filter { it.category == CalendarEvent.WORKOUT }
                .mapNotNull { event ->
                    val linked = event.planFolderId != null && event.planWorkoutId != null
                    val slot = if (linked) event.planWorkoutId.takeIf { event.planFolderId == read.folder.id } else mapped[event.id]
                    slot?.takeIf { it in slots }?.let { SlotEvent(it, event) }
                }.sortedBy { it.event.id }
        val input =
            MoveCheckInput(
                plan = plan,
                sourceWorkoutId = sourceWorkoutId,
                destination = destination,
                today = today,
                timeZoneValid = true,
                completedRunToday = today in dates && session.ranToday(today, athleteId),
                calendarSpans = spans,
                raceEvents = races,
                raceDate = record.goalRaceDate?.let(LocalDate::parse),
                intent = record.takeUnless { it.external }?.let(DtoMapping::planIntent) ?: PlanIntent.NONE,
                external = record.external,
                runsPerWeek = runsPerWeek(record, plan),
                // A generated plan is held to the ceiling it was built under, an external one as the analysis reads it.
                effectiveCeiling = planCeiling(read.settings, unit, plan, read.applied, record, asBuilt = true),
                // A generated plan's basis is the one it was built from (without one, both plans are walked from their own
                // first week alike); an external plan's is the athlete's history, as the analysis builds it.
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
        val check = MoveCheck.check(input)
        // The check is fingerprinted with its input, so a preview carrying another check is not this one's.
        val fingerprint = sha256Hex(listOf(input, record, read.applied, slotEvents, check).joinToString("\n"))
        // The accepted deviations that apply now and involve a moved session lapse once it is on its new date (AC 126).
        val moved = check.changes.map { it.workoutId }.toSet()
        val lapsing = PlanDeviations.live(DtoMapping.acceptedDeviations(record), plan).filter { d -> d.involved.keys.any { it in moved } }
        val preview = MovePreview(read.folder.id, athleteId, sourceWorkoutId, destination, check, fingerprint, lapsing)
        return Checked(preview, events, slotEvents)
    }

    companion object {
        /** `YYYY-MM-DD`, the date part of an event's local date-time. */
        private const val DATE_LENGTH = 10

        private val RACE_CATEGORIES = setOf(CalendarEvent.RACE_A, CalendarEvent.RACE_B, CalendarEvent.RACE_C)

        const val NO_RECORD = "Choose this plan's method to move its workouts."
        const val NOT_FOUND = "This workout is no longer in the plan; refresh the calendar."
        const val OTHER_ATHLETE = "This move was checked for another athlete; choose the date again."
        const val DEVIATION_NEEDED = "Accept the deviation and give a reason to save this move."
        const val NO_EVENT =
            "This workout's calendar event wasn't found on its date, so the move would leave the calendar out of step; check it " +
                "in intervals.icu."
        const val NO_DESCRIPTION = "A workout without a description can't be swapped; give it one in intervals.icu first."

        private const val UNRELEASED = "Its browser safety record could not be released; reconcile it before retrying."
        private const val SENT = "as moved"
        private const val AS_BEFORE = "as before"
        private const val OTHERWISE = "changed or missing"

        /** Why a move stopped part-way: the athlete it was for is no longer the selected one. */
        const val SWITCHED = "another athlete was selected during the save."
    }
}
