package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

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
     * [preEditStartDate] is the folder's start before the edit. [writtenWorkoutIds] are the workouts it wrote: one, or a
     * week card's.
     */
    data class AfterAccept(
        val writtenWorkoutIds: Set<Long>,
        val preEditLongRunFlagged: Int,
        val preEditStartDate: LocalDate?,
    ) : VerificationScope {
        constructor(writtenWorkoutId: Long, preEditLongRunFlagged: Int, preEditStartDate: LocalDate?) :
            this(setOf(writtenWorkoutId), preEditLongRunFlagged, preEditStartDate)
    }

    /**
     * A move or swap (move SPEC AC 97, 106): [preMoveLongRunFlagged] is the plan's raw violating-week count before it,
     * as [AfterAccept.preEditLongRunFlagged] is; [eventDates] are the dates the athlete's events were read back over,
     * and [movedDates], when given, the dates the move left or entered: only those are compared on the calendar. It
     * rewrites no steps, which `move-workout` checks follow a swapped session.
     */
    data class AfterMove(
        val preMoveLongRunFlagged: Int,
        val eventDates: ClosedRange<LocalDate>,
        val movedDates: Set<LocalDate> = emptySet(),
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
    /** The workouts the plan record lists as moved (move SPEC AC 106), which the id order leaves out. */
    val movedWorkoutIds: Set<Long> = emptySet(),
    /** The athlete's events the plan record maps to its workouts, event id to workout id (move SPEC AC 101, 134). */
    val movedEvents: Map<Long, Long> = emptyMap(),
    /** The deviations the plan record stores as accepted (move SPEC AC 110, 118, 127). */
    val acceptedDeviations: List<AcceptedDeviation> = emptyList(),
    /** The unit the plan is written in (QA-6), which its titles state distances in; miles for a plan stored without one. */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /** Whether the plan's volume counts its walks, as its record says ([AnalysedPlan.walksCounted], COR-1). */
    val walksCounted: Boolean = false,
    /**
     * The workouts the plan record lists as deleted (availability SPEC AC 112): no folder check counts one its folder
     * still holds.
     */
    val deletedWorkoutIds: Set<Long> = emptySet(),
    /** Comparable completed runs before the plan was built, in the method's distance or duration unit. */
    val runHistory: List<RunVolume> = emptyList(),
)

/**
 * A move's read-back (move SPEC AC 97–108): [base], the folder and, when [applied], the athlete's events over the moved
 * dates as read back; each moved slot and its event as expected; the slots this move wrote ([movedWorkoutIds]) and the
 * athlete's mapped events ([movedEvents]), added to [base]'s. [beforeWorkouts] and [beforeEvents] are the folder's
 * workouts and the athlete's events over the same dates as read before the move, when known: a check failing alike on
 * them failed before the move, so the move's report holds it as INFO.
 */
data class MoveVerificationInput(
    val base: VerificationInput,
    val expectedSlots: List<MoveExpectedSlot>,
    val expectedEvents: List<MoveExpectedEvent>,
    val applied: Boolean,
    val movedWorkoutIds: Set<Long>,
    val movedEvents: Map<Long, Long>,
    val beforeWorkouts: List<PlanWorkout>? = null,
    val beforeEvents: List<CalendarEvent>? = null,
)

/**
 * Moved slot [workoutId] as it should read back: on [expectedDay], holding the session named [name] and described
 * [description]; a swapped slot also with that session's steps, [doc] (null: not compared).
 */
data class MoveExpectedSlot(
    val workoutId: Long,
    val expectedDay: Int,
    val name: String,
    val description: String?,
    val doc: WorkoutDoc? = null,
)

/**
 * Moved event [eventId], holding slot [workoutId], as it should read back: a WORKOUT on [date] named [name] and described
 * [description], linked as it was sent ([expectedFolderId], [expectedPlanWorkoutId]).
 */
data class MoveExpectedEvent(
    val eventId: Long,
    val workoutId: Long,
    val expectedFolderId: Long?,
    val expectedPlanWorkoutId: Long?,
    val date: LocalDate,
    val name: String,
    val description: String?,
)

/**
 * One problem a failed check lists, by what identifies it rather than by its display text, which can hold any workout or
 * event name: the [check], the [date] and [name] it is about when it has them, and its [reason] (move C RR-2).
 */
