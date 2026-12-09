package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.DeletedWorkoutRecord
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * Durable browser recovery for a move or swap. The intent reserves the plan slots' library workouts and the plan
 * record, the only preferences a move writes, before the first read, then every event it writes, by its plan link,
 * before the first PUT.
 */
internal class BrowserMoveRecovery(
    private val journal: BrowserWriteJournal,
) : MoveRecovery {
    override suspend fun pending(athleteId: String?): List<PendingMove> =
        calendarEditChecked {
            require(athleteId == null || athleteId.isNotBlank())
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { athleteId == null || it.athleteId == athleteId }
        }

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        sourceWorkoutId: Long,
        destination: LocalDate,
        slots: List<Long>,
    ): PendingMove? =
        calendarEditChecked {
            val pending = PendingMove(Uuid.random().toString(), athleteId, ownerId, folderId, sourceWorkoutId, destination, slots)
            pending.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun expand(
        pending: PendingMove,
        next: PendingMove,
    ): PendingMove? =
        calendarEditChecked {
            require(!pending.sending && next.sending)
            require(
                next.copy(swap = false, workoutPuts = emptyList(), eventPuts = emptyList(), recordBefore = null, recordAfter = null) ==
                    pending,
            )
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingMove): Boolean =
        calendarEditChecked {
            val stored = journal.pending().filter { it.id == pending.id }
            require(stored.size <= 1) { "The saved move intent is duplicated" }
            if (stored.isEmpty() || decode(stored.single()) != pending) return@calendarEditChecked false
            val intent = upgrade(pending) ?: return@calendarEditChecked false
            journal.finishRetried(intent)
        }

    override suspend fun <T> withPending(
        pending: PendingMove,
        block: suspend () -> T,
    ): T =
        calendarEditChecked {
            withContext(
                BrowserPendingWriteContext(
                    upgrade(pending) ?: throw BrowserPendingWriteException(),
                ),
            ) { block() }
        }

    private fun decode(intent: BrowserScopedWriteIntent): PendingMove {
        val pending = Json.decodeFromString(PendingMove.serializer(), intent.details)
        require(intent == record(pending) || intent == legacyRecord(pending)) { "The saved move intent is invalid" }
        return pending
    }

    private fun legacyRecord(pending: PendingMove): BrowserScopedWriteIntent =
        record(pending).let { current ->
            current.copy(resources = current.resources.drop(2))
        }

    private suspend fun upgrade(pending: PendingMove): BrowserScopedWriteIntent? =
        journal.upgradeLegacyIntent(record(pending), legacyRecord(pending))

    private fun record(pending: PendingMove): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        require(pending.slots.isNotEmpty() && pending.slots.distinct() == pending.slots)
        require(pending.workoutPuts.all { it.workoutId in pending.slots } && pending.eventPuts.all { it.slotId in pending.slots })
        require(pending.sending == (pending.recordBefore != null) && pending.sending == (pending.recordAfter != null))
        val resources =
            listOf(
                WriteReservations.libraryFolder(pending.ownerId, pending.folderId),
                WriteReservations.plan(pending.ownerId, pending.folderId),
            ) +
                pending.slots.map { WriteReservations.libraryWorkout(pending.ownerId, pending.folderId, it) } +
                BrowserPreferenceResources.plan(pending.folderId.toString()) +
                pending.eventPuts.map {
                    WriteReservations.linkedCalendarEvent(pending.athleteId, it.eventId, pending.ownerId, pending.folderId, it.slotId)
                }
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources.distinct(),
            details = Json.encodeToString(PendingMove.serializer(), pending),
        )
    }

    private companion object {
        const val OPERATION = "workout-move"
    }
}

