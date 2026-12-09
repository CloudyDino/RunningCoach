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

internal class BrowserPlanDetailsRecovery(
    private val journal: BrowserWriteJournal,
) : PlanDetailsRecovery {
    /** None while this browser has no record yet, as for the other recoveries; [begin] still refuses without one. */
    override suspend fun pending(): List<PendingPlanDetails> =
        checked { journal.pendingIfRecorded().filter { it.operation == OPERATION }.map(::decode) }

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
    ): PendingPlanDetails? =
        checked {
            val pending = PendingPlanDetails(Uuid.random().toString(), athleteId, ownerId, folderId)
            pending.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun markSending(pending: PendingPlanDetails): PendingPlanDetails? =
        checked {
            require(!pending.sending)
            val next = pending.copy(sending = true)
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingPlanDetails): Boolean =
        checked {
            val stored = journal.pending().filter { it.id == pending.id }
            require(stored.size <= 1) { "The saved plan-details intent is duplicated" }
            if (stored.isEmpty() || decode(stored.single()) != pending) return@checked false
            val intent = upgrade(pending) ?: return@checked false
            journal.finishRetried(intent)
        }

    override suspend fun <T> withPending(
        pending: PendingPlanDetails,
        block: suspend () -> T,
    ): T =
        checked {
            withContext(
                BrowserPendingWriteContext(
                    upgrade(pending) ?: throw BrowserPendingWriteException(),
                ),
            ) { block() }
        }

    private fun decode(intent: BrowserScopedWriteIntent): PendingPlanDetails {
        val pending = Json.decodeFromString(PendingPlanDetails.serializer(), intent.details)
        require(intent == record(pending) || intent == legacyRecord(pending)) { "The saved plan-details intent is invalid" }
        return pending
    }

    private fun legacyRecord(pending: PendingPlanDetails): BrowserScopedWriteIntent =
        record(pending).let { current ->
            current.copy(resources = current.resources.filterIndexed { index, _ -> index != 1 })
        }

    private suspend fun upgrade(pending: PendingPlanDetails): BrowserScopedWriteIntent? =
        journal.upgradeLegacyIntent(record(pending), legacyRecord(pending))

    private fun record(pending: PendingPlanDetails): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources =
                listOf(
                    WriteReservations.libraryFolder(pending.ownerId, pending.folderId),
                    WriteReservations.plan(pending.ownerId, pending.folderId),
                    BrowserPreferenceResources.plan(pending.folderId.toString()),
                ),
            details = Json.encodeToString(PendingPlanDetails.serializer(), pending),
        )
    }

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw PlanDetailsRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw PlanDetailsRecoveryException("An earlier browser write must be reconciled first.", e)
        } catch (e: IllegalArgumentException) {
            throw PlanDetailsRecoveryException("Browser safety history is invalid; the operation cannot continue.", e)
        }

    private companion object {
        const val OPERATION = "plan-details"
    }
}
