package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate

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
    const val RACE_DATE = "race-date"
    const val CALENDAR = "calendar"

    // A move's read-back (move SPEC AC 98-100).
    const val MOVE_WORKOUT = "move-workout"
    const val MOVE_EVENT = "move-event"
    const val EVENT_LINK = "event-link"
}

/** The athlete's applied plan from `/training-plan`. */
data class AppliedPlanRef(
    val trainingPlanId: Long?,
    val startDate: LocalDate?,
)

/** What was just written: a whole new folder, or one accepted workout edit. */
sealed interface VerificationScope {
    data object AfterCreate : VerificationScope

    /**
     * [preEditLongRunFlagged] is the pre-edit plan's raw violating-week count,
     * `WorkoutClassifier.longRunShareViolations(pre-edit plan).size`, the unit the post-edit count is compared in;
     * [preEditStartDate] is the folder's start before the edit.
     */
    data class AfterAccept(
        val writtenWorkoutId: Long,
        val preEditLongRunFlagged: Int,
        val preEditStartDate: LocalDate?,
    ) : VerificationScope
}

/**
 * A folder read back after a write. [method] is null when unknown; [requestedStartDate] is the plan's stored start
 * date, null when none is stored, so the plan starts on its folder Monday (SPEC AC 136); [futureEvents] are the
 * athlete's events from [today] on, null when not read.
 */
data class VerificationInput(
    val folder: FolderSnapshot,
    val workouts: List<PlanWorkout>,
    val expectedWorkoutCount: Int,
    val method: TrainingMethod?,
    val appliedPlan: AppliedPlanRef?,
    val requestedStartDate: LocalDate?,
    val raceDate: LocalDate?,
    val futureEvents: List<CalendarEvent>?,
    val today: LocalDate,
    val scope: VerificationScope,
    /**
     * The bands the plan was paced from, when the caller knows them: steps are then zoned by pace, so a paced step
     * needs no zone label. Without them, zones come from step labels.
     */
    val bands: MethodBands? = null,
    /** Whether the folder is an external plan not held to the app's rules: its rule-check failures are then reported as INFO. */
    val external: Boolean = false,
    /** What the plan meant its weeks to be, as built or as its generated record stores it; [PlanIntent.NONE] when unknown. */
    val intent: PlanIntent = PlanIntent.NONE,
)

/** Checks a read-back folder against what was written, ported from `R/scripts/plan_check.py`. */
object PlanVerifier {
    private const val METHOD_UNKNOWN = "method unknown"
    private const val NO_START = "folder has no start date"
    private val RACE_EFFORT_ZONES = setOf(Zone.M, Zone.T, Zone.I, Zone.R, Zone.SUB_T)

    // The checks of the app's own plan rules; an external plan's structure still FAILs on every other check.
    private val RULE_CHECKS = setOf(CheckNames.TITLE, CheckNames.PACE_TARGET, CheckNames.LONG_RUN)

    /**
     * [plan] verified as it will be written, before any write: one new folder holding its workouts with ids ascending
     * by day, checked as after a create (SPEC AC 179).
     */
    fun preWrite(
        plan: GeneratedPlan,
        today: LocalDate,
    ): VerificationReport {
        val spec = plan.spec
        return preWrite(plan.previewFolder, plan.written(), spec.method, spec.startDate, spec.raceDate, today, plan.bands, plan.intent)
    }

    /**
     * The [plan] already read, as a realigned plan's shifted workouts are, verified as [preWrite] verifies a generated
     * one, with its race on [raceDate] and its [intent] (SPEC AC 145).
     */
    fun preWrite(
        plan: AnalysedPlan,
        raceDate: LocalDate?,
        intent: PlanIntent,
        today: LocalDate,
    ): VerificationReport =
        preWrite(plan.folder, plan.workouts.map { it.workout }, plan.method, plan.requestedStartDate, raceDate, today, plan.bands, intent)

    private fun preWrite(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        requestedStartDate: LocalDate?,
        raceDate: LocalDate?,
        today: LocalDate,
        bands: MethodBands?,
        intent: PlanIntent,
    ): VerificationReport =
        verify(
            VerificationInput(
                folder = folder,
                workouts = workouts,
                expectedWorkoutCount = workouts.size,
                method = method,
                appliedPlan = null,
                requestedStartDate = requestedStartDate,
                raceDate = raceDate,
                futureEvents = null,
                today = today,
                scope = VerificationScope.AfterCreate,
                bands = bands,
                intent = intent,
            ),
        )

