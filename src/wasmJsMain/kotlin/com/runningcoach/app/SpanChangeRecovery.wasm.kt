package com.runningcoach.app

import com.runningcoach.domain.CalendarSpan

internal actual fun defaultSpanChangeRecovery(): SpanChangeRecovery? =
    object : SpanChangeRecovery {
        private fun unavailable(): Nothing = throw SpanRecoveryException("Browser write recovery is not configured; no change was sent.")

        override suspend fun pending(athleteId: String): List<PendingSpanChange> = unavailable()

        override suspend fun find(
            athleteId: String,
            eventId: Long,
        ): PendingSpanChange = unavailable()

        override suspend fun begin(
            athleteId: String,
            shown: CalendarSpan,
            fields: SpanFields?,
        ): PendingSpanChange = unavailable()

        override suspend fun finish(pending: PendingSpanChange): Boolean = unavailable()
    }
