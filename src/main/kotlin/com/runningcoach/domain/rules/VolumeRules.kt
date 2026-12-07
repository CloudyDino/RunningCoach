package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.peakShapeBreaks
import com.runningcoach.domain.shapeVolume
import com.runningcoach.domain.weekIndexFrom
import java.time.LocalDate

/** `R/AGENTS.md` §6 rules 1 (weekly volume ceiling and progression), 2 (long-run share) and 5 (peak before the taper). */
internal object VolumeRules {
    private const val LONG_RUN_GROUP = "long-run share"

    private const val PROGRESSION_CITATION =
        "Daniels' Running Formula ch. 13 (raise weekly mileage by about a mile per weekly run, after holding each level)"

    private const val PER_RUN_CITATION = "App default (no book source): no run beyond the longest recent or earlier plan run plus one step"

    // Rule 1's problems by the limit broken (user feedback 2026-12-05): a week's volume over the ceiling, its rise, both,
    // or a run past the per-run limit.
    private const val ABOVE_CEILING = "Weekly volume above the ceiling"
    private const val ABOVE_RISE = "Weekly volume above the safe build rate"
    private const val ABOVE_BOTH = "Weekly volume above the ceiling and the safe build rate"
    private const val RUN_ABOVE_RISE = "Run above the safe build rate"

    private const val PEAK_CITATION =
        "Daniels' Running Formula ch. 13 (peak, then cut volume each week and keep the intensity); Pfitzinger, Faster Road " +
            "Racing ch. 6 and Advanced Marathoning ch. 6 (a taper as long as the race distance needs)"

    /**
     * Rule 1: each week ending today or later is held to the effective ceiling (AC 78, 80), less any race longer than
     * the basis's current week ([ProgressionRule.raceLeftOutOfVolume]), and to the volume the progression rule allows
     * it (AC 76), races left out, with [ProgressionRule.roundingTolerance] of slack on both (QA-3). Over that limit, the easy runs from today share the cut in proportion to their size, none below the
     * method's shortest easy run; long runs, sessions and races are untouched. One draft per changed run, plus one
     * advisory naming what the floor leaves over (AC 46, 77). Then one advisory per run from today longer than the
     * per-run limit, which is never cut automatically (AC 79). A week the plan's intent exempts is held to no rise, and
     * a Post-race plan, whose volume its recovery sets, to nothing (SPEC AC 180); a move ([AnalysisInput.downWeeksExempt]
     * false) holds a down week and the week after it to their levels too (QA-4). A plan whose intent stores its week
     * levels is held to them (AC 218).
     */
    fun rule1(input: AnalysisInput): List<RuleDraft> = rule1(input, perRun = true)

    /** Rule 1's weekly cuts on a calendar schedule, whose runs past the per-run limit [perRunCuts] shortens instead. */
    fun calendarRule1(input: AnalysisInput): List<RuleDraft> = rule1(input, perRun = false)

