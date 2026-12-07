package com.runningcoach.app

import com.runningcoach.data.BrowserWriteJournal

/** The browser's plan writers: [writer] creates, applies and replaces plans; [revisions] applies Away and Realign cards. */
internal class BrowserPlanWriting(
    val writer: PlanWriter,
    val revisions: RevisionService,
) {
    /** Unfinished plan writes of [athleteId], to show after a reload with check-again and abandon actions. */
    suspend fun pending(athleteId: String? = null): List<PendingPlanWrite> = writer.pendingWrites(athleteId)
}

/**
 * Plan writing for a browser [session], with durable recovery in the IndexedDB database [databaseName]. Wire it with:
 *
 * - `session.writes`: a [BrowserWriteCoordinator] for the account owner, so each write holds the athlete's and the
 *   owner's library Web Locks;
 * - `session.verificationPreferences`: `BrowserPreferencesAccess` on the same [databaseName] and owner, whose safety
 *   history must already exist;
 * - the UI: on [CreateResult.Failure.pendingWriteId], and for each of [BrowserPlanWriting.pending] after a reload, offer
 *   **Check again** ([PlanWriter.resume]) and, only after asking the user to check intervals.icu, **Send again**
 *   (`resume` with `retryUnresolved`, warning that the first request may still arrive and duplicate it) and
 *   **Abandon** ([PlanWriter.abandon]). Plan writes for that athlete, or with that folder name, stay refused until then.
 */
internal fun browserPlanWriting(
    session: PlanWriteSession,
    databaseName: String,
): BrowserPlanWriting = browserPlanWriting(session, BrowserPlanWriteRecovery(BrowserWriteJournal(databaseName, session.analysisOwnerId)))

/** [browserPlanWriting] on [recovery], with [matching] in place of the production one only in tests. */
internal fun browserPlanWriting(
    session: PlanWriteSession,
    recovery: PlanWriteRecovery,
    matching: PlanWriteMatching = SafePlanWriteMatching,
): BrowserPlanWriting {
    val writer = PlanWriter(session, VerificationRunner(session), recovery, matching)
    return BrowserPlanWriting(writer, RevisionService(session, writer))
}
