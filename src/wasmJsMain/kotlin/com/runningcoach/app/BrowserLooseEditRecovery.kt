package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.PreferenceResources
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

internal class BrowserLooseEditRecovery(
    private val journal: BrowserWriteJournal,
) : LooseEditRecovery {
    override suspend fun pending(athleteId: String?): List<PendingLooseEdit> =
        checked {
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { athleteId == null || it.athleteId == athleteId }
        }

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        planId: Long?,
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
        eventIds: List<Long>,
        today: LocalDate,
    ): PendingLooseEdit? =
        checked {
            val pending =
                PendingLooseEdit(Uuid.random().toString(), athleteId, ownerId, planId, eventId, date, destination, eventIds, today)
            pending.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun expand(
        previous: PendingLooseEdit,
        next: PendingLooseEdit,
    ): Boolean =
        checked {
            require(!previous.sending && next.sending && next.copy(writes = emptyList(), sending = false) == previous)
            journal.expandRetried(record(previous), record(next))
        }

    override suspend fun finish(pending: PendingLooseEdit): Boolean = checked { journal.finishRetried(record(pending)) }

    override suspend fun <T> withPending(
        pending: PendingLooseEdit,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingLooseEdit {
        val pending = Json.decodeFromString(PendingLooseEdit.serializer(), intent.details)
        require(intent == record(pending))
        return pending
    }

    private fun record(p: PendingLooseEdit): BrowserScopedWriteIntent {
        require(p.id.isNotBlank() && p.athleteId.isNotBlank() && p.ownerId.isNotBlank())
        require(p.eventIds.size in 1..2 && p.eventIds.distinct() == p.eventIds && p.eventIds.first() == p.eventId)
        require(p.planId == null || p.planId > 0)
        if (p.destination == null) require(p.eventIds == listOf(p.eventId))
        if (!p.sending || p.destination == null) {
            require(p.writes.isEmpty())
        } else {
            require(p.writes.map { it.event.id } == p.eventIds)
            require(
                p.writes.all {
                    it.event.planFolderId == null &&
                        it.event.planWorkoutId == null &&
                        it.event.startDateLocal.take(10) == "${it.from}"
                },
            )
            require(p.writes.first().from == p.date && p.writes.first().to == p.destination)
            if (p.writes.size == 2) require(p.writes[1].from == p.destination && p.writes[1].to == p.date)
        }
        val resources =
            p.eventIds.map { WriteReservations.calendarEvent(p.athleteId, it) } +
                PreferenceResources.athlete(p.athleteId) +
                listOfNotNull(p.planId?.let { WriteReservations.plan(p.ownerId, it) }) +
                WriteReservations.availabilitySpan(
                    p.athleteId,
                    minOf(p.date, p.destination ?: p.date),
                    maxOf(
                        p.date,
                        p.destination ?: p.date,
                    ),
                )
        return BrowserScopedWriteIntent(p.id, OPERATION, resources.distinct(), Json.encodeToString(PendingLooseEdit.serializer(), p))
    }

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw CalendarEditRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw CalendarEditRecoveryException(PENDING_CALENDAR_EDIT, e)
        } catch (e: IllegalArgumentException) {
            throw CalendarEditRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
        }

    private companion object {
        const val OPERATION = "calendar-workout-edit"
    }
}
