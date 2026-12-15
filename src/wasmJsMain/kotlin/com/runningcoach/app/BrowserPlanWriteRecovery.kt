package com.runningcoach.app

import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.RetiredBasisFields
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * Plan writes in the browser write journal. Each reserves, before its first request, a create intent for its athlete,
 * the whole plan it may replace and every calendar event that plan's replace may remove; once its folder exists, the
 * whole new plan and that folder's preference record too. Its details record progress after every request.
 */
internal class BrowserPlanWriteRecovery(
    private val journal: BrowserWriteJournal,
) : PlanWriteRecovery {
    override suspend fun pending(): List<PendingPlanWrite> =
        checked {
            journal.pending().filter { it.operation == OPERATION }.map { intent ->
                val pending = decode(intent)
                // A write saved with the retired basis fields is saved again without them, as the journal finds and
                // expands an intent only by its exact text.
                val current = record(pending)
                if (current != intent && !journal.expand(intent, current)) throw BrowserPendingWriteException()
                pending
            }
        }

    override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite? =
        checked {
            val pending = draft.copy(id = Uuid.random().toString())
            pending.takeIf { journal.begin(record(it)) }
        }

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean =
        checked {
            journal.expand(record(previous), record(next))
        }

    override suspend fun finish(pending: PendingPlanWrite): Boolean =
        checked {
            journal.finish(record(pending))
        }

    override suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(intent: BrowserScopedWriteIntent): PendingPlanWrite {
        val read = Json.parseToJsonElement(intent.details)
        val pending = Json.decodeFromJsonElement(PendingPlanWrite.serializer(), RetiredBasisFields.stripAll(read))
        val current = record(pending)
        require(
            intent == current ||
                intent == current.copy(details = intent.details) &&
                RetiredBasisFields.canonicalButRetired(
                    Json,
                    Json.encodeToJsonElement(PendingPlanWrite.serializer(), pending),
                    intent.details,
                ),
        ) { "The saved plan write is invalid" }
        return pending
    }

    private fun record(pending: PendingPlanWrite): BrowserScopedWriteIntent {
        require(pending.id.isNotBlank() && pending.athleteId.isNotBlank() && pending.ownerId.isNotBlank())
        require(pending.workoutIds.size <= pending.workouts.size && pending.removed.all { it in pending.toRemove.orEmpty() })
        require(pending.confirmedEventDates.keys.all { it in pending.confirmedEvents })
        if (pending.sharedDescription != null) {
            require(pending.record.ownerId == pending.ownerId && pending.record.athleteId == pending.athleteId)
            require(PlanDetailsBlock.describes(pending.record, pending.sharedDescription))
        }
        return BrowserScopedWriteIntent(
            id = pending.id,
            operation = OPERATION,
            resources = resources(pending),
            details = Json.encodeToString(PendingPlanWrite.serializer(), pending),
        )
    }

    private suspend fun <T> checked(block: suspend () -> T): T =
        try {
            block()
        } catch (e: BrowserStorageException) {
            throw PlanWriteRecoveryException("Browser safety history is unavailable; the plan write cannot continue.", e)
        } catch (e: BrowserPendingWriteException) {
            throw PlanWriteRecoveryException("An earlier browser write must be reconciled first.", e)
        } catch (e: IllegalArgumentException) {
            throw PlanWriteRecoveryException("Browser safety history is invalid; the plan write cannot continue.", e)
        }

    companion object {
        const val OPERATION = "plan-write"

        /**
         * What [pending] reserves: its create intent, the plan it replaces and each event that plan's confirmed prompt
         * counted and, once its folder exists, the whole new plan and that folder's record.
         */
        fun resources(pending: PendingPlanWrite): List<String> =
            buildList {
                add(WriteReservations.eventIntent(pending.athleteId, pending.id))
                pending.confirmedPlan?.let { planId ->
                    add(WriteReservations.plan(pending.ownerId, planId))
                }
                pending.confirmedEvents.forEach { add(WriteReservations.calendarEvent(pending.athleteId, it)) }
                if (pending.revises != null) {
                    add(BrowserPreferenceResources.athlete(pending.athleteId))
                    pending.confirmedPlan?.let { add(BrowserPreferenceResources.plan(it.toString())) }
                    add(analysisAvailabilityReservation(pending.athleteId, pending.startDate))
                    val changedDates =
                        pending.confirmedEventDates.values +
                            pending.workouts.map { pending.folderStart.plus(it.day, DateTimeUnit.DAY) }
                    changedDates.distinct().forEach { add(WriteReservations.availabilitySpan(pending.athleteId, it, it)) }
                }
                pending.folderId?.let {
                    add(WriteReservations.plan(pending.ownerId, it))
                    add(BrowserPreferenceResources.plan(it.toString()))
                }
            }.distinct()
    }
}
