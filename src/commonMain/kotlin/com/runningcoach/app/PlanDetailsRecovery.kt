package com.runningcoach.app

import kotlinx.serialization.Serializable

/**
 * A folder-description change reserved before reading. Once [sending] is true, the PUT may still arrive; its complete
 * folder document is deliberately not stored in browser history.
 */
@Serializable
data class PendingPlanDetails(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long,
    val sending: Boolean = false,
)

interface PlanDetailsRecovery {
    suspend fun pending(): List<PendingPlanDetails>

    suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
    ): PendingPlanDetails?

    suspend fun markSending(pending: PendingPlanDetails): PendingPlanDetails?

    suspend fun finish(pending: PendingPlanDetails): Boolean

    suspend fun <T> withPending(
        pending: PendingPlanDetails,
        block: suspend () -> T,
    ): T
}

class PlanDetailsRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
