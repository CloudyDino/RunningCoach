package com.runningcoach.app

/**
 * The browser's move, delete and loose-edit services, each with durable recovery and the session's
 * [BrowserWriteCoordinator]. When the calendar loads, call [MoveService.reconcile] and [WorkoutDeleteService.reconcile],
 * which settle every athlete's pending edits; list what stays with [MoveService.pendingMoves] and
 * [WorkoutDeleteService.pendingDeletions], and offer [MoveService.confirmCheckedMove] and
 * [WorkoutDeleteService.confirmCheckedDeletion] once the user has checked intervals.icu.
 */
internal class BrowserCalendarEdits(
    val moves: MoveService,
    val deletes: WorkoutDeleteService,
    val loose: CalendarWorkoutEditService,
)
