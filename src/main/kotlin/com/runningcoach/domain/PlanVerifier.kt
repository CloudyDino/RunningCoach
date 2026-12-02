package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate

enum class CheckStatus { PASS, FAIL, SKIPPED }

/** One verification check's outcome; [detail] is never empty and says why when FAIL or SKIPPED. */
data class CheckResult(
    val name: String,
    val status: CheckStatus,
    val detail: String,
)

/** Every check in [CheckNames] order; [passed] when none FAILs (AC 13). */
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
    const val RACE_DATE = "race-date"
    const val CALENDAR = "calendar"
}

/** The athlete's applied plan from `/training-plan`. */
data class AppliedPlanRef(
    val trainingPlanId: Long?,
    val startDate: LocalDate?,
)

/** What was just written: a whole new folder, or one accepted workout edit. */
sealed interface VerificationScope {
    data object AfterCreate : VerificationScope

    /** [preEditLongRunFlagged] and [preEditStartDate] are the folder's before the edit. */
    data class AfterAccept(
        val writtenWorkoutId: Long,
        val preEditLongRunFlagged: Int,
        val preEditStartDate: LocalDate?,
    ) : VerificationScope
}

/**
 * A folder read back after a write. [method] is null when unknown; [futureEvents] are the athlete's events from
 * [today] on, null when not read.
 */
data class VerificationInput(
    val folder: FolderSnapshot,
    val workouts: List<PlanWorkout>,
    val expectedWorkoutCount: Int,
    val method: TrainingMethod?,
    val bands: MethodBands?,
    val appliedPlan: AppliedPlanRef?,
    val requestedStartDate: LocalDate?,
    val raceDate: LocalDate?,
    val futureEvents: List<CalendarEvent>?,
    val today: LocalDate,
    val scope: VerificationScope,
)

/** Checks a read-back folder against what was written, ported from `R/scripts/plan_check.py`. */
object PlanVerifier {
    fun verify(input: VerificationInput): VerificationReport {
        val workouts = input.workouts.filter { it.folderId == input.folder.id }
        return VerificationReport(
            listOf(
                workoutCount(workouts, input.expectedWorkoutCount),
                startAlignment(input),
                idOrder(workouts),
            ),
        )
    }

    private fun workoutCount(
        workouts: List<PlanWorkout>,
        expected: Int,
    ): CheckResult {
        val detail = "${workouts.size} workouts in the folder, expected $expected"
        return result(CheckNames.WORKOUT_COUNT, workouts.size == expected, detail)
    }

    /** A Monday start equal to the applied plan's start, else the requested (create) or pre-edit (accept) start. */
    private fun startAlignment(input: VerificationInput): CheckResult {
        val start = input.folder.startDate ?: return fail(CheckNames.START_ALIGNMENT, "folder has no start date")
        if (start.dayOfWeek != DayOfWeek.MONDAY) {
            return fail(CheckNames.START_ALIGNMENT, "folder starts on ${start.dayOfWeek}, $start, not a Monday")
        }
        val applied = input.appliedPlan?.takeIf { it.trainingPlanId == input.folder.id }
        val (reference, expected) =
            when {
                applied != null -> "training_plan_start_date" to applied.startDate
                input.scope is VerificationScope.AfterAccept -> "pre-edit start date" to input.scope.preEditStartDate
                else -> "requested start date" to input.requestedStartDate
            }
        return result(CheckNames.START_ALIGNMENT, start == expected, "folder start $start, $reference $expected")
    }

    /** Workouts later in the plan never have smaller ids than earlier ones (AC 17). */
    private fun idOrder(workouts: List<PlanWorkout>): CheckResult {
        // The largest-id workout on any earlier day.
        var largestEarlier: PlanWorkout? = null
        for (sameDay in workouts.groupBy { it.day }.toSortedMap().values) {
            largestEarlier?.let { earlier ->
                sameDay.firstOrNull { it.id < earlier.id }?.let {
                    val detail = "workout ${it.id} on day ${it.day} has a smaller id than workout ${earlier.id} on day ${earlier.day}"
                    return fail(CheckNames.ID_ORDER, detail)
                }
            }
            largestEarlier = (sameDay + listOfNotNull(largestEarlier)).maxBy { it.id }
        }
        return pass(CheckNames.ID_ORDER, "ids ascend with day across ${workouts.size} workouts")
    }

    private fun result(
        name: String,
        ok: Boolean,
        detail: String,
    ) = CheckResult(name, if (ok) CheckStatus.PASS else CheckStatus.FAIL, detail)

    private fun pass(
        name: String,
        detail: String,
    ) = CheckResult(name, CheckStatus.PASS, detail)

    private fun fail(
        name: String,
        detail: String,
    ) = CheckResult(name, CheckStatus.FAIL, detail)
}
