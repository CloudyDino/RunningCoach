package com.runningcoach.app

import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.domain.CalendarSpan
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

internal class BrowserSpanChangeRecovery(
    private val journal: BrowserWriteJournal,
) : SpanChangeRecovery {
    override suspend fun pending(athleteId: String): List<PendingSpanChange> =
        browserRecoveryChecked {
            require(athleteId.isNotBlank())
            journal
                .pending()
                .filter { it.operation == OPERATION }
                .map(::decode)
                .filter { it.athleteId == athleteId }
        }

    override suspend fun find(
        athleteId: String,
        eventId: Long,
    ): PendingSpanChange? =
        browserRecoveryChecked {
            require(athleteId.isNotBlank())
            val resource = WriteReservations.calendarEvent(athleteId, eventId)
            val intent =
                journal.pending().singleOrNull { it.resources.any { reserved -> WriteReservations.conflicts(reserved, resource) } }
                    ?: return@browserRecoveryChecked null
            require(intent.operation == OPERATION) { "A conflicting operation must be reconciled first" }
            decode(intent)
        }

    override suspend fun begin(
        athleteId: String,
        shown: CalendarSpan,
        fields: SpanFields?,
    ): PendingSpanChange? =
        browserRecoveryChecked {
            val pending = PendingSpanChange(athleteId, Uuid.random().toString(), shown, fields)
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun finish(pending: PendingSpanChange): Boolean = browserRecoveryChecked { journal.finish(record(pending)) }

    private fun decode(intent: BrowserScopedWriteIntent): PendingSpanChange {
        val pending = Json.decodeFromString(PendingSpanChange.serializer(), intent.details)
        require(intent == record(pending)) { "The saved change intent is invalid" }
        return pending
    }

    private fun record(pending: PendingSpanChange): BrowserScopedWriteIntent {
        require(pending.athleteId.isNotBlank() && pending.id.isNotBlank())
        val athleteId = pending.athleteId
        val shown = pending.shown
        val resources =
            listOfNotNull(
                WriteReservations.calendarEvent(athleteId, shown.eventId),
                WriteReservations.availabilitySpan(athleteId, shown.first, shown.last),
                pending.fields?.let { WriteReservations.availabilitySpan(athleteId, it.first, it.last) },
            ).distinct()
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources,
            details = Json.encodeToString(PendingSpanChange.serializer(), pending),
        )
    }

    private companion object {
        const val OPERATION = "availability-change"
    }
}