private data class ProblemKey(
    val check: String,
    val date: LocalDate?,
    val name: String?,
    val reason: String,
)

/** A check's [result] with the [problems] its FAIL lists, which a move's report compares with the plan before it. */
private data class Checked(
    val result: CheckResult,
    val problems: Set<ProblemKey>,
) {
    companion object {
        /** [result], whose detail is one problem when it FAILs (no list joined from names). */
        fun of(result: CheckResult): Checked {
            val failed = result.status == CheckStatus.FAIL
            return Checked(result, if (failed) setOf(ProblemKey(result.name, null, null, result.detail)) else emptySet())
        }
    }
}

/** Checks a read-back folder against what was written, ported from `R/scripts/plan_check.py`. */
object PlanVerifier {
    private const val METHOD_UNKNOWN = "method unknown"
    private const val NO_START = "folder has no start date"

    // A move's step checks, left to move-workout: it writes only days, or swaps whole sessions.
    private const val NO_STEPS_WRITTEN = "a move writes no steps; move-workout checks the moved sessions"

    /** The detail of the calendar and move-event checks, skipped for a plan that is not applied (move SPEC AC 104). */
    const val NOT_APPLIED = "plan not applied"

    /** How a move's report starts the detail of a check that failed alike before the move, held as INFO. */
    const val PRE_EXISTING = "pre-existing: "

    // The checks a move's report compares with the plan as read before it. The move's own slot and event checks and the
    // workout count, which it never changes, are never held as pre-existing; the long-run check already compares with
    // the count before the move, and a move skips the step checks.
    private val BASELINED =
        setOf(
            CheckNames.START_ALIGNMENT,
            CheckNames.ID_ORDER,
            CheckNames.RACE_DATE,
            CheckNames.CALENDAR,
            CheckNames.DUPLICATE_EVENT,
            CheckNames.RUN_SPIKES,
        )

    /** The `event-link` detail when a moved event reads back without its plan link (move SPEC AC 101). */
    const val LINK_DROPPED = "plan link dropped; matched by event id"

    /** The end of the `move-workout` detail when a swapped slot's `workout_doc` did not follow its new description. */
    const val STEPS_DID_NOT_FOLLOW = "written but steps did not follow"

    private val RACE_EFFORT_ZONES = setOf(Zone.M, Zone.T, Zone.I, Zone.R, Zone.SUB_T)

    // The checks of the app's own plan rules; an external plan's structure still FAILs on every other check.
    private val RULE_CHECKS = setOf(CheckNames.TITLE, CheckNames.PACE_TARGET, CheckNames.LONG_RUN, CheckNames.RUN_SPIKES)

    /**
     * [plan] verified as it will be written, before any write: one new folder holding its workouts with ids ascending
     * by day, checked as after a create (SPEC AC 179).
     */
    fun preWrite(
        plan: GeneratedPlan,
        today: LocalDate,
    ): VerificationReport {
        val spec = plan.spec
        return preWrite(
            plan.previewFolder,
            plan.written(),
            spec.method,
            spec.startDate,
            spec.raceDate,
            today,
            plan.bands,
            plan.intent,
            spec.distanceUnit,
            runHistory = RunSpikeGuard.withPostRace(spec.basis.recentRuns, plan.intent, spec.method.volumeUnit),
        )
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
        runHistory: List<RunVolume> = emptyList(),
    ): VerificationReport =
        preWrite(
            plan.folder,
            plan.workouts.map { it.workout },
            plan.method,
            plan.requestedStartDate,
            raceDate,
            today,
            plan.bands,
            intent,
            plan.distanceUnit,
            plan.walksCounted,
            RunSpikeGuard.withPostRace(runHistory, intent, plan.method.volumeUnit),
        )