    fun verify(input: VerificationInput): VerificationReport {
        val workouts = input.workouts.filter { it.folderId == input.folder.id }
        val scope = input.scope
        val targets = if (scope is VerificationScope.AfterAccept) workouts.filter { it.id == scope.writtenWorkoutId } else workouts
        // An unknown method still dates workouts and finds the race; method-dependent checks skip.
        val method = input.method ?: DanielsMethod()
        val plan =
            if (input.bands != null) {
                WorkoutClassifier.classify(
                    input.folder,
                    workouts,
                    method,
                    input.bands,
                    input.raceDate,
                    input.requestedStartDate,
                    input.external,
                )
            } else {
                WorkoutClassifier.classify(
                    input.folder,
                    workouts,
                    method,
                    input.raceDate,
                    requestedStartDate = input.requestedStartDate,
                    external = input.external,
                )
            }
        val checks =
            listOf(
                workoutCount(workouts, input.expectedWorkoutCount),
                startAlignment(input),
                idOrder(workouts),
                title(targets, input),
                stepCheck(
                    CheckNames.DURATION,
                    targets,
                    input,
                    "no duration or distance",
                ) { it.durationSec != null || it.distanceM != null },
                // A step's zone is read from its label, so a paced step without one leaves the plan unzoned.
                stepCheck(CheckNames.PACE_TARGET, targets, input, "no pace target or zone label") {
                    it.pace != null && (input.bands != null || WorkoutClassifier.isLabelled(it))
                },
                longRun(plan, input),
                raceDate(plan, input),
                calendar(plan, input),
            )
        return VerificationReport(if (input.external) checks.map(::asInfoWhenRule) else checks)
    }

    private fun asInfoWhenRule(check: CheckResult): CheckResult =
        if (check.status == CheckStatus.FAIL && check.name in RULE_CHECKS) check.copy(status = CheckStatus.INFO) else check

    private fun workoutCount(
        workouts: List<PlanWorkout>,
        expected: Int,
    ): CheckResult {
        val detail = "${workouts.size} workouts in the folder, expected $expected"
        return result(CheckNames.WORKOUT_COUNT, workouts.size == expected, detail)
    }

