package com.runningcoach.domain

import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * What moving plan workout [sourceWorkoutId] of [plan] to [destination] is checked against (move SPEC AC 30–64): the
 * athlete's [today], whether their time zone is known ([timeZoneValid]) and whether they have completed a run today
 * ([completedRunToday]); their SICK, INJURED and HOLIDAY spans and away periods ([calendarSpans]) and their RACE_A,
 * RACE_B and RACE_C events ([raceEvents]); the plan's [raceDate], stored [intent] and whether its record is [external];
 * and what its rule-table checks hold it to: [runsPerWeek], the [effectiveCeiling] and the progression [basis] (the
 * stored one for a generated plan, the athlete's for an external one).
 */
data class MoveCheckInput(
    val plan: AnalysedPlan,
    val sourceWorkoutId: Long,
    val destination: LocalDate,
    val today: LocalDate,
    val timeZoneValid: Boolean,
    val completedRunToday: Boolean,
    val calendarSpans: List<CalendarSpan>,
    val raceEvents: List<CalendarEvent>,
    val raceDate: LocalDate?,
    val intent: PlanIntent,
    val external: Boolean,
    val runsPerWeek: Int,
    val effectiveCeiling: Double?,
    val basis: ProgressionBasis,
)

/**
 * One moved session: workout [workoutId]'s session, titled [title], moves from [from] into slot [receivingWorkoutId]
 * on [to]. A move's session stays in its own slot; a swap's two sessions exchange slots.
 */
data class MoveChange(
    val workoutId: Long,
    val receivingWorkoutId: Long,
    val title: String,
    val from: LocalDate,
    val to: LocalDate,
)

/**
 * A rule the move breaks, which an accepted deviation may override: its [label], a one-line [reason], for a rule-table
 * violation the Monday of its week and the workouts its rule's findings there are about ([targets], each on its date in
 * the moved plan), and the receiving slots ([MoveChange.receivingWorkoutId]) of the moved sessions it concerns, whose
 * records store it once accepted (AC 110, 111). Its warning tag says the [problem]: for a rule-table violation, whose
 * label is the rule's check name, what fails it (user feedback 2026-12-05); else the label.
 */
data class MoveViolation(
    val label: String,
    val reason: String,
    val weekMonday: LocalDate? = null,
    val workoutIds: Set<Long> = emptySet(),
    val targets: Map<Long, LocalDate> = emptyMap(),
    val problem: String = label,
)

/**
 * The planned volume of the Monday–Sunday week starting [monday], in the plan method's unit, [before] and [after] the
 * move: the calendar week the rule-table violations are keyed by, also for a folder that starts on another weekday.
 */
data class MoveWeekVolume(
    val monday: LocalDate,
    val before: Double,
    val after: Double,
)

/**
 * A move's verdict: the plan as it would be ([resultingPlan], null when the move cannot be laid out), each moved
 * session, the [hardBlocks] that forbid it whatever is accepted, the [violations] an accepted deviation may override, and
 * the volume of each week a moved session leaves or enters.
 */
data class MoveCheckResult(
    val resultingPlan: AnalysedPlan?,
    val changes: List<MoveChange>,
    val hardBlocks: List<String>,
    val violations: List<MoveViolation>,
    val weekVolumes: List<MoveWeekVolume>,
)

/**
 * Checks a move of one plan workout to another date, or its swap with the one workout already there, before anything is
 * written (move SPEC AC 30–64). Pure: the caller reads every input, including today.
 */
object MoveCheck {
    const val RACE_FIXED = "The race is fixed."
    const val RAN_TODAY = "You've already run today; today's workout stays."
    const val NO_TIME_ZONE = "Set your time zone in intervals.icu to move workouts."
    const val PAST = "Dates before today can't be changed."

    /**
     * A rule-table violation's line under its tag (QA-22): the week it is in, then the figures behind it, the first clause
     * of each of its findings' [reasons] (at most [MAX_REASONS]); a reason that names its week stands alone, and a finding
     * on the plan as a whole is "Across the plan's weeks".
     */
    internal fun violationLine(
        monday: LocalDate?,
        reasons: List<String>,
    ): String = moveViolationLine(monday?.toKotlinLocalDate(), reasons)

    private const val CROWDED = "That day has more than one workout; choose another day."
    internal const val NOT_IN_PLAN = "That workout is not in this plan."
    private const val NO_START = "This plan's folder has no start date."
    private const val SAME_DAY = "The workout is already on that day."

    const val UNAVAILABLE_DAY = MoveLabels.UNAVAILABLE_DAY
    const val LIMITED_DAY = MoveLabels.LIMITED_DAY
    private const val BACK_TO_BACK = "Back-to-back hard days"
    private const val DOWN_WEEK = "Down week"
    const val RACE_TAPER = MoveLabels.RACE_TAPER

    // How an away period without a note is named.
    private const val AWAY_NAME = "Away"

    fun check(input: MoveCheckInput): MoveCheckResult {
        // Without the athlete's own date, neither today nor the past is known.
        if (!input.timeZoneValid) return blocked(NO_TIME_ZONE)
        val start =
            input.plan.folder.startDate
                ?.toJavaLocalDate() ?: return blocked(NO_START)
        // Both plans are classified alike, so only the move separates their findings.
        val current = reclassify(input.plan, input.plan.workouts.map { it.workout }, input.raceDate, input.external)
        val source = current.workouts.firstOrNull { it.workout.id == input.sourceWorkoutId } ?: return blocked(NOT_IN_PLAN)
        val destination = input.destination
        if (destination.toKotlinLocalDate() == source.date) return blocked(SAME_DAY)
        val raceDay = input.raceDate?.takeIf { input.intent.planType.hasRace }
        val holders = current.workouts.filter { it.date == destination.toKotlinLocalDate() }
        val blocks = hardBlocks(input, current, source, holders, raceDay)
        if (holders.size > 1) return MoveCheckResult(null, emptyList(), blocks, emptyList(), emptyList())
        val partner = holders.singleOrNull()

        val (workouts, changes) = laidOut(current, source, partner, destination)
        val moved = reclassify(input.plan, workouts, input.raceDate, input.external)
        val sessions = changes.map { change -> moved.workouts.single { it.workout.id == change.receivingWorkoutId } }
        val violations =
            sessions.flatMap {
                availability(input, moved, it) + downWeek(input, start, it) + taper(moved.method, it, raceDay, input.intent.raceWeek)
            } +
                spacing(moved, sessions) +
                ruleTable(input, current, moved, sessions)
        // Calendar Monday weeks, as the rule-table violations are keyed, whatever weekday the folder starts on.
        val mondays =
            changes
                .flatMap { listOf(it.from, it.to) }
                .map(::mondayOnOrBefore)
                .distinct()
                .sorted()
        return MoveCheckResult(
            resultingPlan = moved,
            changes = changes,
            hardBlocks = blocks,
            violations = violations,
            weekVolumes = mondays.map { MoveWeekVolume(it, current.volumeInWeekOf(it), moved.volumeInWeekOf(it)) },
        )
    }

    /**
     * The days [plan], which holds a workout, may hold one on (AC 13, 32–34): from its requested start, else its first
     * workout, through [raceDay], a Race plan's race, else its last workout.
     */
    fun planRange(
        plan: AnalysedPlan,
        raceDay: LocalDate?,
    ): ClosedRange<LocalDate> =
        (
            plan.requestedStartDate?.toJavaLocalDate() ?: plan.workouts
                .minOf {
                    it.date
                }.toJavaLocalDate()
        )..(raceDay ?: plan.workouts.maxOf { it.date }.toJavaLocalDate())

    /** The planned volume of the Monday–Sunday week starting [monday]. */
    internal fun AnalysedPlan.volumeInWeekOf(monday: LocalDate): Double =
        workouts.filter { mondayOnOrBefore(it.date) == monday.toKotlinLocalDate() }.sumOf { it.volume }

    private fun blocked(block: String) = MoveCheckResult(null, emptyList(), listOf(block), emptyList(), emptyList())

    /**
     * The absolute limits (AC 30–38): the past, the plan's range from its requested start (else first workout) to its race
     * (else last workout), the race and race days, a day already holding two workouts, and today once the athlete has run.
     */
    private fun hardBlocks(
        input: MoveCheckInput,
        plan: AnalysedPlan,
        source: ClassifiedWorkout,
        holders: List<ClassifiedWorkout>,
        raceDay: LocalDate?,
    ): List<String> {
        val destination = input.destination
        val today = input.today
        val range = planRange(plan, raceDay)
        val first = range.start
        val last = range.endInclusive
        return buildList {
            if (source.date < today.toKotlinLocalDate() || destination < today) add(PAST)
            if (destination < first) add("Before the plan's start (${formatDisplayDate(first)})")
            if (destination > last) add("After the plan's end (${formatDisplayDate(last)})")
            if (destination == raceDay || (holders + source).any { it.kind == WorkoutKind.RACE }) add(RACE_FIXED)
            input.raceEvents.filter { destination.toKotlinLocalDate() in it.date..it.lastDate }.forEach { add("Race day (${it.name})") }
            if (holders.size > 1) add(CROWDED)
            if (input.completedRunToday && (source.date == today.toKotlinLocalDate() || destination == today)) add(RAN_TODAY)
        }
    }

    /**
     * [plan]'s workouts with [source]'s session on [destination], and each session moved: a move changes [source]'s day;
     * a swap with [partner] keeps both slots' ids and days and exchanges their sessions (REQUEST decision 2).
     */
    private fun laidOut(
        plan: AnalysedPlan,
        source: ClassifiedWorkout,
        partner: ClassifiedWorkout?,
        destination: LocalDate,
    ): Pair<List<PlanWorkout>, List<MoveChange>> {
        val s = source.workout
        if (partner == null) {
            val day = s.day + ChronoUnit.DAYS.between(source.date.toJavaLocalDate(), destination).toInt()
            return plan.workouts.map { if (it === source) s.copy(day = day) else it.workout } to
                listOf(MoveChange(s.id, s.id, s.name, source.date.toJavaLocalDate(), destination))
        }
        val p = partner.workout
        val workouts =
            plan.workouts.map {
                when {
                    it === source -> s.holding(p)
                    it === partner -> p.holding(s)
                    else -> it.workout
                }
            }
        return workouts to
            listOf(
                MoveChange(s.id, p.id, s.name, source.date.toJavaLocalDate(), destination),
                MoveChange(p.id, s.id, p.name, destination, source.date.toJavaLocalDate()),
            )
    }

    /** This slot holding [other]'s session: its name, description and steps. */
    private fun PlanWorkout.holding(other: PlanWorkout): PlanWorkout =
        copy(name = other.name, description = other.description, doc = other.doc)

    /**
     * [workouts] classified as [plan] was: its method, bands or paces, requested start, unit and measure, as an [external]
     * plan or not.
     */
    internal fun reclassify(
        plan: AnalysedPlan,
        workouts: List<PlanWorkout>,
        raceDate: LocalDate?,
        external: Boolean,
    ): AnalysedPlan {
        val bands = plan.bands
        return if (bands != null) {
            WorkoutClassifier.classify(
                plan.folder,
                workouts,
                plan.method,
                bands,
                raceDate?.toKotlinLocalDate(),
                plan.requestedStartDate,
                external,
                plan.distanceUnit,
                plan.walksCounted,
            )
        } else {
            WorkoutClassifier.classify(
                plan.folder,
                workouts,
                plan.method,
                raceDate?.toKotlinLocalDate(),
                plan.paces,
                plan.requestedStartDate,
                external,
                plan.distanceUnit,
                plan.walksCounted,
            )
        }
    }

    /**
     * The availability of moved [session]'s date (AC 39–44), resolved as the plan logic resolves it: any run on an
     * UNAVAILABLE day; on a LIMITED day (a dated span, or for a generated plan a stored limited weekday) a long run or
     * session, or an easy run over the day's cap converted into the method's unit as the generator converts it.
     */
    private fun availability(
        input: MoveCheckInput,
        plan: AnalysedPlan,
        session: ClassifiedWorkout,
    ): List<MoveViolation> {
        val date = session.date.toJavaLocalDate()
        val title = session.workout.name
        val day = Availabilities.resolve(input.calendarSpans, date.toKotlinLocalDate())
        if (day.availability == Availability.UNAVAILABLE) {
            val span =
                EventSpans.covering(input.calendarSpans, date.toKotlinLocalDate()).first {
                    it.effectiveAvailability ==
                        Availability.UNAVAILABLE
                }
            val name = if (span.kind == SpanKind.AWAY) span.note ?: AWAY_NAME else span.name
            return listOf(
                MoveViolation(UNAVAILABLE_DAY, "$title on ${formatDisplayDate(date)}, in $name", workoutIds = setOf(session.workout.id)),
            )
        }
        val weekdays = if (input.external) emptyMap() else input.intent.limitedWeekdays
        val weekdayLimited = date.toKotlinLocalDate().dayOfWeek in weekdays
        if (day.availability != Availability.LIMITED && !weekdayLimited) return emptyList()
        val capSec = listOfNotNull(day.capSec, weekdays[date.toKotlinLocalDate().dayOfWeek]).minOrNull()
        val reason =
            when (session.kind) {
                WorkoutKind.QUALITY, WorkoutKind.LONG -> "$title on ${formatDisplayDate(date)}, a limited day"
                WorkoutKind.EASY -> {
                    val cap = capSec?.let { capVolume(plan, it) }
                    when {
                        capSec == null -> null
                        // A distance plan with no easy pace has no way to size the cap, so the run is not shown to fit it.
                        cap == null -> "$title on ${formatDisplayDate(date)}, a limited day whose cap it cannot be sized against"
                        session.volume > cap + VOLUME_EPSILON ->
                            "$title on ${formatDisplayDate(date)} is over the limited day's " +
                                "${formatVolume(plan.method, cap, plan.distanceUnit)} cap"
                        else -> null
                    }
                }
                WorkoutKind.RACE -> null
            }
        return listOfNotNull(reason?.let { MoveViolation(LIMITED_DAY, it, workoutIds = setOf(session.workout.id)) })
    }

    /** A limited day's [capSec] in [plan]'s unit, as [ProgressionRule.capVolume] sizes it; null for distance without an easy pace. */
    private fun capVolume(
        plan: AnalysedPlan,
        capSec: Int,
    ): Double? {
        val unit = plan.method.volumeUnit
        val eSlow = (plan.bands?.e ?: plan.paces[Zone.E])?.slowSecPerMi
        if (unit == VolumeUnit.DISTANCE_M && eSlow == null) return null
        return ProgressionRule.capVolume(capSec, unit, eSlow ?: 0.0, plan.distanceUnit) *
            ProgressionRule.roundingUnit(unit, plan.distanceUnit)
    }

    /** A session moved into a down week the generated plan's record names (AC 52); an external plan has none (AC 63). */
    private fun downWeek(
        input: MoveCheckInput,
        start: LocalDate,
        session: ClassifiedWorkout,
    ): List<MoveViolation> {
        if (input.external || session.kind != WorkoutKind.QUALITY || session.weekIndex !in input.intent.downWeekIndexes) return emptyList()
        val monday = start.plusWeeks(session.weekIndex.toLong())
        return listOf(
            MoveViolation(
                DOWN_WEEK,
                "${session.workout.name} in the down week of ${formatDisplayDate(monday)}",
                workoutIds = setOf(session.workout.id),
            ),
        )
    }

    /** A long run or session moved inside its window before the race (AC 53–55, [HardDays.raceWindow]), as AwayRule's `fits` judges it. */
    private fun taper(
        method: TrainingMethod,
        session: ClassifiedWorkout,
        raceDay: LocalDate?,
        raceWeek: RaceWeekShape?,
    ): List<MoveViolation> {
        val race = raceDay ?: return emptyList()
        val window = HardDays.raceWindow(method, session.kind, raceWeek) ?: return emptyList()
        if (!HardDays.inRaceWindow(
                method,
                session.kind,
                session.date,
                race.toKotlinLocalDate(),
                raceWeek,
            )
        ) {
            return emptyList()
        }
        val days = ChronoUnit.DAYS.between(session.date.toJavaLocalDate(), race)
        return listOf(
            MoveViolation(
                RACE_TAPER,
                "${session.workout.name} on ${formatDisplayDate(
                    session.date.toJavaLocalDate(),
                )}, ${countOf(days, "day")} before the race " +
                    "(none within ${countOf(window, "day")})",
                workoutIds = setOf(session.workout.id),
            ),
        )
    }

    /**
     * Each long run or session next to another one, only where one of the pair is a moved session (AC 45–50): the same
     * rule as AwayRule's `fits` ([HardDays]), an app default with no book source. A pair is listed once.
     */
    private fun spacing(
        plan: AnalysedPlan,
        sessions: List<ClassifiedWorkout>,
    ): List<MoveViolation> =
        sessions
            .filter { HardDays.isHard(it.kind) }
            .flatMap { moved ->
                plan.workouts
                    .filter { hardDaysNextTo(moved, it) }
                    .map { setOf(moved.workout.id, it.workout.id) }
            }.distinct()
            .map { ids ->
                val (a, b) = plan.workouts.filter { it.workout.id in ids }.sortedBy { it.date }
                MoveViolation(
                    BACK_TO_BACK,
                    "${a.workout.name} on ${formatDisplayDate(
                        a.date.toJavaLocalDate(),
                    )} and ${b.workout.name} on ${formatDisplayDate(b.date.toJavaLocalDate())}",
                    workoutIds = ids intersect sessions.map { it.workout.id }.toSet(),
                )
            }

    /**
     * Each plan-check rule finding of the [moved] plan in a week where the [current] plan has none of that rule (AC 56,
     * 57), as [newFindings] lists them. It concerns the moved [sessions] that land in its week, or all of them when none
     * does or it has no week.
     */
    private fun ruleTable(
        input: MoveCheckInput,
        current: AnalysedPlan,
        moved: AnalysedPlan,
        sessions: List<ClassifiedWorkout>,
    ): List<MoveViolation> =
        newFindings(input.toRuleTable(), current, moved) { finding, _ ->
            sessions
                .filter { mondayOnOrBefore(it.date) == finding.weekMonday }
                .ifEmpty { sessions }
                .map { it.workout.id }
                .toSet()
        }

    private fun MoveCheckInput.toRuleTable() = RuleTableInput(today, runsPerWeek, effectiveCeiling, raceDate, basis, external, intent)

    /**
     * Each plan-check rule finding of the [changed] plan in a week where the [current] plan has none of that rule (move
     * SPEC AC 56, 57; availability SPEC AC 89), labelled with the rule's check name; both plans judged as the plan
     * builder's checks judge one, but for rule 1 holding the down weeks and the weeks after them to their levels, as the
     * generator's shape excuses no change the user makes (QA-4). It concerns the workouts [concerns] gives for it, whose
     * records store it once accepted, and targets the workouts the rule's suggestions there are about, which may be
     * other workouts of that week.
     */
    internal fun newFindings(
        input: RuleTableInput,
        current: AnalysedPlan,
        changed: AnalysedPlan,
        concerns: (PlanFinding, FindingDetail) -> Set<Long>,
    ): List<MoveViolation> {
        val planBasis = input.basis.takeUnless { input.external }

        fun findings(plan: AnalysedPlan) =
            RulesEngine.planFindingTargets(
                plan,
                input.today.toKotlinLocalDate(),
                input.runsPerWeek,
                input.effectiveCeiling,
                input.raceDate?.toKotlinLocalDate(),
                input.basis,
                planBasis,
                input.intent,
                // A down week, planned lighter, excuses none of the user's changes to it (QA-4).
                downWeeksExempt = false,
            )
        val before = findings(current).keys
        val after = findings(changed)
        return after.keys
            .filter { it !in before }
            .sortedWith(compareBy<PlanFinding> { it.rule.ordinal }.thenBy(nullsFirst()) { it.weekMonday })
            .map { finding ->
                val monday = finding.weekMonday?.toJavaLocalDate()
                val detail = after.getValue(finding)
                MoveViolation(
                    checkNotNull(finding.rule.checkName(input.intent)),
                    violationLine(monday, detail.reasons),
                    monday,
                    concerns(finding, detail),
                    detail.workouts.mapValues { it.value.toJavaLocalDate() },
                    // One sentence of the limits broken: "Weekly volume above the ceiling; run above the safe build rate".
                    detail.problems
                        .mapIndexed { i, problem -> if (i == 0) problem else problem.replaceFirstChar(Char::lowercase) }
                        .joinToString("; ")
                        .ifEmpty { checkNotNull(finding.rule.violation(input.intent)) },
                )
            }
    }
}

/**
 * What the plan-check rules hold a plan to when a user's change is checked ([MoveCheck.newFindings]): the athlete's
 * [today], the plan's [runsPerWeek], [effectiveCeiling] and [raceDate], the progression [basis] (the stored one for a
 * generated plan, the athlete's for an [external] one) and its stored [intent].
 */
internal data class RuleTableInput(
    val today: LocalDate,
    val runsPerWeek: Int,
    val effectiveCeiling: Double?,
    val raceDate: LocalDate?,
    val basis: ProgressionBasis,
    val external: Boolean,
    val intent: PlanIntent,
)
