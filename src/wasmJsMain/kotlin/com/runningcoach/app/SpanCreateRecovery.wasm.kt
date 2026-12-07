package com.runningcoach.app

import kotlinx.datetime.LocalDate

internal actual fun defaultSpanCreateRecovery(): SpanCreateRecovery? =
    object : SpanCreateRecovery {
        private fun unavailable(): Nothing = throw SpanRecoveryException("Browser write recovery is not configured; no change was sent.")

        override suspend fun pending(athleteId: String): List<PendingSpanCreate> = unavailable()

        override suspend fun find(
            athleteId: String,
            first: LocalDate,
            last: LocalDate,
            intentId: String?,
        ): PendingSpanCreate = unavailable()

        override suspend fun begin(
            athleteId: String,
            intentId: String,
            fields: SpanFields,
        ): PendingSpanCreate = unavailable()

        override suspend fun finish(pending: PendingSpanCreate): Boolean = unavailable()
    }