    /**
     * A Monday start that is the Monday on or before the requested start date, when one is stored (SPEC AC 137), and
     * equal to the applied plan's start, else the pre-edit (accept) start.
     */
    private fun startAlignment(input: VerificationInput): CheckResult {
        val start = input.folder.startDate ?: return fail(CheckNames.START_ALIGNMENT, NO_START)
        if (start.dayOfWeek != DayOfWeek.MONDAY) {
            return fail(CheckNames.START_ALIGNMENT, "folder starts on ${start.dayOfWeek}, $start, not a Monday")
        }
        val requested = input.requestedStartDate
        requested?.let(::mondayOnOrBefore)?.takeIf { it != start }?.let {
            return fail(CheckNames.START_ALIGNMENT, "folder start $start, Monday on or before the requested start date $requested $it")
        }
        val applied = input.appliedPlan?.takeIf { it.trainingPlanId == input.folder.id }
        val (reference, expected) =
            when {
                applied != null -> "training_plan_start_date" to applied.startDate
                input.scope is VerificationScope.AfterAccept -> "pre-edit start date" to input.scope.preEditStartDate
                else -> {
                    val detail = "folder start $start, Monday on or before the requested start date ${requested ?: "(none stored)"}"
                    return result(CheckNames.START_ALIGNMENT, true, detail)
                }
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
        return result(CheckNames.ID_ORDER, true, "ids ascend with day across ${workouts.size} workouts")
    }

    /** Each target's live name is the title its steps derive (AC 18); a workout without steps fails other checks. */
    private fun title(
        targets: List<PlanWorkout>,
        input: VerificationInput,
    ): CheckResult {
        val method = input.method ?: return skipped(CheckNames.TITLE, METHOD_UNKNOWN)
        missingTarget(CheckNames.TITLE, targets, input)?.let { return it }
        val mismatches =
            targets.mapNotNull { w ->
                val derived = w.doc?.let { TitleDeriver.derive(it, null, method.titleStyle) }
                if (derived == null || derived == w.name) null else "workout ${w.id} '${w.name}' derives '$derived'"
            }
        return listResult(CheckNames.TITLE, mismatches, "${targets.size} titles match their steps")
    }

    /** Every target has at least one step and every step passes [ok], else FAIL naming [problem] (AC 19, 20). */
    private fun stepCheck(
        name: String,
        targets: List<PlanWorkout>,
        input: VerificationInput,
        problem: String,
        ok: (LeafStep) -> Boolean,
    ): CheckResult {
        missingTarget(name, targets, input)?.let { return it }
        val failures =
            targets.mapNotNull { w ->
                val doc = w.doc ?: return@mapNotNull "workout ${w.id} has no workout_doc"
                val leaves = doc.leaves()
                if (leaves.isEmpty()) return@mapNotNull "workout ${w.id} has no steps"
                leaves
                    .count { !ok(it) }
                    .takeIf { it > 0 }
                    ?.let { "workout ${w.id} has $it steps with $problem" }
            }
        return listResult(name, failures, "${targets.size} workouts checked")
    }

    /**
     * After a create, no week rule 2 judges is flagged beyond the method's exceptions (AC 21, SPEC AC 223); after an
     * accept, the edit adds no
     * violating week beyond the larger of the pre-edit violating-week count and the allowance (AC 26). A plan whose
     * type has no long runs passes: its largest run is no long run (SPEC AC 126, [PlanType.hasLongRuns]).
     */
    private fun longRun(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): CheckResult {
        val method = input.method ?: return skipped(CheckNames.LONG_RUN, METHOD_UNKNOWN)
        if (input.folder.startDate == null) return skipped(CheckNames.LONG_RUN, NO_START)
        val type = input.intent.planType
        if (!type.hasLongRuns) return result(CheckNames.LONG_RUN, true, "no long run in a $type plan")
        val violations = WorkoutClassifier.longRunShareViolations(plan, input.intent)
        val share = "long run above ${method.longRunMaxShare} of its week in weeks $violations"
        return when (val scope = input.scope) {
            VerificationScope.AfterCreate -> {
                // Weeks around recorded time away are left out, as rule 2 leaves them out (SPEC AC 223).
                val flagged = WorkoutClassifier.judgedLongRunWeeks(plan, input.intent)
                result(CheckNames.LONG_RUN, flagged.isEmpty(), "$share; beyond ${method.longRunExceptionAllowance} exceptions: $flagged")
            }
            is VerificationScope.AfterAccept -> {
                val limit = maxOf(scope.preEditLongRunFlagged, method.longRunExceptionAllowance)
                result(CheckNames.LONG_RUN, violations.size <= limit, "$share; ${violations.size} weeks, at most $limit allowed")
            }
        }
    }

    /**
     * The race workout falls on the goal race date (AC 22). The race is one with `race` in its name or a label, or a
     * RACE-kind workout with race-effort (M, T, I, R or sub-T) steps; the RACE kind alone would also take an easy run
     * that replaced the race on the goal date.
     */
    private fun raceDate(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): CheckResult {
        val raceDate = input.raceDate ?: return skipped(CheckNames.RACE_DATE, "no goal race date stored")
        if (input.folder.startDate == null) return skipped(CheckNames.RACE_DATE, NO_START)
        val races =
            plan.workouts.filter {
                WorkoutClassifier.isLabelledRace(it.workout) ||
                    (it.kind == WorkoutKind.RACE && it.zoneDistanceM.keys.any { zone -> zone in RACE_EFFORT_ZONES })
            }
        if (races.isEmpty()) return fail(CheckNames.RACE_DATE, "no race workout in the folder")
        val misdated =
            races
                .filter { it.date != raceDate }
                .map { "workout ${it.workout.id} '${it.workout.name}' on ${it.date}, goal race $raceDate" }
        return listResult(CheckNames.RACE_DATE, misdated, "race on $raceDate")
    }

    /**
     * For the applied plan, the WORKOUT events from today on match the folder's workouts from today on one-to-one by
     * (date, name) (AC 23). Days before the requested start date are not compared, so a plan day there is never
     * reported missing (SPEC AC 138).
     */
    private fun calendar(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): CheckResult {
        if (input.appliedPlan?.trainingPlanId != input.folder.id) return skipped(CheckNames.CALENDAR, "plan not applied")
        if (input.folder.startDate == null) return skipped(CheckNames.CALENDAR, NO_START)
        val events = input.futureEvents ?: return skipped(CheckNames.CALENDAR, "calendar events not read")
        val from = listOfNotNull(input.today, input.requestedStartDate).max()
        val expected =
            plan.workouts
                .filter { it.date >= from }
                .groupingBy { it.date to it.workout.name }
                .eachCount()
        val actual =
            events
                .filter { it.category == CalendarEvent.WORKOUT && it.date >= from && it.planFolderId == input.folder.id }
                .groupingBy { it.date to it.name }
                .eachCount()
        val problems =
            (expected.keys + actual.keys).sortedBy { it.first }.mapNotNull { key ->
                val want = expected[key] ?: 0
                val have = actual[key] ?: 0
                val what = "'${key.second}' on ${key.first}"
                when {
                    have < want -> "missing $what"
                    have > want && want == 0 -> "stale $what"
                    have > want -> "duplicate $what"
                    else -> null
                }
            }
        return listResult(CheckNames.CALENDAR, problems, "${expected.values.sum()} future workouts on the calendar")
    }

    /** FAIL when an accepted edit's written workout is not in the folder, so no check passes on nothing. */
    private fun missingTarget(
        name: String,
        targets: List<PlanWorkout>,
        input: VerificationInput,
    ): CheckResult? {
        val scope = input.scope as? VerificationScope.AfterAccept ?: return null
        return if (targets.isEmpty()) fail(name, "written workout ${scope.writtenWorkoutId} not in the folder") else null
    }

    /** PASS with [passDetail] when [problems] is empty, else FAIL listing them. */
    private fun listResult(
        name: String,
        problems: List<String>,
        passDetail: String,
    ) = if (problems.isEmpty()) result(name, true, passDetail) else fail(name, problems.joinToString("; "))

    private fun skipped(
        name: String,
        reason: String,
    ) = CheckResult(name, CheckStatus.SKIPPED, reason)

    private fun result(
        name: String,
        ok: Boolean,
        detail: String,
    ) = CheckResult(name, if (ok) CheckStatus.PASS else CheckStatus.FAIL, detail)

    private fun fail(
        name: String,
        detail: String,
    ) = CheckResult(name, CheckStatus.FAIL, detail)
}
