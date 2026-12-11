package com.runningcoach.app

/** Desktop plan-detail writes restore on failure rather than retaining a recovery journal. */
internal object DesktopPlanDetailsRecovery : PlanDetailsRecovery {
    private var nextId = 0L

    override suspend fun pending(): List<PendingPlanDetails> = emptyList()

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
    ): PendingPlanDetails = PendingPlanDetails("desktop-${++nextId}", athleteId, ownerId, folderId)

    override suspend fun markSending(pending: PendingPlanDetails): PendingPlanDetails = pending.copy(sending = true)

    override suspend fun finish(pending: PendingPlanDetails): Boolean = true

    override suspend fun <T> withPending(
        pending: PendingPlanDetails,
        block: suspend () -> T,
    ): T = block()
}
