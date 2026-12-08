package com.runningcoach.app

import com.runningcoach.data.BrowserWriteJournal

/**
 * The browser's move and delete services, each with durable recovery over [journal]. The [session] must guard writes
 * with a [BrowserWriteCoordinator] for the same owner and read preferences through a `BrowserPreferencesAccess` on the
 * journal's database. When the calendar loads, call [MoveService.reconcile] and [WorkoutDeleteService.reconcile], which
 * settle every athlete's pending edits; list what stays with [MoveService.pendingMoves] and
 * [WorkoutDeleteService.pendingDeletions], and offer [MoveService.confirmCheckedMove] and
 * [WorkoutDeleteService.confirmCheckedDeletion] once the user has checked intervals.icu.
 */
internal class BrowserCalendarEdits(
    session: CalendarEditSession,
    journal: BrowserWriteJournal,
) {
    val moves = MoveService(session, BrowserMoveRecovery(journal))
    val deletes = WorkoutDeleteService(session, BrowserWorkoutDeleteRecovery(journal))
    val loose = CalendarWorkoutEditService(session, recovery = BrowserLooseEditRecovery(journal))
}
