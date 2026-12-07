package com.runningcoach.app

import com.runningcoach.data.BrowserWriteJournal

/**
 * The browser's move and delete services, each with durable recovery over [journal]. The [session] must guard writes
 * with a [BrowserWriteCoordinator] for the same owner and read preferences through a `BrowserPreferencesAccess` on the
 * journal's database. Before showing a move or delete, call [MoveService.reconcile] and
 * [WorkoutDeleteService.reconcile], and offer [MoveService.confirmCheckedMove] and
 * [WorkoutDeleteService.confirmCheckedDeletion] for what stays pending. The calendar keeps both disabled until the web
 * shell wires these.
 */
internal class BrowserCalendarEdits(
    session: CalendarEditSession,
    journal: BrowserWriteJournal,
) {
    val moves = MoveService(session, BrowserMoveRecovery(journal))
    val deletes = WorkoutDeleteService(session, BrowserWorkoutDeleteRecovery(journal))
}
