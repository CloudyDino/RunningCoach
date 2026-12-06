package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.MoveCheckInput
import com.runningcoach.domain.MoveCheckResult
import com.runningcoach.domain.MoveExpectedEvent
import com.runningcoach.domain.MoveExpectedSlot
import com.runningcoach.domain.MoveVerificationInput
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.VerificationInput
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.sha256Hex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Whether "Move to…" is offered for a plan workout, and if not why (move SPEC AC 1–10). */
sealed interface MoveEntryStatus {
    data object Enabled : MoveEntryStatus

    data class Disabled(
        val reason: String,
    ) : MoveEntryStatus

    /** What was needed could not be read. */
    data class Failure(
        val message: String,
    ) : MoveEntryStatus
}

/** A checked move, ready to show; or why the plan's workouts cannot be moved; or what could not be read. */
sealed interface MovePreviewResult {
    data class Ready(
        val preview: MovePreview,
    ) : MovePreviewResult

    data class Disabled(
        val reason: String,
    ) : MovePreviewResult

    data class Failure(
        val message: String,
    ) : MovePreviewResult
}

/**
 * The move of folder [folderId]'s workout [sourceWorkoutId] to [destination] for [athleteId], with its [check];
 * [snapshotFingerprint] stands for every input the check read, every event field the move overwrites and the check
 * itself, so Save writes only while all of them are unchanged (move SPEC AC 88). Save never writes from [check]: it
 * checks the move again under the lock and writes that check, once it equals this one. [lapsing] are the moved sessions'
 * accepted deviations that apply now, which lapse on their new dates (AC 126).
 */
data class MovePreview(
    val folderId: Long,
    val athleteId: String,
    val sourceWorkoutId: Long,
    val destination: LocalDate,
    val check: MoveCheckResult,
    val snapshotFingerprint: String,
    val lapsing: List<AcceptedDeviation> = emptyList(),
)

sealed interface MoveSaveResult {
    /** Written, and read back as written. */
    data class Success(
        val report: VerificationReport,
    ) : MoveSaveResult

    /** Written, but the read-back failed a check; nothing was written after it. */
    data class VerificationFailed(
        val report: VerificationReport,
    ) : MoveSaveResult

    /** [failedCall] failed; [message] says what was written, restored or left disagreeing. */
    data class Failure(
        val failedCall: String,
        val message: String,
    ) : MoveSaveResult

    /** An input changed since the preview: nothing was written, and [refreshedPreview] is the move checked again. */
    data class Stale(
        val refreshedPreview: MovePreview,
    ) : MoveSaveResult

    /** The move may not be written, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : MoveSaveResult

    /** Another write for the athlete was in flight; nothing was sent (AC 87). */
    data object Busy : MoveSaveResult
}

/**
 * Moves a plan workout to another day, or swaps it with the one there, in place (move SPEC C1, REQUEST decision 2): the
 * owner's folder workout and, for the applied plan, the athlete's existing calendar event, never re-applying the plan or
 * creating or removing an event. The only caller of `IntervalsClient.updateEvent`.
 */
