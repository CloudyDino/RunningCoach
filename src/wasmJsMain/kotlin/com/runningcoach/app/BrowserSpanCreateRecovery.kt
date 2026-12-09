package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.domain.InjuryCalendarReport
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/** Persistent create intents; the external ID is a match key, not a guarantee of upstream idempotency. */
internal class BrowserSpanCreateRecovery(
    private val journal: BrowserWriteJournal,
) : SpanCreateRecovery {
    override suspend fun pending(athleteId: String): List<PendingSpanCreate> =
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
        first: LocalDate,
        last: LocalDate,
        intentId: String?,
    ): PendingSpanCreate? =
        browserRecoveryChecked {
            val resources = resources(athleteId, first, last, intentId)
            val found =
                journal.pending().filter { existing ->
                    existing.resources.any { first -> resources.any { second -> WriteReservations.conflicts(first, second) } }
                }
            if (found.size > 1) throw SpanRecoveryException(PENDING_ON_THESE_DAYS)
            val intent = found.singleOrNull() ?: return@browserRecoveryChecked null
            if (intent.operation != OPERATION) throw SpanRecoveryException(PENDING_ON_THESE_DAYS)
            decode(intent)
        }

    override suspend fun begin(
        athleteId: String,
        intentId: String,
        fields: SpanFields,
    ): PendingSpanCreate? =
        browserRecoveryChecked {
            val externalId =
                if (fields.activeInjuryReport) {
                    InjuryCalendarReport.activeId(Uuid.random().toString())
                } else {
                    Uuid.random().toString()
                }
            val pending = PendingSpanCreate(athleteId, intentId, fields, externalId)
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun finish(pending: PendingSpanCreate): Boolean = browserRecoveryChecked { journal.finish(record(pending)) }

    private fun decode(intent: BrowserScopedWriteIntent): PendingSpanCreate {
        val pending = Json.decodeFromString(PendingSpanCreate.serializer(), intent.details)
        require(intent == record(pending)) { "The saved create intent is invalid" }
        return pending
    }

    private fun record(pending: PendingSpanCreate): BrowserScopedWriteIntent {
        require(pending.athleteId.isNotBlank() && pending.intentId.isNotBlank() && pending.externalId.isNotBlank())
        return BrowserScopedWriteIntent(
            id = pending.externalId,
            operation = OPERATION,
            resources = resources(pending.athleteId, pending.fields.first, pending.fields.last, pending.intentId),
            details = Json.encodeToString(PendingSpanCreate.serializer(), pending),
        )
    }

    private fun resources(
        athleteId: String,
        first: LocalDate,
        last: LocalDate,
        intentId: String?,
    ): List<String> {
        require(athleteId.isNotBlank() && (intentId == null || intentId.isNotBlank()))
        val target = WriteReservations.availabilitySpan(athleteId, first, last)
        return listOfNotNull(target, intentId?.let { WriteReservations.eventIntent(athleteId, it) })
    }

    private companion object {
        const val OPERATION = "availability-create"
    }
}

/** Why a span write is refused while another pending write holds some of its days or its event. */
internal const val PENDING_ON_THESE_DAYS = "A change on these days is still pending; check it first."

internal suspend fun <T> browserRecoveryChecked(block: suspend () -> T): T =
    try {
        block()
    } catch (e: BrowserStorageException) {
        throw SpanRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
    } catch (e: BrowserPendingWriteException) {
        throw SpanRecoveryException("An earlier browser write must be reconciled first.", e)
    } catch (e: IllegalArgumentException) {
        throw SpanRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
    }
