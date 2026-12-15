package com.runningcoach.domain

/** A check's outcome; INFO reports a rule-check difference on an external plan that is not held to the app's rules. */
enum class CheckStatus { PASS, FAIL, SKIPPED, INFO }

/** One verification check's outcome; [detail] is never empty and says why when FAIL, SKIPPED or INFO. */
data class CheckResult(
    val name: String,
    val status: CheckStatus,
    val detail: String,
)

/** Every check in [CheckNames] order; [passed] when none FAILs, INFO included (AC 13). */
data class VerificationReport(
    val checks: List<CheckResult>,
) {
    val passed: Boolean get() = checks.none { it.status == CheckStatus.FAIL }
    val failing: List<CheckResult> get() = checks.filter { it.status == CheckStatus.FAIL }
}

/** The verifier's check names, in report order (AC 13). */
object CheckNames {
    const val WORKOUT_COUNT = "workout-count"
    const val START_ALIGNMENT = "start-alignment"
    const val ID_ORDER = "id-order"
    const val TITLE = "title"
    const val DURATION = "duration"
    const val PACE_TARGET = "pace-target"
    const val LONG_RUN = "long-run"
    const val RUN_SPIKES = "run-spikes"
    const val RACE_DATE = "race-date"
    const val CALENDAR = "calendar"

    // A move's read-back (move SPEC AC 98-100, 103).
    const val MOVE_WORKOUT = "move-workout"
    const val MOVE_EVENT = "move-event"
    const val EVENT_LINK = "event-link"
    const val DUPLICATE_EVENT = "duplicate-event"

    // One per deviation the plan record stores (move SPEC AC 118).
    const val ACCEPTED_DEVIATION = "accepted-deviation"

    // A workout deletion's read-back (availability SPEC AC 104).
    const val EVENT_REMOVED = "delete-event"
    const val WORKOUT_REMOVED = "delete-workout"
}
