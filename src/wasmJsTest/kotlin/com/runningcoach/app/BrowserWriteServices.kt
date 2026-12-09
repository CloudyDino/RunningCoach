package com.runningcoach.app

import com.runningcoach.data.BrowserWriteJournal

// The browser's write services as one journal recovers them, built directly for tests; the app builds them in its
// SessionGraph from BrowserWriteRecoveries.

/** The browser's move, delete and loose-edit services with durable recovery over [journal]. */
internal fun BrowserCalendarEdits(
    session: CalendarEditSession,
    journal: BrowserWriteJournal,
): BrowserCalendarEdits =
    BrowserCalendarEdits(
        MoveService(session, BrowserMoveRecovery(journal)),
        WorkoutDeleteService(session, BrowserWorkoutDeleteRecovery(journal)),
        CalendarWorkoutEditService(session, recovery = BrowserLooseEditRecovery(journal)),
    )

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

/**
 * The browser's Accept service with durable recovery over [journal]. The [session] must guard writes with a
 * [BrowserWriteCoordinator] for the same owner and read preferences through a `BrowserPreferencesAccess` on the
 * journal's database. Call [AcceptService.reconcile] when Suggestions load, which settles every athlete's pending
 * Accepts; list what stays with [AcceptService.pendingAccepts] and offer [AcceptService.confirmCheckedAccept] once the
 * user has checked intervals.icu.
 */
internal fun browserAcceptService(
    session: AcceptSession,
    journal: BrowserWriteJournal,
): AcceptService =
    AcceptService(
        session,
        VerificationRunner(session),
        BrowserAcceptRecovery(journal),
        BrowserAcceptBatchRecovery(journal),
    )
