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

/**
 * Durable browser recovery for an Accept. The intent reserves the library workout, the plan record (the only preferences
 * an Accept writes) and the analysis calendar window before the first read, then the calendar event it writes, by its
 * plan link, before the first PUT.
 */
internal class BrowserAcceptRecovery(
    private val journal: BrowserWriteJournal,
) : AcceptRecovery {
    override suspend fun pending(athleteId: String?): List<PendingAccept> =
        checked {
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
        analysedToday: LocalDate?,
    ): PendingAccept? =
        checked {
            val pending = PendingAccept(Uuid.random().toString(), athleteId, ownerId, folderId, workoutId, analysedToday)
            pending.takeIf { journal.beginRetried(record(it)) }
        }

    override suspend fun expand(
        pending: PendingAccept,
        next: PendingAccept,
    ): PendingAccept? =
        checked {
            require(next != pending)
            require(
                next.copy(
                    workoutPut = pending.workoutPut,
                    event = pending.event,
                    restoring = pending.restoring,
                    eventSkipped = pending.eventSkipped,
                ) == pending,
            )
            require(pending.workoutPut == null || next.workoutPut == pending.workoutPut)
            require(pending.event == null || next.event == pending.event)
            require(!pending.restoring || next.restoring)
            require(!pending.eventSkipped || next.eventSkipped)
            next.takeIf { journal.expandRetried(record(pending), record(it)) }
        }

    override suspend fun finish(pending: PendingAccept): Boolean =
        checked {
            val stored = journal.pending().filter { it.id == pending.id }
            require(stored.size <= 1) { "The saved Accept intent is duplicated" }
            if (stored.isEmpty() || decode(stored.single()) != pending) return@checked false
            val intent = upgrade(pending) ?: return@checked false
            journal.finishRetried(intent)
        }

    override suspend fun <T> withPending(
        pending: PendingAccept,
        block: suspend () -> T,
    ): T =
        checked {
            withContext(
                BrowserPendingWriteContext(
                    upgrade(pending) ?: throw BrowserPendingWriteException(),
                ),
            ) { block() }
        }

    private fun decode(intent: BrowserScopedWriteIntent): PendingAccept {
        val pending = Json.decodeFromString(PendingAccept.serializer(), intent.details)
        require(intent == record(pending) || intent == legacyRecord(pending)) { "The saved Accept intent is invalid" }
        return pending
    }

    private fun legacyRecord(pending: PendingAccept): BrowserScopedWriteIntent =
        record(pending).let { it.copy(resources = it.resources.drop(2)) }

    private fun record(pending: PendingAccept): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        val put = pending.workoutPut
        val event = pending.event
        require(put == null || put.workoutId == pending.workoutId)
        require((event == null && !pending.restoring) || put != null)
        require(!pending.eventSkipped || (event != null && !pending.restoring))
        require(
            event == null ||
                (event.after.planFolderId == event.before.planFolderId && event.after.planWorkoutId == event.before.planWorkoutId),
        )
        val resources =
            listOfNotNull(
                WriteReservations.libraryFolder(pending.ownerId, pending.folderId),
                WriteReservations.plan(pending.ownerId, pending.folderId),
                WriteReservations.libraryWorkout(pending.ownerId, pending.folderId, pending.workoutId),
                BrowserPreferenceResources.plan(pending.folderId.toString()),
                analysisAvailabilityReservation(pending.athleteId, pending.analysedToday),
                event?.let {
                    WriteReservations.linkedCalendarEvent(
                        pending.athleteId,
                        it.eventId,
                        pending.ownerId,
                        pending.folderId,
                        pending.workoutId,
                    )
                },
            )
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources,
            details = Json.encodeToString(PendingAccept.serializer(), pending),
        )
    }

    private suspend fun upgrade(pending: PendingAccept): BrowserScopedWriteIntent? {
        val current = record(pending)
        return journal.upgradeLegacyIntent(current, legacyRecord(pending))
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

/**
 * The browser's Accept service with durable recovery over [journal]. The [session] must guard writes with a
 * [BrowserWriteCoordinator] for the same owner and read preferences through a `BrowserPreferencesAccess` on the
 * journal's database. Call [AcceptService.reconcile] when Suggestions load, which settles every athlete's pending
 * Accepts; list what stays with [AcceptService.pendingAccepts] and offer [AcceptService.confirmCheckedAccept] once the
 * user has checked intervals.icu.
 */
internal fun browserAcceptService(
    session: AcceptSession,
    journal: BrowserWriteJournal,
): AcceptService =
    AcceptService(
        session,
        VerificationRunner(session),
        BrowserAcceptRecovery(journal),
        BrowserAcceptBatchRecovery(journal),
    )
