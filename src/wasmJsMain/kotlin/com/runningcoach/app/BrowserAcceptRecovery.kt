package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

internal class BrowserAcceptRecovery(
    private val journal: BrowserWriteJournal,
) : AcceptRecovery {
    override suspend fun pending(athleteId: String): List<PendingAccept> =
        checked {
            require(athleteId.isNotBlank())
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { it.athleteId == athleteId }
        }

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        beforeName: String,
        beforeText: String,
        afterName: String,
        afterText: String,
    ): PendingAccept? =
        checked {
            val pending =
                PendingAccept(
                    Uuid.random().toString(),
                    athleteId,
                    ownerId,
                    folderId,
                    workoutId,
                    beforeName,
                    beforeText,
                    afterName,
                    afterText,
                )
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun addEvent(
        pending: PendingAccept,
        eventId: Long,
        eventDate: LocalDate,
    ): PendingAccept? =
        checked {
            require(pending.eventId == null && pending.eventDate == null)
            val expanded = pending.copy(eventId = eventId, eventDate = eventDate)
            expanded.takeIf { journal.expand(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingAccept): Boolean = checked { journal.finish(record(pending)) }

    override suspend fun <T> withPending(
        pending: PendingAccept,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingAccept {
        val pending = Json.decodeFromString(PendingAccept.serializer(), intent.details)
        require(intent == record(pending)) { "The saved Accept intent is invalid" }
        return pending
    }

    private fun record(pending: PendingAccept): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank())
        require((pending.eventId == null) == (pending.eventDate == null))
        val resources =
            listOfNotNull(
                WriteReservations.libraryWorkout(pending.ownerId, pending.folderId, pending.workoutId),
                BrowserPreferenceResources.plan(pending.folderId.toString()),
                BrowserPreferenceResources.athlete(pending.athleteId),
                pending.eventId?.let {
                    WriteReservations.linkedCalendarEvent(pending.athleteId, it, pending.ownerId, pending.folderId, pending.workoutId)
                },
            )
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources,
            details = Json.encodeToString(PendingAccept.serializer(), pending),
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
        const val OPERATION = "accept"
    }
}
