package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/** Durable reservations and progress for browser week and calendar-workout Accepts. */
internal class BrowserAcceptBatchRecovery(
    private val journal: BrowserWriteJournal,
) : AcceptBatchRecovery {
    override suspend fun pending(athleteId: String?): List<PendingAcceptBatch> =
        checked {
            require(athleteId == null || athleteId.isNotBlank())
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { athleteId == null || it.athleteId == athleteId }
        }

    override suspend fun begin(pending: PendingAcceptBatch): PendingAcceptBatch? =
        checked {
            require(pending.id.isBlank())
            val started = pending.copy(id = Uuid.random().toString())
            started.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun expand(
        pending: PendingAcceptBatch,
        next: PendingAcceptBatch,
    ): PendingAcceptBatch? =
        checked {
            require(pending.writes.isEmpty() && next.writes.isNotEmpty())
            require(
                next.copy(
                    id = pending.id,
                    writes = emptyList(),
                    completedWrites = pending.completedWrites,
                    inFlightWrite = pending.inFlightWrite,
                    eventIds = pending.eventIds,
                ) == pending,
            )
            require(next.eventIds.containsAll(pending.eventIds))
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun advance(
        pending: PendingAcceptBatch,
        next: PendingAcceptBatch,
    ): PendingAcceptBatch? =
        checked {
            require(
                next.copy(
                    completedWrites = pending.completedWrites,
                    inFlightWrite = pending.inFlightWrite,
                ) == pending,
            )
            val begins =
                pending.inFlightWrite == null &&
                    next.inFlightWrite == pending.completedWrites &&
                    next.completedWrites == pending.completedWrites
            val completes =
                pending.inFlightWrite == pending.completedWrites &&
                    next.inFlightWrite == null &&
                    next.completedWrites == pending.completedWrites + 1
            require(begins || completes)
            require(next.completedWrites in 0..next.writes.size)
            require(next.inFlightWrite == null || next.inFlightWrite in next.writes.indices)
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingAcceptBatch): Boolean = checked { journal.finishRetried(record(pending)) }

    override suspend fun <T> withPending(
        pending: PendingAcceptBatch,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingAcceptBatch {
        val pending = Json.decodeFromString(PendingAcceptBatch.serializer(), intent.details)
        require(intent == record(pending)) { "The saved Accept batch is invalid" }
        return pending
    }

    private fun record(pending: PendingAcceptBatch): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        require(pending.dates.isNotEmpty() && pending.dates.distinct() == pending.dates)
        require(pending.workoutIds.distinct() == pending.workoutIds && pending.workoutIds.all { it > 0 })
        require(pending.eventIds.distinct() == pending.eventIds && pending.eventIds.all { it > 0 })
        require(pending.folderId == null || pending.folderId > 0)
        require(pending.planResourceFolderId == null || pending.planResourceFolderId > 0)
        require(pending.workoutIds.isEmpty() || pending.folderId != null)
        require(
            pending.writes
                .map { it.target to it.id }
                .distinct()
                .size == pending.writes.size,
        )
        require(
            pending.writes.all { write ->
                write.id > 0 &&
                    when (write.target) {
                        PendingAcceptTarget.WORKOUT ->
                            write.workoutBefore != null &&
                                write.workoutAfter != null &&
                                write.eventBefore == null &&
                                write.eventAfter == null &&
                                write.id in pending.workoutIds
                        PendingAcceptTarget.EVENT ->
                            write.eventBefore != null &&
                                write.eventAfter != null &&
                                write.workoutBefore == null &&
                                write.workoutAfter == null &&
                                write.id in pending.eventIds
                    }
            },
        )
        require(pending.writes.mapNotNull { it.id.takeIf { _ -> it.target == PendingAcceptTarget.EVENT } }.all { it in pending.eventIds })
        require(pending.completedWrites in 0..pending.writes.size)
        require(pending.inFlightWrite == null || pending.inFlightWrite == pending.completedWrites)
        val first = pending.dates.minOrNull() ?: error("Accept dates are required")
        val last = pending.dates.maxOrNull() ?: error("Accept dates are required")
        val resources =
            buildList {
                pending.folderId?.let { folder ->
                    add(WriteReservations.libraryFolder(pending.ownerId, folder))
                    add(WriteReservations.plan(pending.ownerId, folder))
                    pending.workoutIds.forEach { add(WriteReservations.libraryWorkout(pending.ownerId, folder, it)) }
                }
                pending.planResourceFolderId?.let { folder ->
                    add(WriteReservations.plan(pending.ownerId, folder))
                    add(BrowserPreferenceResources.plan(folder.toString()))
                }
                add(BrowserPreferenceResources.athlete(pending.athleteId))
                add(analysisAvailabilityReservation(pending.athleteId, pending.analysedToday))
                add(WriteReservations.availabilitySpan(pending.athleteId, first, last))
                pending.eventIds.forEach { eventId ->
                    add(WriteReservations.calendarEvent(pending.athleteId, eventId))
                    val linked =
                        pending.writes.firstOrNull {
                            it.target == PendingAcceptTarget.EVENT && it.id == eventId
                        }
                    val folderId = linked?.eventAfter?.planFolderId ?: linked?.eventBefore?.planFolderId
                    val workoutId = linked?.eventAfter?.planWorkoutId ?: linked?.eventBefore?.planWorkoutId
                    if (folderId != null && workoutId != null) {
                        add(WriteReservations.linkedCalendarEvent(pending.athleteId, eventId, pending.ownerId, folderId, workoutId))
                    } else {
                        add(WriteReservations.calendarEvent(pending.athleteId, eventId))
                    }
                }
            }
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources.distinct(),
            details = Json.encodeToString(PendingAcceptBatch.serializer(), pending),
        )
    }

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw AcceptRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw AcceptRecoveryException("An earlier browser write must be reconciled first.", e)
        } catch (e: IllegalArgumentException) {
            throw AcceptRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
        }

    private companion object {
        const val OPERATION = "accept-batch"
    }
}
