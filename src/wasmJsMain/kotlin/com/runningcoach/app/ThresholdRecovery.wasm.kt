package com.runningcoach.app

internal actual fun defaultThresholdRecovery(): ThresholdRecovery? =
    object : ThresholdRecovery {
        private fun unavailable(): Nothing =
            throw ThresholdRecoveryException("Browser write recovery is not configured; no change was sent.")

        override suspend fun pending(athleteId: String): List<PendingThresholdChange> = unavailable()

        override suspend fun find(
            athleteId: String,
            settingsId: Long,
        ): PendingThresholdChange = unavailable()

        override suspend fun begin(
            athleteId: String,
            settingsId: Long,
            sentMps: Double,
        ): PendingThresholdChange = unavailable()

        override suspend fun finish(pending: PendingThresholdChange): Boolean = unavailable()

        override suspend fun <T> withPending(
            pending: PendingThresholdChange,
            block: suspend () -> T,
        ): T = unavailable()
    }
