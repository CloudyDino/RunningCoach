package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import kotlinx.datetime.LocalDate
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/** Persistent create intents; the external ID is a match key, not a guarantee of upstream idempotency. */
internal class BrowserSpanCreateRecovery(
    private val journal: BrowserWriteJournal,
) : SpanCreateRecovery {
    override suspend fun pending(athleteId: String): List<PendingSpanCreate> =
        checked {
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
        checked {
            val resources = resources(athleteId, first, last, intentId)
            val found = journal.pending().filter { "*" in it.resources || it.resources.any(resources::contains) }
            require(found.size <= 1) { "Several conflicting operations must be reconciled first" }
            val intent = found.singleOrNull() ?: return@checked null
            require(intent.operation == OPERATION) { "A conflicting operation must be reconciled first" }
            decode(intent)
        }

    override suspend fun begin(
        athleteId: String,
        intentId: String,
        fields: SpanFields,
    ): PendingSpanCreate? =
        checked {
            val pending = PendingSpanCreate(athleteId, intentId, fields, Uuid.random().toString())
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun finish(pending: PendingSpanCreate): Boolean = checked { journal.finish(record(pending)) }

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
        val target = "availability-target:" + encode(athleteId, "$first", "$last")
        return listOfNotNull(target, intentId?.let { "availability-intent:" + encode(athleteId, it) })
    }

    private fun encode(vararg parts: String): String = Json.encodeToString(ListSerializer(String.serializer()), parts.toList())

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw SpanRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw SpanRecoveryException("An earlier browser write must be reconciled first.", e)
        } catch (e: IllegalArgumentException) {
            throw SpanRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
        }

    private companion object {
        const val OPERATION = "availability-create"
    }
}
