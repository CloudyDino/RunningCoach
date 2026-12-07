package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

sealed interface PlanDetailsWriteResult {
    data object Verified : PlanDetailsWriteResult

    data object Busy : PlanDetailsWriteResult

    data class Refused(
        val message: String,
    ) : PlanDetailsWriteResult

    data class Uncertain(
        val message: String,
    ) : PlanDetailsWriteResult
}

sealed interface PlanDetailsCheckResult {
    data class Checked(
        val message: String,
    ) : PlanDetailsCheckResult

    data class Failure(
        val message: String,
    ) : PlanDetailsCheckResult

    data object NotPending : PlanDetailsCheckResult

    data object Busy : PlanDetailsCheckResult
}

/**
 * Writes only plan intent, using a fresh complete folder document and verifying every field. The caller saves a local
 * edit first. Browser callers must supply durable recovery on the same database as their preferences and write gate.
 */
class PlanDetailsWriter(
    private val session: CalendarEditSession,
    private val recovery: PlanDetailsRecovery?,
) {
    init {
        require(recovery != null || !planDetailsRecoveryRequired()) { "Browser plan-details writes require durable recovery" }
    }

    suspend fun updateGoal(record: PlanRecord): PlanDetailsWriteResult =
        session.writes.runOrBusy(record.athleteId, PlanDetailsWriteResult.Busy) {
            writeExclusive(record, setup = false)
        }

    /** Creates a block only when no block exists; it never replaces another device's shared details. */
    suspend fun setup(record: PlanRecord): PlanDetailsWriteResult =
        session.writes.runOrBusy(record.athleteId, PlanDetailsWriteResult.Busy) {
            writeExclusive(record, setup = true)
        }

    suspend fun pending(): List<PendingPlanDetails> = recovery?.pending().orEmpty()

    /** Release only after the user checks the folder and acknowledges that an earlier request might still arrive. */
    suspend fun confirmChecked(pending: PendingPlanDetails): PlanDetailsCheckResult =
        session.writes.runOrBusy(pending.athleteId, PlanDetailsCheckResult.Busy) {
            try {
                val activeRecovery = recovery ?: return@runOrBusy PlanDetailsCheckResult.NotPending
                if (activeRecovery.pending().singleOrNull { it.id == pending.id } != pending) {
                    return@runOrBusy PlanDetailsCheckResult.NotPending
                }
                if (pending.ownerId != session.ownerId || pending.athleteId !in session.analysisAthleteIds) {
                    return@runOrBusy PlanDetailsCheckResult.Failure("This plan no longer belongs to this account and athlete.")
                }
                if (ownedFolder(pending.ownerId, pending.folderId) == null) {
                    return@runOrBusy PlanDetailsCheckResult.Failure("The owned plan folder could not be found uniquely.")
                }
                if (activeRecovery.finish(pending)) {
                    PlanDetailsCheckResult.Checked("The earlier request could still arrive after this check.")
                } else {
                    PlanDetailsCheckResult.Failure(PENDING)
                }
            } catch (e: IntervalsApiException) {
                PlanDetailsCheckResult.Failure("Could not read the plan folder. Try checking again.")
            } catch (e: PlanDetailsRecoveryException) {
                PlanDetailsCheckResult.Failure(e.message.orEmpty())
            }
        }

    private suspend fun writeExclusive(
        record: PlanRecord,
        setup: Boolean,
    ): PlanDetailsWriteResult {
        if (record.ownerId != session.ownerId || record.athleteId !in session.analysisAthleteIds || record.folderId <= 0) {
            return PlanDetailsWriteResult.Refused("The plan does not belong to this account and athlete.")
        }
        val pending =
            try {
                recovery?.begin(record.athleteId, record.ownerId, record.folderId)
                    ?: if (recovery == null) null else return PlanDetailsWriteResult.Refused(PENDING)
            } catch (e: PlanDetailsRecoveryException) {
                return PlanDetailsWriteResult.Refused(e.message.orEmpty())
            }
        return if (pending == null) {
            prepareAndWrite(record, setup, null)
        } else {
            recovery!!.withPending(pending) { prepareAndWrite(record, setup, pending) }
        }
    }

    private suspend fun prepareAndWrite(
        record: PlanRecord,
        setup: Boolean,
        pending: PendingPlanDetails?,
    ): PlanDetailsWriteResult {
        val before =
            try {
                ownedFolder(record.ownerId, record.folderId)
            } catch (e: IntervalsApiException) {
                return beforeSendFailure(pending, "Could not read the folder; no plan details were sent.")
            }
                ?: return beforeSendFailure(pending, "The owned plan folder was not found uniquely; no plan details were sent.")
        val description =
            when (val value = before["description"]) {
                null, JsonNull -> null
                is JsonPrimitive -> if (value.isString) value.content else return beforeSendFailure(pending, INVALID)
                else -> return beforeSendFailure(pending, INVALID)
            }
        val nextDescription =
            try {
                if (setup) {
                    if (PlanDetailsBlock.read(description, record.ownerId, record.athleteId, record.folderId) != PlanDetailsRead.Missing) {
                        return beforeSendFailure(pending, "This folder already has plan details; reload before continuing.")
                    }
                    PlanDetailsBlock.descriptionFor(record, description)
                } else {
                    PlanDetailsBlock.descriptionForGoalEdit(record, description)
                }
            } catch (e: IllegalArgumentException) {
                return beforeSendFailure(pending, INVALID)
            }
        val after = JsonObject(before + ("description" to JsonPrimitive(nextDescription)))
        if (after == before) return if (finish(pending)) PlanDetailsWriteResult.Verified else PlanDetailsWriteResult.Uncertain(PENDING)
        val sending =
            try {
                if (pending == null) {
                    null
                } else {
                    recovery!!.markSending(pending) ?: return PlanDetailsWriteResult.Uncertain(PENDING)
                }
            } catch (e: PlanDetailsRecoveryException) {
                return PlanDetailsWriteResult.Uncertain(e.message.orEmpty())
            }
        try {
            session.client.updateFolderDocument(record.ownerId, record.folderId, after)
            val read = ownedFolder(record.ownerId, record.folderId)
            if (read != after) return PlanDetailsWriteResult.Uncertain(VERIFY)
        } catch (e: IntervalsApiException) {
            return PlanDetailsWriteResult.Uncertain(PENDING)
        }
        return if (finish(sending)) PlanDetailsWriteResult.Verified else PlanDetailsWriteResult.Uncertain(PENDING)
    }

    private suspend fun ownedFolder(
        ownerId: String,
        folderId: Long,
    ): JsonObject? {
        val folders =
            session.client.getFolderDocuments(ownerId).filter {
                (it["id"] as? JsonPrimitive)?.longOrNull == folderId
            }
        val folder = folders.singleOrNull() ?: return null
        val owner = folder["athlete_id"] as? JsonPrimitive
        return folder.takeIf { owner != null && owner.isString && owner.content == ownerId }
    }

    private suspend fun beforeSendFailure(
        pending: PendingPlanDetails?,
        message: String,
    ): PlanDetailsWriteResult =
        if (finish(pending)) {
            PlanDetailsWriteResult.Refused(message)
        } else {
            PlanDetailsWriteResult.Uncertain(PENDING)
        }

    private suspend fun finish(pending: PendingPlanDetails?): Boolean {
        if (pending == null) return true
        return try {
            recovery!!.finish(pending)
        } catch (e: PlanDetailsRecoveryException) {
            false
        }
    }

    companion object {
        const val PENDING = "An earlier plan-details change may still arrive. Check intervals.icu before trying again."
        const val VERIFY = "The folder was sent, but its complete contents could not be verified. Check intervals.icu."
        private const val INVALID = "The folder's plan details are invalid; no plan details were sent."
    }
}

internal expect fun planDetailsRecoveryRequired(): Boolean
