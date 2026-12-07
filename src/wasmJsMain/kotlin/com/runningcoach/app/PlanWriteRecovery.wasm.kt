package com.runningcoach.app

/** Refuses every plan write until a [BrowserPlanWriteRecovery] is supplied; see [browserPlanWriting]. */
internal actual fun defaultPlanWriteRecovery(): PlanWriteRecovery? =
    object : PlanWriteRecovery {
        private fun unavailable(): Nothing = throw PlanWriteRecoveryException(PlanWriter.BROWSER_WRITE_RECOVERY)

        override suspend fun pending(): List<PendingPlanWrite> = unavailable()

        override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite = unavailable()

        override suspend fun update(
            previous: PendingPlanWrite,
            next: PendingPlanWrite,
        ): Boolean = unavailable()

        override suspend fun finish(pending: PendingPlanWrite): Boolean = unavailable()

        override suspend fun <T> withPending(
            pending: PendingPlanWrite,
            block: suspend () -> T,
        ): T = unavailable()
    }
