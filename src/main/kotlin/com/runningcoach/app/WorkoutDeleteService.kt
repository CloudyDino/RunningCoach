package com.runningcoach.app

import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DeleteCheck
import com.runningcoach.domain.DeleteCheckInput
import com.runningcoach.domain.DeleteCheckResult
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.sha256Hex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** A checked deletion, ready to show; or why the workout may not be deleted; or what could not be read. */
sealed interface DeletePreviewResult {
    data class Ready(
        val preview: DeletePreview,
    ) : DeletePreviewResult

    data class Disabled(
        val reason: String,
    ) : DeletePreviewResult

    data class Failure(
        val message: String,
    ) : DeletePreviewResult
}

/**
 * The deletion of folder [folderId]'s workout [workoutId], titled [title] and dated [date], for [athleteId] as selected
 * at selection epoch [selection], with its calendar event [eventId] (null when none was found on its date) and its
 * [check]. [snapshotFingerprint] stands for everything the check read, the event's every field and the athlete and
 * epoch it was shown for (availability SPEC-4), so the deletion is sent only while all of them read the same again.
 */
data class DeletePreview(
    val folderId: Long,
    val athleteId: String,
    val selection: Long,
    val workoutId: Long,
    val title: String,
    val date: LocalDate,
    val eventId: Long?,
    val check: DeleteCheckResult,
    val snapshotFingerprint: String,
)

sealed interface DeleteResult {
    /** Both removed, and read back gone. */
    data class Success(
        val report: VerificationReport,
    ) : DeleteResult

    /** Both removals answered, but the read-back found one still there. */
    data class VerificationFailed(
        val report: VerificationReport,
    ) : DeleteResult

    /** The calendar event is gone and the deletion recorded, but the folder still holds the workout; it may be retried. */
    data class FolderFailed(
        val message: String,
    ) : DeleteResult

    /** [message] says what failed and what, if anything, was removed. */
    data class Failure(
        val message: String,
    ) : DeleteResult

    /** An input changed since the check: nothing was sent, and [refreshedPreview] is the deletion checked again. */
    data class Stale(
        val refreshedPreview: DeletePreview,
    ) : DeleteResult

    /** The deletion may not be sent, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : DeleteResult

    /** Another write for the athlete was in flight; nothing was sent. */
    data object Busy : DeleteResult
}

/**
 * Deletes a planned workout of the athlete's applied plan, today or later (availability SPEC F2): the athlete's
 * calendar event, then the owner's folder workout, each by id with no query, after a move-style check and a
 * confirmation bound to what it showed. The only caller of `IntervalsClient.deleteWorkout`, and its one call of
 * `IntervalsClient.deleteEvent` is the only one outside a plan replace.
 */
