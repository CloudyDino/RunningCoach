package com.runningcoach.app

/** The browser's plan writers: [writer] creates, applies and replaces plans; [revisions] applies Away and Realign cards. */
internal class BrowserPlanWriting(
    val writer: PlanWriter,
    val revisions: RevisionService,
) {
    /** Unfinished plan writes of [athleteId], to show after a reload with check-again and abandon actions. */
    suspend fun pending(athleteId: String? = null): List<PendingPlanWrite> = writer.pendingWrites(athleteId)
}
