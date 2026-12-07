package com.runningcoach.app

/** Whether "Move to…" is offered for a plan workout, and if not why (move SPEC AC 1–10). */
sealed interface MoveEntryStatus {
    data object Enabled : MoveEntryStatus

    data class Disabled(
        val reason: String,
    ) : MoveEntryStatus

    /** What was needed could not be read. */
    data class Failure(
        val message: String,
    ) : MoveEntryStatus
}