class WorkoutDeleteService(
    private val session: AthleteSession,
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
                workout.date == today && session.ranToday(today, athleteId) -> MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY)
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
            try {
                confirmExclusive(preview, athleteId)
            } catch (e: IntervalsApiException) {
                DeleteResult.Failure("${e.message} $NOTHING_REMOVED")
            } catch (e: PreferencesException) {
                DeleteResult.Failure("${e.message} $NOTHING_REMOVED")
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
    ): DeleteResult {
        val read = session.readPlan(preview.folderId, athleteId) ?: return DeleteResult.NotWritable(NOT_FOUND)
        read.refusal?.let { return DeleteResult.NotWritable(it) }
        val fresh = checked(read, preview.workoutId, session.selectionEpoch) ?: return DeleteResult.NotWritable(NOT_FOUND)
        fresh.preview.check.hardBlocks
            .firstOrNull()
            ?.let { return DeleteResult.NotWritable(it) }
        val event = fresh.event ?: return DeleteResult.NotWritable(NO_EVENT)
        if (fresh.preview != preview) return DeleteResult.Stale(fresh.preview)
        val folderId = read.folder.id
        val workoutId = preview.workoutId
        // Stored before the first removal, so one that lands without the app learning it is found on the next load (SPEC-5).
        record(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts + (workoutId to deletion(preview, event, DeletionState.PENDING))) }
        // Once the event is removed it cannot be put back, so the sequence then finishes, even once cancelled (D17).
        return withContext(NonCancellable) { remove(read, fresh.preview, event, athleteId) }
    }

    /**
     * The removals of [preview]'s deletion of the [event]: the event, unless another athlete was selected since the check;
     * then, once it is gone, the deletion recorded with the check's findings, the folder workout and the read-back.
     */
    private suspend fun remove(
        read: PlanRead,
        preview: DeletePreview,
        event: EventDto,
        athleteId: String,
    ): DeleteResult {
        val folderId = read.folder.id
        val workoutId = preview.workoutId
        val dropPending =
            suspend {
                recordQuietly(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
            }
        if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != preview.selection) {
            dropPending()
            return DeleteResult.NotWritable(OTHER_ATHLETE)
        }
        try {
            session.client.deleteEvent(athleteId, event.id)
        } catch (e: IntervalsApiException) {
            // A removal that failed may have landed on an earlier attempt; read once, it goes on only when the event is gone.
            val there = runCatchingApi { eventOnDate(athleteId, preview.date, event.id) }
            if (there != false) {
                // Unread, the pending deletion stays, so the next load finds out whether it landed (SPEC-5).
                if (there == true) dropPending()
                return DeleteResult.Failure("$COULD_NOT_REMOVE${e.message}")
            }
        }
        recordQuietly(folderId) { removed(it, preview, read, event) }
        return removeFromFolder(folderId, workoutId, athleteId, preview.date, event.id)
    }

    /**
     * Removes the owner's folder [folderId]'s workout [workoutId], whose deletion is recorded and whose event [eventId]
     * on [date] is gone, then reads both back ([verified]). A failed removal whose workout a GET still finds, or cannot
     * read, is [DeleteResult.FolderFailed].
     */
    private suspend fun removeFromFolder(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
        date: LocalDate,
        eventId: Long,
    ): DeleteResult {
        try {
            session.client.deleteWorkout(session.ownerId, workoutId)
        } catch (e: IntervalsApiException) {
            if (runCatchingApi { inFolder(folderId, workoutId) } != false) return DeleteResult.FolderFailed("$NOT_FROM_FOLDER${e.message}")
        }
        return verified(folderId, workoutId, athleteId, date, eventId)
    }

    /**
     * The GET-only read-back (AC 104): `delete-event` passes with no event [eventId] on [date] for [athleteId], and
     * `delete-workout` with no workout [workoutId] in folder [folderId]; once both pass the deletion is complete.
     */
    private suspend fun verified(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
        date: LocalDate,
        eventId: Long,
    ): DeleteResult {
        val report =
            try {
                VerificationReport(
                    listOf(
                        gone(CheckNames.EVENT_REMOVED, !eventOnDate(athleteId, date, eventId), "event $eventId on $date"),
                        gone(CheckNames.WORKOUT_REMOVED, !inFolder(folderId, workoutId), "workout $workoutId in folder $folderId"),
                    ),
                )
            } catch (e: IntervalsApiException) {
                return DeleteResult.Failure("$NOT_CHECKED${e.message}")
            }
        if (!report.passed) return DeleteResult.VerificationFailed(report)
        recordQuietly(folderId) { it.withState(workoutId, DeletionState.COMPLETE) }
        return DeleteResult.Success(report)
    }

    private fun gone(
        name: String,
        passed: Boolean,
        what: String,
    ) = CheckResult(name, if (passed) CheckStatus.PASS else CheckStatus.FAIL, if (passed) "$what gone" else "$what still there")

    /**
     * Removes again the folder workout [workoutId] of [athleteId]'s applied plan [folderId], whose calendar event is gone
     * (SPEC-5), under their write lock; it fails closed on any read failing first, and sends nothing for a workout the
     * folder no longer holds, only reading it back.
     */
    suspend fun retry(
        folderId: Long,
        workoutId: Long,
        athleteId: String = session.selectedAthleteId.value,
    ): DeleteResult =
        session.writes.runOrBusy(athleteId, DeleteResult.Busy) {
            try {
                val read = session.readPlan(folderId, athleteId) ?: return@runOrBusy DeleteResult.NotWritable(NOT_FOUND)
                read.refusal?.let { return@runOrBusy DeleteResult.NotWritable(it) }
                val deletion =
                    read.record
                        ?.deletedWorkouts
                        ?.get(workoutId)
                        ?.takeIf { it.state == DeletionState.EVENT_REMOVED && it.athleteId == athleteId }
                        ?: return@runOrBusy DeleteResult.NotWritable(NOT_FOUND)
                val date = LocalDate.parse(deletion.date)
                withContext(NonCancellable) {
                    if (read.workouts.any { it.id == workoutId }) {
                        removeFromFolder(folderId, workoutId, athleteId, date, deletion.eventId)
                    } else {
                        verified(folderId, workoutId, athleteId, date, deletion.eventId)
                    }
                }
            } catch (e: IntervalsApiException) {
                DeleteResult.Failure("${e.message} $NOTHING_REMOVED")
            } catch (e: PreferencesException) {
                DeleteResult.Failure("${e.message} $NOTHING_REMOVED")
            }
        }

    /**
     * Settles [athleteId]'s unfinished deletions in every plan record, under their write lock, from GET reads only
     * (SPEC-5): a pending one whose event is still on its date never happened and is dropped, one whose event is gone is
     * recorded as removed from the calendar; one whose folder workout is gone too is complete. One whose read fails is
     * left as it is. Nothing is done while another write runs, nor when none is unfinished or the preferences cannot be
     * read.
     */
    suspend fun reconcile(athleteId: String = session.selectedAthleteId.value) {
        val prefs =
            try {
                session.services.prefsIo("read") { it.load() }
            } catch (e: PreferencesException) {
                session.services.logger("Workout deletions not settled: ${e.message}")
                return
            }
        val unfinished =
            prefs.plans.values
                .filter { it.ownerId == session.ownerId }
                .flatMap { r -> r.deletedWorkouts.map { (id, d) -> Triple(r.folderId, id, d) } }
                .filter { (_, _, d) -> d.athleteId == athleteId && d.state != DeletionState.COMPLETE }
        if (unfinished.isEmpty()) return
        session.writes.runOrBusy(athleteId, Unit) {
            for ((folderId, workoutId, deletion) in unfinished) {
                val date = LocalDate.parse(deletion.date)
                var state = deletion.state
                if (state == DeletionState.PENDING) {
                    when (runCatchingApi { eventOnDate(athleteId, date, deletion.eventId) }) {
                        true -> recordQuietly(folderId) { it.copy(deletedWorkouts = it.deletedWorkouts - workoutId) }
                        false -> state = DeletionState.EVENT_REMOVED
                        null -> Unit
                    }
                }
                if (state == DeletionState.EVENT_REMOVED && runCatchingApi { inFolder(folderId, workoutId) } == false) {
                    state = DeletionState.COMPLETE
                }
                if (state != deletion.state) recordQuietly(folderId) { it.withState(workoutId, state) }
            }
        }
    }

    /** Whether [athleteId]'s events on [date] hold [eventId]. */
    private suspend fun eventOnDate(
        athleteId: String,
        date: LocalDate,
        eventId: Long,
    ): Boolean = session.client.getEvents(athleteId, date, date).any { it.id == eventId }

    /** Whether the owner's folder [folderId] holds workout [workoutId]. */
    private suspend fun inFolder(
        folderId: Long,
        workoutId: Long,
    ): Boolean = session.folderWorkouts(folderId).any { it.id == workoutId }

    /** [block]'s value, or null when its GET failed. */
    private suspend fun <T> runCatchingApi(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: IntervalsApiException) {
            null
        }

    /** Stores [transform] of folder [folderId]'s record, when there is one. */
    private suspend fun record(
        folderId: Long,
        transform: (PlanRecord) -> PlanRecord,
    ) {
        val key = folderId.toString()
        session.services.prefsIo("write") { store ->
            store.update { p ->
                val record = p.plans[key] ?: return@update p
                p.copy(plans = p.plans + (key to transform(record)))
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
            session.services.logger("Workout deletion not recorded in plan $folderId: ${e.message}")
        }
    }

    /** [preview]'s deletion of [event], as the plan record stores it in [state]. */
    private fun deletion(
        preview: DeletePreview,
        event: EventDto,
        state: String,
    ) = DeletedWorkoutRecord(preview.date.toString(), preview.athleteId, event.id, state)

    /** This record with workout [workoutId]'s deletion in [state]. */
    private fun PlanRecord.withState(
        workoutId: Long,
        state: String,
    ): PlanRecord =
        deletedWorkouts[workoutId]?.let { copy(deletedWorkouts = deletedWorkouts + (workoutId to it.copy(state = state))) } ?: this

    /**
     * [record] once [preview]'s [event] is removed (AC 106–110): the deletion removed from the calendar; the workout's
     * moved entry and the event's moved-event entry gone, and the deviations involving the workout; each finding the
     * check listed accepted for the workout it is stored for, on its date in [read], with the reason
     * [PlanDeviations.DELETION_REASON], replacing one stored for the same slot, date and label.
     */
    private fun removed(
        record: PlanRecord,
        preview: DeletePreview,
        read: PlanRead,
        event: EventDto,
    ): PlanRecord {
        val workoutId = preview.workoutId
        val dates = read.plan.workouts.associate { it.workout.id to it.date }
        val accepted =
            preview.check.violations.flatMap { v ->
                v.workoutIds.mapNotNull { id ->
                    dates[id]?.let { date ->
                        DtoMapping.acceptedDeviationRecord(
                            AcceptedDeviation(id, date, v.label, v.weekMonday, PlanDeviations.DELETION_REASON, v.targets),
                        )
                    }
                }
            }
        val kept =
            record.acceptedDeviations
                .filterNot { d -> d.workoutId == workoutId || workoutId in d.targets }
                .filterNot { d -> accepted.any { it.workoutId == d.workoutId && it.date == d.date && it.label == d.label } }
        return record.copy(
            deletedWorkouts = record.deletedWorkouts + (workoutId to deletion(preview, event, DeletionState.EVENT_REMOVED)),
            movedWorkouts = record.movedWorkouts - workoutId,
            movedEvents = record.movedEvents - event.id,
            acceptedDeviations = kept + accepted,
        )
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
        // As far back as the analysis reads, so an external plan's history basis sees the same spans as a move's.
        val first = minOf(today.minusDays(ANALYSIS_EVENTS_BACK_DAYS), date)
        val raw = session.client.getEvents(athleteId, first.minusDays(EventSpans.READ_LOOKBACK_DAYS), maxOf(date, today))
        val events = raw.map(DtoMapping::event)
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
                        historyBasis(session.basisActivities(athleteId, today), today, unit, read.settings, events)
                    } else {
                        record.basis?.let(DtoMapping::progressionBasis) ?: ProgressionBasis()
                    },
            )
        val check = DeleteCheck.check(input)
        val fingerprint = sha256Hex(listOf(input, record, read.applied, event, athleteId, selection, check).joinToString("\n"))
        val preview =
            DeletePreview(read.folder.id, athleteId, selection, workoutId, workout.workout.name, date, event?.id, check, fingerprint)
        return Checked(preview, event)
    }

    companion object {
        const val NO_RECORD = "Choose this plan's method to delete its workouts."
        const val NO_TIME_ZONE = "Set your time zone in intervals.icu to delete workouts."
        const val NOT_APPLIED = "Only the applied plan's workouts can be deleted."
        const val NOT_FOUND = "This workout is no longer in the plan; refresh the calendar."
        const val OTHER_ATHLETE = "This was opened for another athlete; open it again."
        const val NO_EVENT = "This workout's calendar event wasn't found on its date; check it in intervals.icu."
        const val COULD_NOT_REMOVE = "Couldn't delete the workout: "
        const val NOT_FROM_FOLDER = "Removed from the calendar, but not from the plan folder: "
        const val NOT_CHECKED = "Deleted, but it couldn't be read back: "
        const val NOTHING_REMOVED = "Nothing was deleted."
    }
}
