package com.runningcoach.app

import kotlinx.serialization.Serializable

@Serializable
data class PendingThresholdChange(
    val athleteId: String,
    val id: String,
    val settingsId: Long,
    val sentMps: Double,
)

interface ThresholdRecovery {
    suspend fun pending(athleteId: String): List<PendingThresholdChange>

    suspend fun find(
        athleteId: String,
        settingsId: Long,
    ): PendingThresholdChange?

    suspend fun begin(
        athleteId: String,
        settingsId: Long,
        sentMps: Double,
    ): PendingThresholdChange?

    suspend fun finish(pending: PendingThresholdChange): Boolean

    suspend fun <T> withPending(
        pending: PendingThresholdChange,
        block: suspend () -> T,
    ): T
}

class ThresholdRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal expect fun defaultThresholdRecovery(): ThresholdRecovery?

sealed interface ThresholdReconcileResult {
    data class Checked(
        val currentMps: Double?,
        val settingsFound: Boolean,
    ) : ThresholdReconcileResult

    data class Failure(
        val message: String,
    ) : ThresholdReconcileResult

    data object NotPending : ThresholdReconcileResult

    data object Busy : ThresholdReconcileResult
}
