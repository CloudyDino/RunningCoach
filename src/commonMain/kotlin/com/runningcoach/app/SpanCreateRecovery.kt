package com.runningcoach.app

import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/** A create whose response or read-back may be lost, including its best-effort upstream match key. */
@Serializable
data class PendingSpanCreate(
    val athleteId: String,
    val intentId: String,
    val fields: SpanFields,
    val externalId: String,
)

/** Browser implementations persist before a POST and retain the record until the outcome is resolved. */
interface SpanCreateRecovery {
    suspend fun pending(athleteId: String): List<PendingSpanCreate>

    suspend fun find(
        athleteId: String,
        first: LocalDate,
        last: LocalDate,
        intentId: String?,
    ): PendingSpanCreate?

    suspend fun begin(
        athleteId: String,
        intentId: String,
        fields: SpanFields,
    ): PendingSpanCreate?

    suspend fun finish(pending: PendingSpanCreate): Boolean
}

class SpanRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal expect fun defaultSpanCreateRecovery(): SpanCreateRecovery?