    /** [rule1], with its per-run advisories when [perRun]. */
    private fun rule1(
        input: AnalysisInput,
        perRun: Boolean,
    ): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        if (input.planIntent.planType == PlanType.POST_RACE) return emptyList()
        val start = plan.folder.startDate ?: return emptyList()
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        val basis = input.planBasis ?: input.athleteBasis
        val rises = rises(input, plan, start, step)
        val cuts =
            (0 until plan.weekCount)
                .filter { input.judgesWeek(it) }
                .flatMap { weekCuts(input, plan, weekStart(start, it), it, rises[it], basis.currentVolume) }
        return if (perRun) cuts + perRunAdvisories(input, plan, basis, step) else cuts
    }

    /**
     * Each week's [Rise] of [plan], starting [start]: from its stored levels, else walked from the basis. A week the
     * plan's intent exempts, or one the analysis does not judge ([AnalysisInput.judgesWeek]), rises nowhere.
     */
    private fun rises(
        input: AnalysisInput,
        plan: AnalysedPlan,
        start: LocalDate,
        step: Double,
    ): List<Rise?> {
        val intent = input.planIntent
        val planBasis = input.planBasis
        // A user's move is held to the levels in a down week and the week after it too (QA-4).
        val held =
            if (input.downWeeksExempt) exemptWeeks(input, plan, start) else intent.heldWeekIndexes(start, plan.requestedStartDate)
        // A calendar week the schedule only partly covers neither is judged nor sets the level later weeks rise from.
        val exempt = held + (0 until plan.weekCount).filterNot { input.judgesWeek(it) }
        val levels = ProgressionRule.planLevels(plan, intent, planBasis, input.runsPerWeek)
        return if (levels != null) plannedRises(input, plan, levels, exempt) else walkedRises(input, plan, start, step, exempt)
    }

    /**
     * The volume rule 1 holds each of [input]'s plan weeks ending today or later to, by its Monday: the lower of its
     * ceiling, races longer than the current week added, and the progression rule's allowance; a week that rule 1 holds to
     * neither, a Post-race plan's weeks included, to its own planned volume. Loose calendar workouts beside the plan are
     * held to these, so their checks judge only the load they add (DOMAIN "Calendar workouts").
     */
    fun weekLimits(input: AnalysisInput): Map<LocalDate, Double> {
        val plan = input.plan ?: return emptyMap()
        val start = plan.folder.startDate ?: return emptyMap()
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        val currentVolume = (input.planBasis ?: input.athleteBasis).currentVolume
        val postRace = input.planIntent.planType == PlanType.POST_RACE
        val rises = if (postRace) List(plan.weekCount) { null } else rises(input, plan, start, step)
        return (0 until plan.weekCount)
            .map { weekStart(start, it) to it }
            .filter { (monday, _) -> monday.plusDays(DAYS_PER_WEEK - 1L) >= input.today }
            .associate { (monday, i) ->
                val ceiling = input.volumeCeiling?.takeUnless { postRace }?.let { it + leftOutRaces(plan, i, currentVolume) }
                monday to (listOfNotNull(ceiling, rises[i]?.limit).minOrNull() ?: plan.weekVolume(i))
            }
    }

    /**
     * Rule 1's per-run check on a calendar schedule (DOMAIN "Calendar workouts"): each run from today longer than the
     * per-run limit ([overLongRuns]) is shortened to it, its easy running cut as rule 2 cuts a long run, or, when that
     * cannot take enough off, or the run is one the rules never edit ([AnalysisInput.fixedWorkoutIds]), gets rule 1's
     * advisory. A plan's runs are never cut so (AC 79): the generator builds its long runs up to the limit over weeks.
     */
    fun perRunCuts(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        val basis = input.planBasis ?: input.athleteBasis
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        return overLongRuns(input, plan, basis, step).map { (run, limit) ->
            val runSteps = run.workout.doc?.steps
            val needed = run.volume - limit
            val steps =
                runSteps?.takeIf { run.workout.id !in input.fixedWorkoutIds && needed <= easyVolume(plan, it) + VOLUME_EPSILON }?.let {
                    shortened(plan, run, it, needed)
                }
            if (runSteps == null || steps == null) return@map perRunAdvisory(plan, run, limit, subject = run)
            RuleDraft(
                ruleId = RuleIds.rule(1),
                reason =
                    "${run.workout.name} on ${formatShortDate(run.date)} is ${formatVolume(method, run.volume, distanceUnit)}, longer " +
                        "than the ${formatVolume(method, limit, distanceUnit)} a single run may be. That limit is your longest " +
                        "recent run plus one step. Shorten it to ${formatVolume(method, runningVolume(plan, run, steps), distanceUnit)}.",
                citation = PER_RUN_CITATION,
                target = run,
                afterSteps = steps,
                currentValue = null,
                proposedValue = null,
                groupKey = null,
                comparedValues = listOf(formatVolume(method, run.volume, distanceUnit), formatVolume(method, limit, distanceUnit)),
                change = ProposedChange.SHORTEN,
                problem = RUN_ABOVE_RISE,
            )
        }
    }

    /**
     * The most a week may hold by the progression rule, [limit], and how it is reached, for its reason text: the [level]
     * a full week may reach after [from], scaled to a part week's [runs] (null for a full week), plus its [races].
     */
    private class Rise(
        val limit: Double,
        val from: Double,
        val level: Double,
        val runs: Int?,
        val races: Double,
    )

    /**
     * Each week's [Rise] for a generated plan: the [levels] of its full weeks it was built under, from its record's
     * stored levels or its basis (`ProgressionRule.planLevels`, holds included), full week 1 rising from the level before
     * it, so neither its planned step-ups nor later changes in the athlete's history flag it. A full week past [levels]
     * takes the last one. The lead-in is held to full week 1's level for the runs it has, or, in a revised plan, whole to
     * the level the replaced plan held its calendar week to ([WeekLevels.leadIn]): its runs left are that week's.
     */
    private fun plannedRises(
        input: AnalysisInput,
        plan: AnalysedPlan,
        levels: WeekLevels,
        exempt: Set<Int>,
    ): List<Rise?> {
        val level = { w: Int -> levels.weeks.getOrElse(w) { levels.weeks.lastOrNull() ?: levels.beforeWeek1 } }
        val leadIn = levels.leadIn
        return (0 until plan.weekCount).map { i ->
            if (i in exempt) return@map null
            if (i < plan.leadInWeeks && leadIn != null) return@map riseOf(plan, i, leadIn, 1.0, levels.beforeLeadIn ?: leadIn)
            val share = fullWeekShare(input, plan, i) ?: return@map null
            val w = (i - plan.leadInWeeks).coerceAtLeast(0)
            riseOf(plan, i, level(w), share, if (w == 0) levels.beforeWeek1 else level(w - 1))
        }
    }

    /**
     * Each week's [Rise] for an external plan, or a generated one with no stored basis, walked from the first week
     * ending today or later. The athlete starts at their current volume, held long enough to rise once, as a generated
     * week 1 may; without one, that first week sets the level unchecked. A week may rise past its level only once the
     * level is held (`ProgressionRule.allowedAfter`); a week above its allowance counts as cut to it, a rise starts a
     * new level and a week at or below the level counts toward its hold. A lead-in counts as if it had every weekly run.
     * An [exempt] week counts toward the hold and is neither judged nor walked from, as its level is unchanged.
     */
    private fun walkedRises(
        input: AnalysisInput,
        plan: AnalysedPlan,
        start: LocalDate,
        step: Double,
        exempt: Set<Int>,
    ): List<Rise?> {
        val basis = input.athleteBasis
        val established = basis.regainVolume
        val tolerance = ProgressionRule.roundingTolerance(plan.method.volumeUnit)
        var level = basis.currentVolume
        var held = level?.let { ProgressionRule.holdWeeks(it, established) } ?: 0
        return (0 until plan.weekCount).map { i ->
            val share = fullWeekShare(input, plan, i)
            if (weekStart(start, i).plusDays(DAYS_PER_WEEK - 1L) < input.today || share == null) return@map null
            if (i in exempt) {
                if (level != null) held++
                return@map null
            }
            val volume = plan.week(i).filter { it.kind != WorkoutKind.RACE }.sumOf { it.volume } / share
            val from = level
            if (from == null) {
                level = volume
                held = 1
                return@map null
            }
            val allowed = ProgressionRule.allowedAfter(from, held, established, input.runsPerWeek, step)
            val kept = minOf(volume, allowed)
            if (kept > from + tolerance) {
                level = kept
                held = 1
            } else {
                held++
            }
            riseOf(plan, i, allowed, share, from)
        }
    }

    /** Week [i]'s [Rise] for a full week's [level] after [from], scaled to the [share] of a full week it holds: its races added. */
    private fun riseOf(
        plan: AnalysedPlan,
        i: Int,
        level: Double,
        share: Double,
        from: Double,
    ): Rise {
        val races = plan.week(i).filter { it.kind == WorkoutKind.RACE }.sumOf { it.volume }
        val runs = plan.week(i).count { it.kind != WorkoutKind.RACE }.takeIf { share < 1.0 }
        return Rise(level * share + races, from, level, runs, races)
    }

    /**
     * The share of a full week week [i] holds, races left out: 1, or for a partial lead-in its runs over the weekly
     * runs (SPEC AC 46); null for a lead-in with no runs, which has nothing to judge.
     */
    private fun fullWeekShare(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
    ): Double? {
        if (i >= plan.leadInWeeks) return 1.0
        val runs = plan.week(i).count { it.kind != WorkoutKind.RACE }
        return if (runs == 0) null else runs.toDouble() / input.runsPerWeek
    }

    /**
     * Rule 1's cuts for week [i], starting [weekStart], held to the ceiling, less any race longer than [currentVolume],
     * and to [rise]: none for a past week or one within them.
     */
    private fun weekCuts(
        input: AnalysisInput,
        plan: AnalysedPlan,
        weekStart: LocalDate,
        i: Int,
        rise: Rise?,
        currentVolume: Double?,
    ): List<RuleDraft> {
        if (weekStart.plusDays(DAYS_PER_WEEK - 1L) < input.today) return emptyList()
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        val volume = plan.weekVolume(i)
        val v = { x: Double -> formatVolume(method, x, distanceUnit) }
        // Beside a plan, a calendar week is held to what the plan's own rule 1 holds its week to, so only the load the
        // loose workouts add is judged, never what history would allow the plan (DOMAIN "Calendar workouts").
        val planLimit =
            input.planWeekLimits[weekStart]?.let {
                it to
                    Bound(
                        "the ${v(it)} your plan allows that week",
                        PROGRESSION_CITATION,
                        "Your calendar workouts count toward it along with the plan's own.",
                    )
            }
        // Each bound with the limit it sets: the ceiling, plus any race left out of the week's volume, and the rise.
        val ceilingBound =
            input.volumeCeiling?.takeIf { planLimit == null }?.let { ceiling ->
                val races = leftOutRaces(plan, i, currentVolume)
                ceiling + races to
                    if (races > VOLUME_EPSILON) {
                        Bound(
                            "the ${v(ceiling + races)} allowed",
                            ceilingCitation(method),
                            "That is your ${v(ceiling)} ceiling plus ${v(races)} of racing, which the ceiling leaves out.",
                        )
                    } else {
                        Bound("the ${v(ceiling)} ceiling", ceilingCitation(method))
                    }
            }
        val riseBound =
            planLimit ?: rise?.let {
                it.limit to Bound("the ${v(it.limit)} the progression rule allows", PROGRESSION_CITATION, riseWhy(it, input.runsPerWeek, v))
            }
        // Both limits allow the rounding tolerance: a week built exactly at the ceiling reads back a hair above it once its
        // timed steps (strides, recoveries) are measured at the whole-second paces the workout text states (QA-3).
        val tolerance = ProgressionRule.roundingTolerance(method.volumeUnit) + VOLUME_EPSILON
        // The workouts the rules never edit (a plan's beside loose calendar workouts) are never cut for their own excess:
        // the week is held to at least what they hold, so a cut takes only what the editable runs add.
        val fixed = plan.week(i).filter { it.workout.id in input.fixedWorkoutIds }.sumOf { it.volume }
        val fixedBound =
            Bound(
                "the ${v(fixed)} your plan already holds that week",
                PROGRESSION_CITATION,
                "Your plan's own workouts already reach its limit for that week, so your calendar workouts can add nothing to it.",
            )
        val raised = { b: Pair<Double, Bound>? -> b?.let { if (fixed > it.first) fixed to fixedBound else it } }
        val ceilingHeld = raised(ceilingBound)
        val riseHeld = raised(riseBound)
        val overCeiling = ceilingHeld != null && volume > ceilingHeld.first + tolerance
        val overRise = riseHeld != null && volume > riseHeld.first + tolerance
        if (!overCeiling && !overRise) return emptyList()
        // The lower limit binds, the ceiling on a tie.
        val (limit, bound) = listOfNotNull(ceilingHeld, riseHeld).minBy { it.first }
        val problem =
            when {
                overCeiling && overRise -> ABOVE_BOTH
                overCeiling -> ABOVE_CEILING
                else -> ABOVE_RISE
            }
        val easyRuns =
            plan.week(i).filter {
                it.kind == WorkoutKind.EASY && it.date >= input.today && it.workout.doc != null && it.workout.id !in input.fixedWorkoutIds
            }
        // A run gives up only its top-level easy steps, and never drops below the method's shortest easy run.
        val floors =
            easyRuns.associateWith { run ->
                maxOf(method.easyRunMinimum, run.volume - easyVolume(plan, checkNotNull(run.workout.doc).steps))
            }
        val targets = waterFill(easyRuns, volume - limit, floors)
        val over = "Week of ${formatShortDate(weekStart)} has ${v(volume)} scheduled, ${v(volume - limit)} over ${bound.text}."
        val overAndWhy = listOfNotNull(over, bound.why).joinToString(" ")
        var cut = 0.0
        val cuts =
            easyRuns.mapNotNull { run ->
                val target = targets.getValue(run)
                if (target >= run.volume - VOLUME_EPSILON) return@mapNotNull null
                val runSteps = checkNotNull(run.workout.doc).steps
                val steps = shortened(plan, run, runSteps, run.volume - target) ?: return@mapNotNull null
                // Only easy steps shrink, so a run with less easy volume than its share leaves the rest over.
                cut += run.volume - workoutVolume(plan, run, steps)
                RuleDraft(
                    ruleId = RuleIds.rule(1),
                    reason = "$overAndWhy The week's easy runs share the cut, so shorten this one to ${v(
                        runningVolume(plan, run, steps),
                    )}.",
                    citation = bound.citation,
                    target = run,
                    afterSteps = steps,
                    currentValue = null,
                    proposedValue = null,
                    groupKey = weekStart.toString(),
                    comparedValues = listOf(limit.toString(), formatVolume(method, volume, distanceUnit)),
                    problem = problem,
                )
            }
        val left = volume - limit - cut
        if (left <= VOLUME_EPSILON) return cuts
        val trims =
            Trims(
                runs = cuts.mapNotNull { it.target },
                cut = cut,
                easyRuns = easyRuns.isNotEmpty(),
                otherStepsKept = floors.values.any { it > method.easyRunMinimum + VOLUME_EPSILON },
            )
        return cuts + leftoverDraft(method, distanceUnit, weekStart, volume, limit, bound, trims, problem)
    }

    /**
     * What a week's easy-run cuts took: the [runs] cut, by [cut] in all; whether the week had [easyRuns] that could be
     * cut at all, and whether a floor kept steps other than easy running ([otherStepsKept]), for the leftover's text.
     */
    private class Trims(
        val runs: List<ClassifiedWorkout>,
        val cut: Double,
        val easyRuns: Boolean,
        val otherStepsKept: Boolean,
    )

    /**
     * Why a week is held to [rise], in plain sentences: the level it comes in at, held or raised by one step of the
     * progression rule, then any share of a part week of fewer than [runsPerWeek] runs and its races on top, in [v].
     */
    private fun riseWhy(
        rise: Rise,
        runsPerWeek: Int,
        v: (Double) -> String,
    ): String {
        val step = rise.level - rise.from
        val progression =
            when {
                step > VOLUME_EPSILON -> "the progression rule allows one step up of ${v(step)}"
                step < -VOLUME_EPSILON -> "your plan's progression sets this week's level at ${v(rise.level)}"
                else -> "the progression rule holds each level for a few weeks before raising it"
            }
        return listOfNotNull(
            "Your weekly level going in is ${v(rise.from)}, and $progression.",
            rise.runs?.let { "This week has only ${countOf(it, "run")} of your $runsPerWeek a week, so it is held to that share." },
            "The ${v(rise.races)} of racing that week comes on top.".takeIf { rise.races > VOLUME_EPSILON },
        ).joinToString(" ")
    }

    /** The volume of week [i]'s races longer than [currentVolume], which the ceiling leaves out. */
    private fun leftOutRaces(
        plan: AnalysedPlan,
        i: Int,
        currentVolume: Double?,
    ): Double =
        plan
            .week(i)
            .filter { it.kind == WorkoutKind.RACE && ProgressionRule.raceLeftOutOfVolume(it.volume, currentVolume) }
            .sumOf { it.volume }

    /** What rule 1 holds a week to, for its reason text: [text] names the limit, [why] explains it when it needs it. */
    private class Bound(
        val text: String,
        val citation: String,
        val why: String? = null,
    )

    /**
     * One advisory for each run from today, race excluded, longer than [ProgressionRule.perRunLimit] of [basis]'s
     * recent-run baseline (floored as the generator floors it for a typed current volume) and every earlier plan week's
     * longest run (AC 56, 79). Without a current volume there is no baseline, so a week is checked only against earlier
     * plan weeks, and the first week with runs not at all. A down week the plan's intent names stands for the week it
     * replaced, as the generator guards later weeks by that one (SPEC AC 95, 99): its own runs never count, and it counts
     * as running that week's longest run as the intent stores it, or, for an intent without it, up to its own limit, the
     * most the week it replaced could run. A week an accepted Away card changed counts as running at least the longest
     * run it held before, which the intent stores too, as the weeks the card left were built from it (SPEC AC 220, 221).
     */
    private fun perRunAdvisories(
        input: AnalysisInput,
        plan: AnalysedPlan,
        basis: ProgressionBasis,
        step: Double,
    ): List<RuleDraft> = overLongRuns(input, plan, basis, step).map { (run, limit) -> perRunAdvisory(plan, run, limit) }

    /**
     * Each run from today, race excluded, longer than [ProgressionRule.perRunLimit] of [basis]'s recent-run baseline and
     * every earlier plan week's longest run, with that limit, as [perRunAdvisories] judges them.
     */
    private fun overLongRuns(
        input: AnalysisInput,
        plan: AnalysedPlan,
        basis: ProgressionBasis,
        step: Double,
    ): List<Pair<ClassifiedWorkout, Double>> {
        val method = plan.method
        val baseline =
            basis.currentVolume?.let {
                ProgressionRule.baselineRun(
                    basis.recentLongestRun,
                    it,
                    input.runsPerWeek,
                    floor = basis.currentVolumeEdited,
                    roundingStep = ProgressionRule.volumeStep(method.volumeUnit),
                    minimumRun = method.easyRunMinimum,
                )
            }
        val downWeeks = input.planIntent.downWeekIndexes
        val replaced = input.planIntent.replacedLongestRuns
        var earlierLongest: Double? = null
        return (0 until plan.weekCount).flatMap { i ->
            val runs = plan.week(i).filter { it.kind != WorkoutKind.RACE }
            val before = earlierLongest
            val limit = if (baseline == null && before == null) null else ProgressionRule.perRunLimit(baseline ?: 0.0, before ?: 0.0, step)
            // On a calendar schedule a loose run from today over the limit counts as cut to it, as its card proposes, so
            // later weeks step up from what the athlete runs once the earlier cards are accepted (LC-2).
            val counted = { run: ClassifiedWorkout ->
                val cut = limit != null && input.chainsPerRun && run.date >= input.today && run.workout.id !in input.fixedWorkoutIds
                if (cut) minOf(run.volume, checkNotNull(limit)) else run.volume
            }
            val longest =
                if (i in
                    downWeeks
                ) {
                    replaced[i] ?: limit
                } else {
                    listOfNotNull(runs.maxOfOrNull(counted), replaced[i]).maxOrNull()
                }
            longest?.let { earlierLongest = maxOf(before ?: 0.0, it) }
            if (limit == null) return@flatMap emptyList()
            runs.filter { it.date >= input.today && it.volume > limit + VOLUME_EPSILON }.map { it to limit }
        }
    }

    /** Rule 1's advisory on [run], longer than the per-run [limit] (AC 79), about [subject] when given. */
    private fun perRunAdvisory(
        plan: AnalysedPlan,
        run: ClassifiedWorkout,
        limit: Double,
        subject: ClassifiedWorkout? = null,
    ): RuleDraft {
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        return RuleDraft(
            ruleId = RuleIds.rule(1),
            reason =
                "${run.workout.name} on ${formatShortDate(run.date)} is ${formatVolume(method, run.volume, distanceUnit)}, longer " +
                    "than the ${formatVolume(method, limit, distanceUnit)} a single run may be. That limit is your longest " +
                    "recent or earlier plan run plus one step. Build up to it over more weeks, or shorten it.",
            citation = PER_RUN_CITATION,
            target = null,
            afterSteps = null,
            currentValue = "${run.workout.name} ${formatVolume(method, run.volume, distanceUnit)} on ${formatShortDate(run.date)}",
            proposedValue = "at most ${formatVolume(method, limit, distanceUnit)}",
            groupKey = null,
            comparedValues =
                listOf(
                    run.workout.id.toString(),
                    formatVolume(method, run.volume, distanceUnit),
                    formatVolume(method, limit, distanceUnit),
                ),
            date = run.date,
            problem = RUN_ABOVE_RISE,
            subject = subject,
        )
    }

    /**
     * Rule 2: each week [WorkoutClassifier.flaggedLongRunWeeks] flags (AC 48, 49) has its long runs from today shortened
     * to the method's share of the rest of the week, `cap × rest / (1 − cap)`. A week holding a day of an away stretch
     * the plan's intent records, or of its return window, is not judged (SPEC AC 223), a run the intent caps counts as a
     * run fewer ([PlanIntent.capsRun]), and no week is judged in a plan whose type has
     * no long runs ([PlanType.hasLongRuns]): a Post-race plan's largest recovery run is no long run (AC 126).
     */
    fun rule2(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        if (!input.planIntent.planType.hasLongRuns) return emptyList()
        return longRunCuts(input, plan, WorkoutClassifier.judgedLongRunWeeks(plan, input.planIntent), exceptions = true)
    }

    /**
     * Rule 2 on a calendar schedule (DOMAIN "Calendar workouts"): every whole week ([AnalysisInput.judgesWeek]) of at
     * least [CALENDAR_SHARE_MIN_RUNS] runs with a long run over the method's share
     * ([WorkoutClassifier.longRunShareViolations]) is judged, with none of a plan's non-consecutive exceptions, which
     * suit a plan's build and no list of workouts; a long run the rules never edit ([AnalysisInput.fixedWorkoutIds]) is
     * left to its own plan's rules.
     */
    fun calendarRule2(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val weeks =
            WorkoutClassifier.longRunShareViolations(plan).filter { i ->
                input.judgesWeek(i) && plan.week(i).count { it.kind != WorkoutKind.RACE } >= CALENDAR_SHARE_MIN_RUNS
            }
        return longRunCuts(input, plan, weeks, exceptions = false)
    }

    /**
     * Calendar weeks of fewer runs than this are not held to the long-run share: in a week of 3 runs the long run is
     * a third of it even when every run is equal, so the share would flag a sound week. App default (no book source).
     */
    const val CALENDAR_SHARE_MIN_RUNS = 4

    /**
     * Rule 2's cuts in [weeks] of [plan]: each long run from today shortened to the method's share of the rest of its
     * week, or an advisory when its easy running cannot take the cut. [exceptions] says the plan's non-consecutive
     * exceptions were used up.
     */
    private fun longRunCuts(
        input: AnalysisInput,
        plan: AnalysedPlan,
        weeks: List<Int>,
        exceptions: Boolean,
    ): List<RuleDraft> {
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        val cap = method.longRunMaxShare
        val beyond =
            if (exceptions) {
                " A plan may go over it in up to ${countOf(method.longRunExceptionAllowance, "week")} that aren't back to back, " +
                    "and this week isn't one of them."
            } else {
                ""
            }
        return weeks.flatMap { i ->
            val weekVolume = plan.weekVolume(i)
            plan
                .week(i)
                .filter {
                    it.kind == WorkoutKind.LONG &&
                        it.date >= input.today &&
                        it.workout.doc != null &&
                        it.workout.id !in input.fixedWorkoutIds
                }.mapNotNull { long ->
                    val rest = weekVolume - long.volume
                    val target = cap * rest / (1 - cap)
                    if (long.volume <= target + VOLUME_EPSILON) return@mapNotNull null
                    val longSteps = checkNotNull(long.workout.doc).steps
                    val needed = long.volume - target
                    // Only top-level easy running shrinks; when it cannot cover the cut, say so rather than claim the cap.
                    val steps =
                        if (needed <= easyVolume(plan, longSteps) + VOLUME_EPSILON) shortened(plan, long, longSteps, needed) else null
                    if (steps == null) return@mapNotNull longRunAdvisory(method, distanceUnit, long, weekVolume, target, rest, beyond)
                    RuleDraft(
                        ruleId = RuleIds.rule(2),
                        reason =
                            "The long run is ${percentageAboveLimit(long.volume / weekVolume, cap)}% of its week, above the " +
                                "${wholePercent(cap)}% limit.$beyond Shorten it to " +
                                "${formatVolume(method, runningVolume(plan, long, steps), distanceUnit)}.",
                        citation = longRunCitation(method),
                        target = long,
                        afterSteps = steps,
                        currentValue = null,
                        proposedValue = null,
                        groupKey = LONG_RUN_GROUP,
                        comparedValues = listOf(formatDecimal(cap), formatVolume(method, rest, distanceUnit)),
                    )
                }
        }
    }

    private fun longRunAdvisory(
        method: TrainingMethod,
        distanceUnit: DistanceUnit,
        long: ClassifiedWorkout,
        weekVolume: Double,
        target: Double,
        rest: Double,
        beyond: String,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(2),
            reason =
                "The long run on ${formatShortDate(long.date)} is " +
                    "${percentageAboveLimit(long.volume / weekVolume, method.longRunMaxShare)}% of its week, above the " +
                    "${wholePercent(method.longRunMaxShare)}% limit.$beyond Cutting its easy running can't bring it down to " +
                    "${formatVolume(method, target, distanceUnit)}, so restructure the run or add easy volume to the week.",
            citation = longRunCitation(method),
            target = null,
            afterSteps = null,
            currentValue = "long run ${formatVolume(method, long.volume, distanceUnit)} on ${formatShortDate(long.date)}",
            proposedValue = "long run at most ${formatVolume(method, target, distanceUnit)}",
            groupKey = LONG_RUN_GROUP,
            comparedValues =
                listOf(
                    long.workout.id.toString(),
                    long.date.toString(),
                    formatDecimal(method.longRunMaxShare),
                    formatVolume(method, rest, distanceUnit),
                ),
            date = long.date,
            subject = long,
        )

    /**
     * Rule 5 (Daniels, with a race date): one advisory when a week out-builds the peak week, the plan's intent's
     * [PlanIntent.peakWeeksBeforeRace] weeks before race week, or a later week fails to drop below the one before it; a
     * week merely equal to the peak is fine (AC 57). Race week is judged by its training, the race left out, and another
     * race only when longer than the current week of the plan's basis, as the generator judges them ([shapeVolume]). A week
     * the plan's intent exempts is neither compared nor compared against (SPEC AC 181), and a plan without a race, even one
     * holding a workout named a race, has no peak to judge (AC 183).
     */
    fun rule5(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        if (!input.planIntent.planType.hasRace) return emptyList()
        val raceDate = input.raceDate ?: return emptyList()
        val start = plan.folder.startDate ?: return emptyList()
        if (!Rule.R5.appliesTo(plan.method.id)) return emptyList()
        val raceWeek = weekIndexFrom(start, raceDate)
        val weeksOut = input.planIntent.peakWeeksBeforeRace
        val peak = raceWeek - weeksOut
        val last = minOf(raceWeek, plan.weekCount - 1)
        if (peak < 0 || peak > last) return emptyList()
        val currentVolume = (input.planBasis ?: input.athleteBasis).currentVolume
        val volumes =
            (0..last).map { i ->
                val races = plan.week(i).filter { it.kind == WorkoutKind.RACE }.map { it.volume to (it.date == raceDate) }
                shapeVolume(plan.weekVolume(i), races, currentVolume)
            }
        val breaks = peakShapeBreaks(volumes, peak, exemptWeeks(input, plan, start), VOLUME_EPSILON)
        if (breaks.holds) return emptyList()
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        val week = { i: Int -> "week of ${formatShortDate(weekStart(start, i))} (${formatVolume(method, volumes[i], distanceUnit)})" }
        val problems =
            breaks.above.map { "${week(it)} is above the peak" } +
                breaks.flat.map { "${week(it)} does not drop below the week before" }
        val highest = volumes.indices.maxBy { volumes[it] }
        return listOf(
            RuleDraft(
                ruleId = RuleIds.rule(5),
                reason =
                    "Volume should peak in the week of ${formatShortDate(weekStart(start, peak))}, " +
                        "${countOf(weeksOut, "week")} before race week, " +
                        "then fall every week: ${problems.joinToString("; ")}.",
                citation = PEAK_CITATION,
                target = null,
                afterSteps = null,
                currentValue =
                    "peak ${formatVolume(
                        method,
                        volumes[highest],
                        distanceUnit,
                    )} in the week of ${formatShortDate(weekStart(start, highest))}",
                proposedValue = "peak in the week of ${formatShortDate(weekStart(start, peak))}, then lower every week to the race",
                groupKey = null,
                comparedValues = volumes.map { formatVolume(method, it, distanceUnit) },
            ),
        )
    }

    /**
     * Each run's new volume after taking [excess] off [runs] in proportion to their size, a run that would fall below
     * its floor in [floors] stopping there and the rest sharing what it could not take.
     */
    private fun waterFill(
        runs: List<ClassifiedWorkout>,
        excess: Double,
        floors: Map<ClassifiedWorkout, Double>,
    ): Map<ClassifiedWorkout, Double> {
        val targets = runs.associateWith { it.volume }.toMutableMap()
        var remaining = excess
        var active = runs.filter { it.volume > floors.getValue(it) + VOLUME_EPSILON }
        while (remaining > VOLUME_EPSILON && active.isNotEmpty()) {
            val total = active.sumOf { targets.getValue(it) }
            val share = remaining / total
            val floored = active.filter { targets.getValue(it) * (1 - share) < floors.getValue(it) }
            if (floored.isEmpty()) {
                active.forEach { targets[it] = targets.getValue(it) * (1 - share) }
                remaining = 0.0
            } else {
                floored.forEach {
                    remaining -= targets.getValue(it) - floors.getValue(it)
                    targets[it] = floors.getValue(it)
                }
                active = active - floored.toSet()
            }
        }
        return targets
    }

    /**
     * Rule 1's advisory on what week [weekStart]'s easy-run [trims] leave over its [limit]: titled by the week's volume
     * and limit, it says why the [bound] allows that much, what the trims take off and why they stop, so the week's
     * volume less the trims and the leftover is the limit, and what to do about the rest.
     */
    private fun leftoverDraft(
        method: TrainingMethod,
        distanceUnit: DistanceUnit,
        weekStart: LocalDate,
        volume: Double,
        limit: Double,
        bound: Bound,
        trims: Trims,
        problem: String,
    ): RuleDraft {
        val v = { x: Double -> formatVolume(method, x, distanceUnit) }
        val left = volume - limit - trims.cut
        val n = trims.runs.size
        val floor =
            "easy runs aren't cut below ${v(method.easyRunMinimum)}" +
                ", and only their easy running is cut".takeIf { trims.otherStepsKept }.orEmpty()
        val lead =
            when {
                n > 0 -> "Shortening the easy runs still leaves the week ${v(left)} over."
                trims.easyRuns -> "The week's easy runs can't be shortened any further."
                else -> "The week has no easy run to shorten."
            }
        val saved =
            when {
                n == 1 ->
                    "Shortening its easy run on ${formatShortDate(trims.runs.single().date)} (see its suggestion) saves " +
                        "${v(trims.cut)}, but $floor."
                n > 1 -> "Shortening $n of its easy runs (see their suggestions) saves ${v(trims.cut)}, but $floor."
                trims.easyRuns -> "${floor.replaceFirstChar { it.uppercase() }}."
                else -> null
            }
        val action = if (n > 0) "To fix the remaining ${v(left)}, " else "To fix it, "
        return RuleDraft(
            ruleId = RuleIds.rule(1),
            reason =
                listOfNotNull(
                    lead,
                    "It has ${v(volume)} scheduled, ${v(volume - limit)} over ${bound.text}.",
                    bound.why,
                    saved,
                    "${action}drop a run or shorten a session.",
                ).joinToString(" "),
            citation = bound.citation,
            target = null,
            afterSteps = null,
            currentValue = null,
            proposedValue = null,
            groupKey = weekStart.toString(),
            comparedValues =
                listOf(
                    weekStart.toString(),
                    limit.toString(),
                    formatVolume(method, volume, distanceUnit),
                    formatVolume(method, left, distanceUnit),
                ),
            date = weekStart,
            problem = problem,
            title = "Week of ${weekStart.format(DAY_MONTH)}: ${v(volume)} scheduled, ${v(limit)} allowed",
        )
    }

    private fun weekStart(
        start: LocalDate,
        week: Int,
    ): LocalDate = start.plusDays(DAYS_PER_WEEK * week.toLong())

    /** The week indexes [plan]'s intent leaves out of week-to-week comparisons; none with [PlanIntent.NONE]. */
    private fun exemptWeeks(
        input: AnalysisInput,
        plan: AnalysedPlan,
        start: LocalDate,
    ): Set<Int> = input.planIntent.exemptWeekIndexes(start, plan.requestedStartDate)

    private fun ceilingCitation(method: TrainingMethod): String =
        when (method.id) {
            MethodId.DANIELS -> "Daniels' Running Formula ch. 4 (weekly mileage is the load every other limit is a share of)"
            MethodId.SINGLES -> "Copeland, The Norwegian Singles Method ch. 4 (stay within the weekly volume the method outlines)"
        }

    private fun longRunCitation(method: TrainingMethod): String =
        when (method.id) {
            MethodId.DANIELS -> "Daniels' Running Formula ch. 4 (the long run as a capped share of weekly mileage)"
            MethodId.SINGLES -> "Copeland, The Norwegian Singles Method ch. 2 (easy paces and the long run)"
        }
}
