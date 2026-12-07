package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

internal class BrowserThresholdRecovery(
    private val journal: BrowserWriteJournal,
) : ThresholdRecovery {
    override suspend fun pending(athleteId: String): List<PendingThresholdChange> =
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
        settingsId: Long,
    ): PendingThresholdChange? =
        checked {
            val resource = resource(athleteId, settingsId)
            val intent = journal.pending().singleOrNull { "*" in it.resources || resource in it.resources } ?: return@checked null
            require(intent.operation == OPERATION) { "A conflicting operation must be reconciled first" }
            decode(intent)
        }

    override suspend fun begin(
        athleteId: String,
        settingsId: Long,
        sentMps: Double,
    ): PendingThresholdChange? =
        checked {
            val pending = PendingThresholdChange(athleteId, Uuid.random().toString(), settingsId, sentMps)
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun finish(pending: PendingThresholdChange): Boolean = checked { journal.finish(record(pending)) }

    override suspend fun <T> withPending(
        pending: PendingThresholdChange,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingThresholdChange {
        val pending = Json.decodeFromString(PendingThresholdChange.serializer(), intent.details)
        require(intent == record(pending)) { "The saved threshold intent is invalid" }
        return pending
    }

    private fun record(pending: PendingThresholdChange): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.sentMps.isFinite() && pending.sentMps > 0)
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = listOf(resource(pending.athleteId, pending.settingsId), BrowserPreferenceResources.athlete(pending.athleteId)),
            details = Json.encodeToString(PendingThresholdChange.serializer(), pending),
        )
    }

    private fun resource(
        athleteId: String,
        settingsId: Long,
    ): String {
        require(athleteId.isNotBlank() && settingsId > 0)
        return "sport-settings:" + Json.encodeToString(ListSerializer(String.serializer()), listOf(athleteId, "$settingsId"))
    }

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw ThresholdRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw ThresholdRecoveryException("An earlier browser write must be reconciled first.", e)
        } catch (e: IllegalArgumentException) {
            throw ThresholdRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
        }

    private companion object {
        const val OPERATION = "threshold-change"
    }
}
