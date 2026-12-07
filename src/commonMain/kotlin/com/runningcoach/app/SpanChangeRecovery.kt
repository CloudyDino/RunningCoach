package com.runningcoach.app

import com.runningcoach.domain.CalendarSpan
import kotlinx.serialization.Serializable

/** An edit or deletion whose request may still be executing upstream. */
@Serializable
data class PendingSpanChange(
    val athleteId: String,
    val id: String,
    val shown: CalendarSpan,
    val fields: SpanFields?,
)

/** Persists changes before sending them and retains uncertain outcomes until explicitly reconciled. */
interface SpanChangeRecovery {
    suspend fun pending(athleteId: String): List<PendingSpanChange>

    suspend fun find(
        athleteId: String,
        eventId: Long,
    ): PendingSpanChange?

    suspend fun begin(
        athleteId: String,
        shown: CalendarSpan,
        fields: SpanFields?,
    ): PendingSpanChange?

    suspend fun finish(pending: PendingSpanChange): Boolean
}

internal expect fun defaultSpanChangeRecovery(): SpanChangeRecovery?