/** Durable browser recovery for a workout deletion, reserving the workout, its event and the plan record it writes. */
internal class BrowserWorkoutDeleteRecovery(
    private val journal: BrowserWriteJournal,
) : WorkoutDeleteRecovery {
    override suspend fun pending(athleteId: String?): List<PendingWorkoutDelete> =
        calendarEditChecked {
            require(athleteId == null || athleteId.isNotBlank())
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { athleteId == null || it.athleteId == athleteId }
        }

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        eventId: Long?,
    ): PendingWorkoutDelete? =
        calendarEditChecked {
            val pending = PendingWorkoutDelete(Uuid.random().toString(), athleteId, ownerId, folderId, workoutId, eventId)
            pending.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun advance(
        pending: PendingWorkoutDelete,
        phase: String,
        deletion: DeletedWorkoutRecord?,
    ): PendingWorkoutDelete? =
        calendarEditChecked {
            require(phase != WorkoutDeletePhase.CHECKING && phase != pending.phase)
            val next = pending.copy(phase = phase, deletion = deletion)
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingWorkoutDelete): Boolean = calendarEditChecked { journal.finishRetried(record(pending)) }

    override suspend fun <T> withPending(
        pending: PendingWorkoutDelete,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingWorkoutDelete {
        val pending = Json.decodeFromString(PendingWorkoutDelete.serializer(), intent.details)
        require(intent == record(pending)) { "The saved deletion intent is invalid" }
        return pending
    }

    private fun record(pending: PendingWorkoutDelete): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        require(pending.phase in WorkoutDeletePhase.ALL)
        val deletion = pending.deletion
        require(deletion == null || (deletion.athleteId == pending.athleteId && (pending.eventId ?: deletion.eventId) == deletion.eventId))
        val resources =
            listOfNotNull(
                WriteReservations.libraryWorkout(pending.ownerId, pending.folderId, pending.workoutId),
                pending.eventId?.let {
                    WriteReservations.linkedCalendarEvent(pending.athleteId, it, pending.ownerId, pending.folderId, pending.workoutId)
                },
                BrowserPreferenceResources.plan(pending.folderId.toString()),
            )
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources,
            details = Json.encodeToString(PendingWorkoutDelete.serializer(), pending),
        )
    }

    private companion object {
        const val OPERATION = "workout-delete"
    }
}

private suspend fun <T> calendarEditChecked(block: suspend () -> T): T =
    try {
        block()
    } catch (e: BrowserStorageException) {
        throw CalendarEditRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
    } catch (e: BrowserPendingWriteException) {
        throw CalendarEditRecoveryException("An earlier browser write must be reconciled first.", e)
    } catch (e: IllegalArgumentException) {
        throw CalendarEditRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
    }

/**
 * The journal's steps compare the whole record's revision, which an unrelated scoped preference save also moves on. A
 * step refused that way is tried again for as long as its own intents are as it expects: each such refusal means another
 * write was stored meanwhile, so a fixed number of tries would let a run of unrelated saves fail a step that nothing
 * stood in the way of. One refused for its own state is not tried again.
 */
private suspend fun retried(
    step: suspend () -> Boolean,
    unchanged: suspend () -> Boolean,
): Boolean {
    while (true) {
        if (step()) return true
        if (!unchanged()) return false
    }
}

internal suspend fun BrowserWriteJournal.upgradeLegacyIntent(
    current: BrowserScopedWriteIntent,
    legacy: BrowserScopedWriteIntent,
): BrowserScopedWriteIntent? {
    require(current.id == legacy.id && current.operation == legacy.operation)
    val matching = pending().filter { it.id == current.id }
    if (matching.isEmpty()) return null
    require(matching.size == 1) { "The saved browser write intent is duplicated" }
    val stored = matching.single()
    if (stored == current) return current
    require(stored == legacy) { "The saved browser write intent is invalid" }
    return current.takeIf { expandRetried(stored, current) }
}

private fun BrowserScopedWriteIntent.overlaps(other: BrowserScopedWriteIntent): Boolean =
    resources.any { mine -> other.resources.any { WriteReservations.conflicts(mine, it) } }

internal suspend fun BrowserWriteJournal.beginRetried(intent: BrowserScopedWriteIntent): Boolean =
    retried({ begin(intent) }) { pending().none { it.id == intent.id || it.overlaps(intent) } }

internal suspend fun BrowserWriteJournal.finishRetried(intent: BrowserScopedWriteIntent): Boolean =
    retried({ finish(intent) }) { intent in pending() }

internal suspend fun BrowserWriteJournal.expandRetried(
    previous: BrowserScopedWriteIntent,
    next: BrowserScopedWriteIntent,
): Boolean =
    retried({ expand(previous, next) }) {
        val pending = pending()
        previous in pending && next !in pending && pending.none { it != previous && it.overlaps(next) }
    }