    private fun preWrite(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        requestedStartDate: LocalDate?,
        raceDate: LocalDate?,
        today: LocalDate,
        bands: MethodBands?,
        intent: PlanIntent,
        distanceUnit: DistanceUnit,
        walksCounted: Boolean = false,
        runHistory: List<RunVolume> = emptyList(),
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
                distanceUnit = distanceUnit,
                walksCounted = walksCounted,
                runHistory = runHistory,
            ),
        )

    fun verify(input: VerificationInput): VerificationReport =
        VerificationReport(folderChecks(input).map { it.result } + deviationChecks(input))

    /**
     * [input]'s move read back (move SPEC AC 98–108): the folder's checks, the moved slots' and events' checks, then one
     * per accepted deviation. A deviation never waives a move check. A folder check, or a duplicate event, failing only on
     * what already failed before the move ([MoveVerificationInput.beforeWorkouts]) is INFO, "pre-existing"; the move's
     * own slot and event checks always count.
     */
    fun verifyMove(input: MoveVerificationInput): VerificationReport {
        // The moved events are the folder's by their ids, whatever links they read back with (AC 101).
        val base =
            input.base.copy(
                movedWorkoutIds = input.base.movedWorkoutIds + input.movedWorkoutIds,
                movedEvents = input.base.movedEvents + input.movedEvents + input.expectedEvents.associate { it.eventId to it.workoutId },
            )
        val moveChecks =
            if (input.applied) {
                val events = base.futureEvents.orEmpty()
                listOf(
                    moveWorkout(base, input.expectedSlots),
                    moveEvent(events, input.expectedEvents),
                    eventLink(events, input.expectedEvents),
                ).map(Checked::of) + duplicateEvent(base, events)
            } else {
                (
                    listOf(moveWorkout(base, input.expectedSlots)) +
                        listOf(CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK, CheckNames.DUPLICATE_EVENT).map { skipped(it, NOT_APPLIED) }
                ).map(Checked::of)
            }
        val baseline =
            input.beforeWorkouts
                ?.let { workouts ->
                    val before = base.copy(workouts = workouts, futureEvents = input.beforeEvents)
                    val events = listOfNotNull(duplicateEvent(before, input.beforeEvents.orEmpty()).takeIf { input.applied })
                    (folderChecks(before) + events)
                        .filter { it.result.status == CheckStatus.FAIL }
                        .associate { it.result.name to it.problems }
                }.orEmpty()
        val preExisting = { checked: Checked ->
            val check = checked.result
            val before = baseline[check.name]
            if (check.status == CheckStatus.FAIL && check.name in BASELINED && before != null && before.containsAll(checked.problems)) {
                check.copy(status = CheckStatus.INFO, detail = PRE_EXISTING + check.detail)
            } else {
                check
            }
        }
        return VerificationReport((folderChecks(base) + moveChecks).map(preExisting) + deviationChecks(base))
    }

    /** Each moved slot reads back by id on its day, holding its session, and a swapped one with its steps (AC 98). */
    private fun moveWorkout(
        input: VerificationInput,
        slots: List<MoveExpectedSlot>,
    ): CheckResult {
        val byId = input.workouts.associateBy { it.id }
        val wrong =
            slots.filterNot { s ->
                val back = byId[s.workoutId]
                back != null && back.day == s.expectedDay && back.name == s.name && back.description == s.description
            }
        val unfollowed = slots.filter { s -> s !in wrong && s.doc != null && byId[s.workoutId]?.doc != s.doc }
        return when {
            wrong.isNotEmpty() ->
                fail(
                    CheckNames.MOVE_WORKOUT,
                    "workout ${wrong.joinToString { it.workoutId.toString() }} reads back otherwise",
                )
            unfollowed.isNotEmpty() ->
                fail(CheckNames.MOVE_WORKOUT, "workout ${unfollowed.joinToString { it.workoutId.toString() }} $STEPS_DID_NOT_FOLLOW")
            else -> result(CheckNames.MOVE_WORKOUT, true, "every moved slot reads back as written")
        }
    }

    /** Each moved event reads back by id, a WORKOUT on its slot's date holding its session (AC 99). */
    private fun moveEvent(
        events: List<CalendarEvent>,
        expected: List<MoveExpectedEvent>,
    ): CheckResult {
        val byId = events.associateBy { it.id }
        val misplaced =
            expected.filterNot { e ->
                val back = byId[e.eventId]
                back != null &&
                    back.category == CalendarEvent.WORKOUT &&
                    back.date == e.date &&
                    back.name == e.name &&
                    back.description == e.description
            }
        return listResult(
            CheckNames.MOVE_EVENT,
            misplaced.map { "event ${it.eventId} reads back otherwise" },
            "every moved event reads back on its date with its session",
        )
    }

    /**
     * Each moved event keeps the plan link sent (AC 100): one linked to another folder or workout FAILs (AC 102), one read
     * back without a link is INFO, matched by its id (AC 101), and one not read back FAILs.
     */
    private fun eventLink(
        events: List<CalendarEvent>,
        expected: List<MoveExpectedEvent>,
    ): CheckResult {
        val byId = events.associateBy { it.id }
        val read = expected.mapNotNull { e -> byId[e.eventId]?.let { e to it } }
        val relinked =
            read.filter { (e, back) ->
                back.planFolderId != null &&
                    back.planWorkoutId != null &&
                    (back.planFolderId != e.expectedFolderId || back.planWorkoutId != e.expectedPlanWorkoutId)
            }
        return when {
            relinked.isNotEmpty() ->
                fail(
                    CheckNames.EVENT_LINK,
                    "event ${relinked.joinToString { it.first.eventId.toString() }} links elsewhere",
                )
            read.any { (_, back) -> back.planFolderId == null || back.planWorkoutId == null } ->
                CheckResult(CheckNames.EVENT_LINK, CheckStatus.INFO, LINK_DROPPED)
            read.size < expected.size -> fail(CheckNames.EVENT_LINK, "a moved event did not read back")
            else -> result(CheckNames.EVENT_LINK, true, "every moved event keeps its plan link")
        }
    }

    /**
     * No plan workout has more than one WORKOUT event among [events], found by its plan link or the plan record's map; an
     * event found both ways counts once (AC 103).
     */
    private fun duplicateEvent(
        input: VerificationInput,
        events: List<CalendarEvent>,
    ): Checked {
        val duplicates =
            events
                .filter { it.category == CalendarEvent.WORKOUT }
                .mapNotNull { e -> planWorkoutOf(e, input)?.let { it to e.id } }
                .distinct()
                .groupBy({ it.first }, { it.second })
                .filterValues { it.size > 1 }
                .map { (workoutId, ids) ->
                    val text = "workout $workoutId has events ${ids.joinToString()}"
                    ProblemKey(CheckNames.DUPLICATE_EVENT, null, null, text) to text
                }
        return keyedListResult(CheckNames.DUPLICATE_EVENT, duplicates, "one event for each plan workout read back")
    }

    /** The folder's workout [event] holds: by its plan link to the folder, else by the plan record's map (AC 101, 134). */
    private fun planWorkoutOf(
        event: CalendarEvent,
        input: VerificationInput,
    ): Long? = event.planWorkoutId?.takeIf { event.planFolderId == input.folder.id } ?: input.movedEvents[event.id]

    /**
     * One INFO check for each deviation the plan record stores (move SPEC AC 118, 119), with its workout's date, its label
     * and its reason; one a workout of which is on another date now says it has lapsed (AC 126).
     */
    private fun deviationChecks(input: VerificationInput): List<CheckResult> {
        val start = input.folder.startDate
        val dates = input.workouts.associate { it.id to start?.plus(it.day, DateTimeUnit.DAY) }
        return input.acceptedDeviations.map { d ->
            val away =
                d.involved.entries
                    .sortedBy { it.key != d.workoutId }
                    .firstOrNull { (id, date) -> dates[id] != date }
                    ?.key
            val lapsed = if (away == null) "" else " (lapsed: workout $away is on another date)"
            CheckResult(
                CheckNames.ACCEPTED_DEVIATION,
                CheckStatus.INFO,
                "workout ${d.workoutId} on ${d.date}: ${d.label} — ${d.reason}$lapsed",
            )
        }
    }

    /** The checks of the folder itself (AC 13), an external plan's rule checks as INFO. */
    private fun folderChecks(input: VerificationInput): List<Checked> {
        val workouts = input.workouts.filter { it.folderId == input.folder.id && it.id !in input.deletedWorkoutIds }
        val scope = input.scope
        val targets = if (scope is VerificationScope.AfterAccept) workouts.filter { it.id in scope.writtenWorkoutIds } else workouts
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
                    input.distanceUnit,
                    input.walksCounted,
                )
            } else {
                WorkoutClassifier.classify(
                    input.folder,
                    workouts,
                    method,
                    input.raceDate,
                    requestedStartDate = input.requestedStartDate,
                    external = input.external,
                    distanceUnit = input.distanceUnit,
                    walksCounted = input.walksCounted,
                )
            }
        val steps =
            if (scope is VerificationScope.AfterMove) {
                listOf(CheckNames.TITLE, CheckNames.DURATION, CheckNames.PACE_TARGET).map { skipped(it, NO_STEPS_WRITTEN) }
            } else {
                listOf(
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
                )
            }
        val checks =
            (
                listOf(
                    workoutCount(workouts, input.expectedWorkoutCount),
                    startAlignment(input),
                    idOrder(workouts, input.movedWorkoutIds),
                ) +
                    steps +
                    longRun(plan, input)
            ).map(Checked::of) + runSpikes(plan, input) + raceDate(plan, input) + calendar(plan, input)
        return if (input.external) checks.map(::asInfoWhenRule) else checks
    }

    private fun asInfoWhenRule(checked: Checked): Checked {
        val check = checked.result
        val rule = check.status == CheckStatus.FAIL && check.name in RULE_CHECKS
        return if (rule) Checked.of(check.copy(status = CheckStatus.INFO)) else checked
    }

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

    /**
     * Workouts later in the plan never have smaller ids than earlier ones (AC 17), leaving out the [moved] ones, which a
     * move dated as it did (move SPEC AC 106–108).
     */
    private fun idOrder(
        workouts: List<PlanWorkout>,
        moved: Set<Long>,
    ): CheckResult {
        val ordered = workouts.filter { it.id !in moved }
        // The largest-id workout on any earlier day.
        var largestEarlier: PlanWorkout? = null
        val byDay = ordered.groupBy { it.day }
        for (day in byDay.keys.sorted()) {
            val sameDay = byDay.getValue(day)
            largestEarlier?.let { earlier ->
                sameDay.firstOrNull { it.id < earlier.id }?.let {
                    val detail = "workout ${it.id} on day ${it.day} has a smaller id than workout ${earlier.id} on day ${earlier.day}"
                    return fail(CheckNames.ID_ORDER, detail)
                }
            }
            largestEarlier = (sameDay + listOfNotNull(largestEarlier)).maxBy { it.id }
        }
        val left = workouts.map { it.id }.filter { it in moved }
        val leftOut = if (left.isEmpty()) "" else "; moved workouts ${left.joinToString()} left out"
        return result(CheckNames.ID_ORDER, true, "ids ascend with day across ${ordered.size} workouts$leftOut")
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
                val doc = w.doc ?: return@mapNotNull null
                val derived = TitleDeriver.derive(doc, null, method.titleStyle, input.distanceUnit)
                if (w.name == derived) return@mapNotNull null
                "workout ${w.id} '${w.name}' derives '$derived'"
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
                val failing = leaves.filter { !ok(it) }
                if (failing.isEmpty()) return@mapNotNull null
                // A pace target intervals.icu returned in units this cannot read is named, never a target silently gone.
                val unread = failing.mapNotNull { it.unreadPaceUnits }.distinct()
                val units = if (unread.isEmpty()) "" else " (pace target in units not understood: ${unread.joinToString { "\"$it\"" }})"
                "workout ${w.id} has ${failing.size} steps with $problem$units"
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
        // The over-share weeks the check blames, and how many of them may stand without an accepted deviation.
        val (failing, allowed, check) =
            when (val scope = input.scope) {
                VerificationScope.AfterCreate -> {
                    // Weeks around recorded time away are left out, as rule 2 leaves them out (SPEC AC 223).
                    val flagged = WorkoutClassifier.judgedLongRunWeeks(plan, input.intent)
                    Triple(
                        flagged,
                        0,
                        result(
                            CheckNames.LONG_RUN,
                            flagged.isEmpty(),
                            "$share; beyond ${method.longRunExceptionAllowance} exceptions: $flagged",
                        ),
                    )
                }
                is VerificationScope.AfterAccept -> withinCount(violations, scope.preEditLongRunFlagged, method, share)
                is VerificationScope.AfterMove -> withinCount(violations, scope.preMoveLongRunFlagged, method, share)
            }
        return if (check.status == CheckStatus.FAIL) acknowledged(check, failing, allowed, plan, input) else check
    }

    /**
     * PASS when [violations] number no more than the larger of [before], the count before the write, and the allowance:
     * the weeks, that limit and the check.
     */
    private fun withinCount(
        violations: List<Int>,
        before: Int,
        method: TrainingMethod,
        share: String,
    ): Triple<List<Int>, Int, CheckResult> {
        val limit = maxOf(before, method.longRunExceptionAllowance)
        return Triple(
            violations,
            limit,
            result(CheckNames.LONG_RUN, violations.size <= limit, "$share; ${violations.size} weeks, at most $limit allowed"),
        )
    }

    /**
     * The single-run spike guard (DOMAIN "Single-run spike guard"): each run, in date order, within 1.3 times the longest
     * of [VerificationInput.runHistory] and the plan's runs in the 30 days before it. An easy or long run over it FAILs; a
     * session or race over it, which the rules only advise on, is INFO. Each week holding an easy or long run over it is
     * one problem, as a move's check finds a rule broken per week ([MoveCheck]), so a move that leaves no other week over
     * it finds those pre-existing.
     */
    private fun runSpikes(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): Checked {
        val history = input.runHistory.toMutableList()
        val violations =
            plan.workouts.sortedBy { it.date }.mapNotNull { run ->
                val cap = RunSpikeGuard.limit(run.date, history)
                val violation =
                    cap?.takeIf { run.volume > it + VolumeMath.VOLUME_EPSILON }?.let {
                        run to
                            "${run.workout.name} on ${formatShortDate(run.date)} is " +
                            "${formatVolume(plan.method, run.volume, plan.distanceUnit)}, over the " +
                            "${formatVolume(plan.method, it, plan.distanceUnit)} 1.3× limit."
                    }
                if (run.volume > VolumeMath.VOLUME_EPSILON) history += RunVolume(run.date, run.volume)
                violation
            }
        val hard = violations.filterNot { (run, _) -> run.kind == WorkoutKind.QUALITY || run.kind == WorkoutKind.RACE }
        val detail =
            violations.map { it.second }.ifEmpty { listOf("No run spikes over 1.3× the past 30 days' longest.") }.joinToString("; ")
        val result =
            CheckResult(
                CheckNames.RUN_SPIKES,
                when {
                    hard.isNotEmpty() -> CheckStatus.FAIL
                    violations.isNotEmpty() -> CheckStatus.INFO
                    else -> CheckStatus.PASS
                },
                detail,
            )
        return Checked(
            result,
            hard
                .map { (run, _) ->
                    ProblemKey(CheckNames.RUN_SPIKES, mondayOnOrBefore(run.date), null, SPIKE_PROBLEM)
                }.toSet(),
        )
    }

    // The problem a week with a run over its spike limit has ([runSpikes]).
    private const val SPIKE_PROBLEM = "a run over 1.3× the past 30 days' longest"

    /**
     * The failed long-run [check] as INFO, with the reasons given, when no more than [allowed] of its [failing] weeks hold
     * no workout an accepted long-run-share deviation that applies covers (move SPEC AC 127): after a create, every
     * flagged week needs one; after an accept or a move, the weeks left without one must fit the weeks the check already
     * allows over the share: the method's exceptions, or as many as the plan held before the write. Else as it is (AC 128).
     */
    private fun acknowledged(
        check: CheckResult,
        failing: List<Int>,
        allowed: Int,
        plan: AnalysedPlan,
        input: VerificationInput,
    ): CheckResult {
        val label = Rule.R2.checkName
        val accepted = PlanDeviations.live(input.acceptedDeviations, plan).filter { it.label == label }
        val weeks = plan.workouts.associate { it.workout.id to it.weekIndex }
        val weeksOf = { d: AcceptedDeviation -> d.covered.mapNotNull(weeks::get).toSet() }
        val acceptedWeeks = accepted.flatMap(weeksOf).toSet() intersect failing.toSet()
        if (acceptedWeeks.isEmpty() || failing.count { it !in acceptedWeeks } > allowed) return check
        val reasons = accepted.filter { d -> weeksOf(d).any { it in acceptedWeeks } }.joinToString("; ") { it.reason }
        return check.copy(status = CheckStatus.INFO, detail = "${check.detail}; accepted deviation: $reasons")
    }

    /**
     * The race workout falls on the goal race date (AC 22). The race is one with `race` in its name or a label, or a
     * RACE-kind workout with race-effort (M, T, I, R or sub-T) steps; the RACE kind alone would also take an easy run
     * that replaced the race on the goal date.
     */
    private fun raceDate(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): Checked {
        val raceDate = input.raceDate ?: return Checked.of(skipped(CheckNames.RACE_DATE, "no goal race date stored"))
        if (input.folder.startDate == null) return Checked.of(skipped(CheckNames.RACE_DATE, NO_START))
        val races =
            plan.workouts.filter {
                WorkoutClassifier.isLabelledRace(it.workout) ||
                    (it.kind == WorkoutKind.RACE && it.zoneDistanceM.keys.any { zone -> zone in RACE_EFFORT_ZONES })
            }
        if (races.isEmpty()) return Checked.of(fail(CheckNames.RACE_DATE, "no race workout in the folder"))
        val misdated =
            races
                .filter { it.date != raceDate }
                .map {
                    val key =
                        ProblemKey(
                            CheckNames.RACE_DATE,
                            it.date,
                            it.workout.name,
                            "workout ${it.workout.id}, goal race $raceDate",
                        )
                    key to "workout ${it.workout.id} '${it.workout.name}' on ${it.date}, goal race $raceDate"
                }
        return keyedListResult(CheckNames.RACE_DATE, misdated, "race on $raceDate")
    }

    /**
     * For the applied plan, the WORKOUT events from today on match the folder's workouts from today on one-to-one by
     * (date, name) (AC 23), an event the plan record maps to one of them counted as the folder's (move SPEC AC 134). Days
     * before the requested start date are not compared, so a plan day there is never reported missing (SPEC AC 138), nor
     * after a move, days its events were not read on or that it did not leave or enter.
     */
    private fun calendar(
        plan: AnalysedPlan,
        input: VerificationInput,
    ): Checked {
        if (input.appliedPlan?.trainingPlanId != input.folder.id) return Checked.of(skipped(CheckNames.CALENDAR, NOT_APPLIED))
        if (input.folder.startDate == null) return Checked.of(skipped(CheckNames.CALENDAR, NO_START))
        val events = input.futureEvents ?: return Checked.of(skipped(CheckNames.CALENDAR, "calendar events not read"))
        val move = input.scope as? VerificationScope.AfterMove
        val read = move?.eventDates
        val moved = move?.movedDates.orEmpty()
        val from = listOfNotNull(input.today, input.requestedStartDate, read?.start).max()
        val compared = { date: LocalDate ->
            date >= from && (read == null || date <= read.endInclusive) && (moved.isEmpty() || date in moved)
        }
        val expected =
            plan.workouts
                .filter { compared(it.date) }
                .groupingBy { it.date to it.workout.name }
                .eachCount()
        val actual =
            events
                .filter {
                    it.category == CalendarEvent.WORKOUT &&
                        compared(it.date) &&
                        (it.planFolderId == input.folder.id || it.id in input.movedEvents)
                }.groupingBy { it.date to it.name }
                .eachCount()
        val problems =
            (expected.keys + actual.keys).sortedBy { it.first }.mapNotNull { key ->
                val want = expected[key] ?: 0
                val have = actual[key] ?: 0
                val reason =
                    when {
                        have < want -> "missing"
                        have > want && want == 0 -> "stale"
                        have > want -> "duplicate"
                        else -> null
                    }
                reason?.let { ProblemKey(CheckNames.CALENDAR, key.first, key.second, it) to "$it '${key.second}' on ${key.first}" }
            }
        return keyedListResult(CheckNames.CALENDAR, problems, "${expected.values.sum()} future workouts on the calendar")
    }

    /** FAIL when any workout an Accept wrote is not in the folder, so no check passes on what is missing. */
    private fun missingTarget(
        name: String,
        targets: List<PlanWorkout>,
        input: VerificationInput,
    ): CheckResult? {
        val scope = input.scope as? VerificationScope.AfterAccept ?: return null
        val missing = scope.writtenWorkoutIds - targets.map { it.id }.toSet()
        return if (missing.isNotEmpty()) fail(name, "written workout ${missing.sorted().joinToString()} not in the folder") else null
    }

    /** PASS with [passDetail] when [problems] is empty, else FAIL listing them. */
    private fun listResult(
        name: String,
        problems: List<String>,
        passDetail: String,
    ) = if (problems.isEmpty()) result(name, true, passDetail) else fail(name, problems.joinToString("; "))

    /** [listResult] of [problems]' texts, each carried with its key so it is compared by what it is, not by its text. */
    private fun keyedListResult(
        name: String,
        problems: List<Pair<ProblemKey, String>>,
        passDetail: String,
    ) = Checked(listResult(name, problems.map { it.second }, passDetail), problems.map { it.first }.toSet())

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