class MoveService(
    private val session: AthleteSession,
) {
    /** Whether [athleteId] may move folder [folderId]'s workout [workoutId] (AC 1–10). */
    suspend fun entryStatus(
        folderId: Long,
        workoutId: Long,
        athleteId: String = session.selectedAthleteId.value,
    ): MoveEntryStatus =
        try {
            val read = read(folderId, athleteId)
            val workout = read?.plan?.workouts?.firstOrNull { it.workout.id == workoutId }
            val today = read?.today
            when {
                read == null || workout == null -> MoveEntryStatus.Failure(NOT_FOUND)
                read.refusal != null || today == null -> MoveEntryStatus.Disabled(read.refusal ?: MoveCheck.NO_TIME_ZONE)
                workout.date < today -> MoveEntryStatus.Disabled(MoveCheck.PAST)
                workout.kind == WorkoutKind.RACE -> MoveEntryStatus.Disabled(MoveCheck.RACE_FIXED)
                workout.date == today && ranToday(today, athleteId) -> MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY)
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
            val read = read(folderId, athleteId)
            when {
                read == null -> MovePreviewResult.Failure(NOT_FOUND)
                read.refusal != null -> MovePreviewResult.Disabled(read.refusal)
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
        val read = read(preview.folderId, athleteId) ?: return MoveSaveResult.NotWritable(NOT_FOUND)
        read.refusal?.let { return MoveSaveResult.NotWritable(it) }
        val fresh = checked(read, preview.sourceWorkoutId, preview.destination, athleteId)
        if (fresh.preview != preview) return MoveSaveResult.Stale(fresh.preview)
        val check = fresh.preview.check
        check.hardBlocks.firstOrNull()?.let { return MoveSaveResult.NotWritable(it) }
        if (check.violations.isNotEmpty() && (!accepted || reason.isBlank())) return MoveSaveResult.NotWritable(DEVIATION_NEEDED)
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
        if (events.values.any { it == null }) return MoveSaveResult.NotWritable(NO_EVENT)
        // A swap writes each session's text into the other slot; a slot without one would keep its own.
        if (swap &&
            (changes.any { workouts.getValue(it.workoutId).description == null } || events.values.any { it?.description == null })
        ) {
            return MoveSaveResult.NotWritable(NO_DESCRIPTION)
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
        withContext(NonCancellable) { recordMove(read.folder.id, changes, check.violations, reason) }
            ?.let { return MoveSaveResult.Failure(PREFERENCES_CALL, it) }
        val recorded = movedRecord(checkNotNull(read.record), changes, check.violations, reason)
        return readBack(read, athleteId, moves, events.mapValues { eventOf(it.key) }, swap, recorded, fresh.events)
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
            session.services.prefsIo("write") { store ->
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
                    DtoMapping.acceptedDeviationRecord(AcceptedDeviation(id, dates.getValue(id), v.label, v.weekMonday, stored, v.targets))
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

    /** [block]'s value, or null when its GET failed. */
    private suspend fun <T> runCatchingApi(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: IntervalsApiException) {
            null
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
        session.services.logger("Move save stopped: ${failure.message}")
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
                workouts to if (read.applied) session.client.getEvents(athleteId, dates.min(), dates.max()) else emptyList()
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
        val base =
            VerificationInput(
                folder = read.folder,
                workouts = workoutsBack,
                expectedWorkoutCount = read.workouts.count { it.id !in recorded.deletedWorkouts },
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
                deletedWorkoutIds = recorded.deletedWorkouts.keys,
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
                    beforeEvents = before.filter { it.date in dates.min()..dates.max() }.takeIf { read.applied },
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
            session.services.prefsIo("write") { store ->
                store.update { p ->
                    val record = p.plans[key] ?: return@update p
                    p.copy(plans = p.plans + (key to record.copy(movedEvents = record.movedEvents + moved)))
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
        val toDay: Int = ChronoUnit.DAYS.between(folderStart, change.to).toInt()
    }

    /** One PUT of the sequence: how it is [send]t, restored, and read back to tell whether it [landed]. */
    private class Write(
        val call: String,
        val label: String,
        val before: String,
        val after: String,
        val send: suspend () -> Unit,
        val restore: suspend () -> Unit,
        val landed: suspend () -> Boolean,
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
                session.client.getWorkouts(ownerId, folderId).firstOrNull { it.id == slot.id }?.let {
                    it.day == (body.day ?: it.day) && it.name == body.name && it.description == body.description
                } == true
            },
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
        val shift = ChronoUnit.DAYS.between(move.change.from, move.change.to)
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
                session.client.getEvents(athleteId, dates.min(), dates.max()).firstOrNull { it.id == event.id }?.let {
                    if (swap) it.name == body.name && it.description == body.description else it.startDateLocal == body.startDateLocal
                } == true
            },
        )
    }

    /** [local], a `YYYY-MM-DDThh:mm:ss` date-time, [days] later at the same time of day. */
    private fun shifted(
        local: String,
        days: Long,
    ): String = LocalDate.parse(local.take(DATE_LENGTH)).plusDays(days).toString() + local.drop(DATE_LENGTH)

    /** Whether [athleteId] has a run dated [today], their own today, after which today's workout stays (REQUEST 14). */
    private suspend fun ranToday(
        today: LocalDate,
        athleteId: String,
    ): Boolean = session.firstChangeableDay(today, athleteId) != today

    /**
     * What a move of folder [folderId] reads for [athleteId]: the folder, its workouts classified as the analysis reads
     * them, its record, the athlete's settings, whether it is their applied plan, their own today (null without a valid
     * time zone), and why its workouts may not be moved, if so (AC 6–8, 10). Null when the folder is not listed.
     */
    private suspend fun read(
        folderId: Long,
        athleteId: String,
    ): PlanRead? {
        val planDto = session.trainingPlan(athleteId)
        val folder = session.ownerFolders().firstOrNull { it.id == folderId } ?: return null
        val workouts = session.folderWorkouts(folderId)
        val prefs = session.services.prefsIo("read") { it.load() }
        // A record kept for another account's folder of the same id is no record of this one.
        val record = prefs.plans[folderId.toString()]?.takeIf { it.ownerId == session.ownerId }
        val applied = planDto.trainingPlanId == folderId
        val today = session.athleteToday(planDto)
        val name = { id: String -> prefs.athleteNames[id] ?: id }
        val sharedWith = session.athleteIds.filter { it != athleteId }.firstOrNull { session.trainingPlan(it).trainingPlanId == folderId }
        val refusal =
            when {
                record == null -> NO_RECORD
                today == null -> MoveCheck.NO_TIME_ZONE
                sharedWith != null -> "This plan is also applied to ${name(sharedWith)}; moving it would leave their calendar out of step."
                !applied && record.athleteId != athleteId ->
                    "This plan belongs to ${name(record.athleteId)}; select ${name(record.athleteId)} to move its workouts."
                else -> null
            }
        val plan = AnalysisService.classify(folder, workouts, record)
        val appliedStart = planDto.trainingPlanStartDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return PlanRead(
            folder,
            workouts,
            plan,
            record,
            prefs.settings(athleteId),
            applied,
            AppliedPlanRef(planDto.trainingPlanId, appliedStart),
            today,
            refusal,
        )
    }

    private class PlanRead(
        val folder: FolderSnapshot,
        val workouts: List<PlanWorkout>,
        val plan: AnalysedPlan,
        val record: PlanRecord?,
        val settings: AthleteSettings,
        val applied: Boolean,
        val appliedPlan: AppliedPlanRef,
        val today: LocalDate?,
        val refusal: String?,
    )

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
        val sourceDate = plan.workouts.firstOrNull { it.workout.id == sourceWorkoutId }?.date ?: destination
        val dates = setOf(sourceDate, destination)
        // As far back as the analysis reads, so an external plan's history basis sees the same spans (AC 64).
        val first = minOf(today.minusDays(ANALYSIS_EVENTS_BACK_DAYS), sourceDate, destination)
        val raw = session.client.getEvents(athleteId, first.minusDays(EventSpans.READ_LOOKBACK_DAYS), maxOf(sourceDate, destination))
        val events = raw.map(DtoMapping::event)
        // Only the moved sessions' dates are judged for availability, and only the destination for a race.
        val spans = (EventSpans.spans(events) + DtoMapping.awaySpans(read.settings.awayPeriods)).filter { s -> dates.any(s::covers) }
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
                completedRunToday = today in dates && ranToday(today, athleteId),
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
                        historyBasis(session.basisActivities(athleteId, today), today, unit, read.settings, events)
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

        /** Why a move stopped part-way: the athlete it was for is no longer the selected one. */
        const val SWITCHED = "another athlete was selected during the save."
    }
}
