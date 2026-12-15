package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.DanielsBands
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatEnglishDayMonth
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.peakShapeBreaks
import com.runningcoach.domain.planLevels
import com.runningcoach.domain.shapeVolume
import com.runningcoach.domain.weekIndexFrom
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.math.roundToInt

/** `R/AGENTS.md` §6 rules 1 (weekly volume ceiling and progression), 2 (long-run share) and 5 (peak before the taper). */
internal object VolumeRules {
    private const val LONG_RUN_GROUP = "long-run share"

    private const val PROGRESSION_CITATION =
        "Daniels' Running Formula ch. 13 (raise weekly mileage by about a mile per weekly run, after holding each level)"

    private const val PER_RUN_CITATION = "App default (no book source): no run beyond the longest recent or earlier plan run plus one step"
    private const val SPIKE_CITATION =
        "Brandt Frandsen et al., BJSM 2025;59(17):1203–1210, PMID 40623829; 1.3× is the user's chosen limit"

    // Rule 1's problems by the limit broken (user feedback 2026-12-05): a week's volume over the ceiling, its rise, both,
    // or a run past the per-run limit.
    private const val ABOVE_CEILING = "Weekly volume above the ceiling"
    private const val ABOVE_RISE = "Weekly volume above the safe build rate"
    private const val ABOVE_BOTH = "Weekly volume above the ceiling and the safe build rate"
    internal const val RUN_ABOVE_RISE = "Run above the safe build rate"
    private const val RUN_SPIKE = "Run over 1.3× the past 30 days' longest"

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
        val basis = input.planBasis ?: input.athleteBasis
        // A Post-race plan's recovery sets its volume, so rule 1 holds it to nothing; the spike guard still holds its runs.
        if (input.planIntent.planType == PlanType.POST_RACE) {
            return if (perRun) {
                spikeRules(input, plan, basis, PerRunChain(null, emptyList(), emptyList(), emptyList()), calendar = false)
            } else {
                emptyList()
            }
        }
        val start = plan.folder.startDate ?: return emptyList()
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        val rises = rises(input, plan, start, step)
        val chain = perRunChain(input, plan, basis, step)
        // On a calendar schedule a run over the per-run limit is cut to it, so a week's card cuts it at least that far.
        val perRunLimits = if (perRun) emptyMap() else chain.over.associate { (run, limit) -> run.workout.id to limit }
        val trims =
            WeekTrims(
                calendar = !perRun,
                mustCut = { run -> perRunLimits[run.workout.id]?.let { run.volume - it } ?: 0.0 },
                chainNeed = { i -> chainNeed(input, plan, chain, i, step) },
                judged = if (perRun) WorkoutClassifier.judgedLongRunWeeks(plan, input.planIntent).toSet() else emptySet(),
            )
        val cuts =
            (0 until plan.weekCount)
                .filter { input.judgesWeek(it) }
                .flatMap { weekCuts(input, plan, weekStart(start, it), it, rises[it], basis.currentVolume, trims) }
        return if (perRun) {
            cuts + chain.over.map { (run, limit) -> perRunAdvisory(plan, run, limit) } +
                spikeRules(input, plan, basis, chain, calendar = false)
        } else {
            cuts
        }
    }

    /**
     * Rule 9, the single-run spike guard (DOMAIN "Single-run spike guard"), on a calendar schedule's runs; a plan's take it
     * with [rule1]: each run from today over 1.3 times the longest run of the 30 days before it, read from the runs the
     * basis recorded, the athlete's activities and the schedule's runs from today on, by date. A week's easy and long
     * runs over it get one card that trims each to its limit, the stricter of that and rule 1's per-run limit, and moves
     * what fits to the week's other easy runs within their own limits ([spikeWeekEdits]); a session, a race, or a run
     * that cannot be rewritten gets advice only.
     */
    fun spikeRules(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val basis = input.planBasis ?: input.athleteBasis
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        return spikeRules(input, plan, basis, perRunChain(input, plan, basis, step), calendar = true)
    }

    /**
     * [plan]'s easy and long runs from [from] on, each shortened to the spike guard's limit after [history] and the plan's
     * runs before it, those already shortened as shortened, in date order, so a shortened run lowers no later run's
     * limit unseen: each run paired with its steps after. A session or race over its limit, or a run whose easy running
     * cannot take the cut, is left as it is, for its advisory.
     */
    internal fun spikeShortened(
        plan: AnalysedPlan,
        history: List<RunVolume>,
        from: LocalDate,
    ): List<Pair<ClassifiedWorkout, List<StepNode>>> {
        val seen = history.toMutableList()
        val shortened = mutableListOf<Pair<ClassifiedWorkout, List<StepNode>>>()
        for (run in plan.workouts.sortedBy { it.date }) {
            var volume = run.volume
            val limit = RunSpikeGuard.limit(run.date, seen)
            val steps = run.workout.doc?.steps
            if (run.date >= from && limit != null && volume > limit + VOLUME_EPSILON && run.kind in SHORTENED_KINDS && steps != null) {
                val cut = volume - limit
                val after = if (cut <= easyVolume(plan, steps) + VOLUME_EPSILON) shortened(plan, run, steps, cut) else null
                if (after != null) {
                    shortened += run to after
                    volume = workoutVolume(plan, run, after)
                }
            }
            if (volume > VOLUME_EPSILON) seen += RunVolume(run.date, volume)
        }
        return shortened
    }

    // The runs the spike guard's suggestions rewrite; a session or race over its limit gets advice only.
    private val SHORTENED_KINDS = setOf(WorkoutKind.EASY, WorkoutKind.LONG)

    private data class SpikeViolation(
        val run: ClassifiedWorkout,
        val reference: Double,
        val spikeLimit: Double,
        val limit: Double,
    )

    /**
     * The runs before [AnalysisInput.today] rule 9 judges the plan's runs after: the basis's recent runs, the recorded
     * activities, and on the days before [AnalysisInput.activitiesFrom], which no activities cover, the plan's own runs
     * as run. The plan's checks read a plan with no activities, so an in-progress plan's runs before today stand in for
     * what was run there, as the generator and the verifier count them.
     */
    private fun spikeHistory(
        input: AnalysisInput,
        plan: AnalysedPlan,
        basis: ProgressionBasis,
    ): List<RunVolume> {
        val unit = plan.method.volumeUnit
        val unread =
            plan.workouts
                .filter { it.date < input.activitiesFrom && it.date < input.today && it.volume > VOLUME_EPSILON }
                .map { RunVolume(it.date, it.volume) }
        return RunSpikeGuard
            .withPostRace(basis.recentRuns + RunSpikeGuard.history(input.activities, input.today, unit) + unread, input.planIntent, unit)
            .distinctBy { it.date to it.volume }
    }

    /**
     * Rule 9's drafts for [plan], week by week from today. Each run is judged after the runs before it as the cards that
     * write whole cut them ([writesWhole]): a card RunningCoach can apply, once accepted, leaves no later run judged by
     * an earlier one's old length, while an advisory, which the athlete may never act on, leaves every later run judged
     * as written, as the verifier judges it. Within a week, the card is first built with every easy or long run over the
     * guard cut; while it would leave a run uncut that this assumed cut, the week is judged again assuming only the cuts
     * it does make. That set only shrinks, so the week settles.
     */
    private fun spikeRules(
        input: AnalysisInput,
        plan: AnalysedPlan,
        basis: ProgressionBasis,
        chain: PerRunChain,
        calendar: Boolean,
    ): List<RuleDraft> {
        val before = spikeHistory(input, plan, basis)
        val history = before.toMutableList()
        // Each run a card that writes whole cuts, at its length once cut.
        val trimmed = mutableMapOf<Long, Double>()
        val result = mutableListOf<RuleDraft>()
        val weeks =
            plan.workouts
                .filter { it.date >= input.today }
                .sortedBy { it.date }
                .groupBy { mondayOnOrBefore(it.date) }
        for ((monday, runs) in weeks) {
            // Null: every easy or long run over the guard assumed cut.
            var assumed: Set<Long>? = null
            while (true) {
                val (violations, cuts) = spikeWeek(input, plan, chain, history, runs, assumed)
                val drafts = if (violations.isEmpty()) null else spikeSuggestions(input, plan, chain, before, trimmed, monday, violations)
                val made =
                    drafts
                        ?.takeIf { writesWhole(input, plan, it.edits, calendar) }
                        ?.edits
                        ?.filter { it.run.workout.id in drafts.addressed }
                        .orEmpty()
                if (cuts.keys.all { id -> made.any { it.run.workout.id == id } }) {
                    result += drafts?.drafts.orEmpty()
                    made.forEach { trimmed[it.run.workout.id] = it.run.volume - it.cut }
                    break
                }
                assumed = cuts.keys.filter { id -> made.any { it.run.workout.id == id } }.toSet()
            }
            // A planned run before today is what the athlete ran, which their activities already hold, or a run missed.
            history += runs.map { RunVolume(it.date, trimmed[it.workout.id] ?: it.volume) }.filter { it.volume > VOLUME_EPSILON }
        }
        return result
    }

    /**
     * The week of [runs]' violations of the guard after [history] and the week's runs before each, those [assumed] cut
     * (null: every one that can be) counted at their cut length, with those lengths.
     */
    private fun spikeWeek(
        input: AnalysisInput,
        plan: AnalysedPlan,
        chain: PerRunChain,
        history: List<RunVolume>,
        runs: List<ClassifiedWorkout>,
        assumed: Set<Long>?,
    ): Pair<List<SpikeViolation>, Map<Long, Double>> {
        val seen = history.toMutableList()
        val violations = mutableListOf<SpikeViolation>()
        val cuts = mutableMapOf<Long, Double>()
        runs.forEach { run ->
            val spikeLimit = RunSpikeGuard.limit(run.date, seen)
            if (spikeLimit != null && run.volume > spikeLimit + VOLUME_EPSILON) {
                val stepLimit = chain.limits.getOrNull(run.weekIndex)
                val violation =
                    SpikeViolation(
                        run,
                        spikeLimit / RunSpikeGuard.LIMIT,
                        spikeLimit,
                        minOf(
                            spikeLimit,
                            stepLimit ?: Double.POSITIVE_INFINITY,
                        ),
                    )
                violations += violation
                if (assumed == null || run.workout.id in assumed) {
                    trimmedVolume(input, plan, run, violation.limit)?.let { cuts[run.workout.id] = it }
                }
            }
            val volume = cuts[run.workout.id] ?: run.volume
            if (volume > VOLUME_EPSILON) seen += RunVolume(run.date, volume)
        }
        return violations to cuts
    }

    /**
     * Whether a rule 9 card of [edits] can be written whole, as the week card is offered ([RulesEngine]): every edit's
     * text rewritten exactly and, on a plan, its method known and its workouts labelled.
     */
    private fun writesWhole(
        input: AnalysisInput,
        plan: AnalysedPlan,
        edits: List<WeekCut>,
        calendar: Boolean,
    ): Boolean =
        edits.isNotEmpty() &&
            (calendar || input.methodKnown && input.fullyLabelled) &&
            edits.all { RulesEngine.editedWorkout(it.run, it.steps, plan.method, plan.distanceUnit).written != null }

    /**
     * [run], an easy or long run whose text RunningCoach can rewrite, cut to [limit] as a rule 9 card cuts it; null when
     * its easy running cannot take the cut, or it is a run the card only advises on.
     */
    private fun trimmedVolume(
        input: AnalysisInput,
        plan: AnalysedPlan,
        run: ClassifiedWorkout,
        limit: Double,
    ): Double? {
        val steps = run.workout.doc?.steps ?: return null
        if (run.kind !in SHORTENED_KINDS || run.workout.id in input.fixedWorkoutIds) return null
        val reduction = run.volume - limit
        if (reduction > easyVolume(plan, steps) + VOLUME_EPSILON) return null
        val shortened = shortened(plan, run, steps, reduction) ?: return null
        return workoutVolume(plan, run, shortened).takeIf { it <= limit + VOLUME_EPSILON }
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
        val levels = planLevels(plan, intent, planBasis, input.runsPerWeek)
        val away = intent.heldWeekIndexes(start, plan.requestedStartDate)
        return if (levels != null) {
            plannedRises(input, plan, levels, exempt, away)
        } else {
            walkedRises(input, plan, start, step, exempt, away)
        }
    }

    /**
     * The most week [i] may hold after the full week before it, by the weekly build-rise cap (DOMAIN "Weekly build-rise
     * cap"), with the volume it rises from: that week's, races left out, a down week counting as the week it replaced,
     * and at least [floor], the level a walked plan rises from, so a cutback its record does not mark as a down week is
     * read as one. Null for a lead-in or full week 1, a week [regaining] established volume, a week holding or following
     * a held day ([away]), following a week the spike guard held after one ([PlanIntent.guardHeldWeeks]) or one rule 1
     * does not judge ([exempt]: a calendar week only partly scheduled, or a down week and the week after it) or that holds
     * no volume or an unreadable run, and a plan that does not build.
     */
    private fun riseCapOf(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
        away: Set<Int>,
        exempt: Set<Int>,
        regaining: Boolean,
        floor: Double? = null,
    ): RiseCap? {
        val intent = input.planIntent
        if (intent.planType != PlanType.RACE && intent.planType != PlanType.BASE) return null
        val previous = i - 1
        if (previous < plan.leadInWeeks || i in away || previous in away || previous in intent.guardHeldWeeks || regaining) return null
        if (!input.judgesWeek(previous) || previous in exempt) return null
        val runs = plan.week(previous).filter { it.kind != WorkoutKind.RACE }
        // An empty week (a gap, or runs deleted) or one holding a run whose steps cannot be read understates what the
        // athlete can build from, so it sets no cap.
        if (runs.sumOf { it.volume } <= VOLUME_EPSILON || runs.any { it.workout.doc == null }) return null
        val volume =
            intent.replacedVolumes[previous]?.takeIf { previous in intent.downWeekIndexes }
                ?: runs.sumOf { it.volume }
        val from = maxOf(volume, floor ?: volume)
        return RiseCap(ProgressionRule.riseCap(from), from, fromLevel = from > volume)
    }

    /** The build-rise cap on a week: its [limit], and what it rises [from], the week before or ([fromLevel]) its level. */
    private class RiseCap(
        val limit: Double,
        val from: Double,
        val fromLevel: Boolean,
    )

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
            .filter { (monday, _) -> monday.plus(DAYS_PER_WEEK - 1, DateTimeUnit.DAY) >= input.today }
            .associate { (monday, i) ->
                val ceiling = input.volumeCeiling?.takeUnless { postRace }?.let { it + leftOutRaces(plan, i, currentVolume) }
                monday to (listOfNotNull(ceiling, rises[i]?.limit).minOrNull() ?: plan.weekVolume(i))
            }
    }

    /**
     * Rule 1's per-run check on a calendar schedule (DOMAIN "Calendar workouts"): each run from today longer than the
     * per-run limit ([perRunChain]) is shortened to it, its easy running cut as rule 2 cuts a long run, or, when that
     * cannot take enough off, or the run is one the rules never edit ([AnalysisInput.fixedWorkoutIds]), gets rule 1's
     * advisory. A plan's runs are never cut so (AC 79): the generator builds its long runs up to the limit over weeks.
     */
    fun perRunCuts(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
        val basis = input.planBasis ?: input.athleteBasis
        val method = plan.method
        val distanceUnit = plan.distanceUnit
        return perRunChain(input, plan, basis, step).over.map { (run, limit) ->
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
        val cap: RiseCap? = null,
    )

    /**
     * Each week's [Rise] for a generated plan: the [levels] of its full weeks it was built under, from its record's
     * stored levels or its basis (`planLevels`, holds included), full week 1 rising from the level before
     * it, so neither its planned step-ups nor later changes in the athlete's history flag it. A full week past [levels]
     * takes the last one. The lead-in is held to full week 1's level for the runs it has, or, in a revised plan, whole to
     * the level the replaced plan held its calendar week to ([WeekLevels.leadIn]): its runs left are that week's.
     */
    private fun plannedRises(
        input: AnalysisInput,
        plan: AnalysedPlan,
        levels: WeekLevels,
        exempt: Set<Int>,
        away: Set<Int>,
    ): List<Rise?> {
        val level = { w: Int -> levels.weeks.getOrElse(w) { levels.weeks.lastOrNull() ?: levels.beforeWeek1 } }
        val leadIn = levels.leadIn
        val established = input.planBasis?.regainVolume
        return (0 until plan.weekCount).map { i ->
            if (i in exempt) return@map null
            if (i < plan.leadInWeeks && leadIn != null) return@map riseOf(plan, i, leadIn, 1.0, levels.beforeLeadIn ?: leadIn)
            val share = fullWeekShare(input, plan, i) ?: return@map null
            val w = (i - plan.leadInWeeks).coerceAtLeast(0)
            val from = if (w == 0) levels.beforeWeek1 else level(w - 1)
            val cap = riseCapOf(input, plan, i, away, exempt, w > 0 && ProgressionRule.regaining(from, established))
            riseOf(plan, i, level(w), share, from, cap)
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
        away: Set<Int>,
    ): List<Rise?> {
        val basis = input.athleteBasis
        val established = basis.regainVolume
        val tolerance = ProgressionRule.roundingTolerance(plan.method.volumeUnit)
        var level = basis.currentVolume
        var held = level?.let { ProgressionRule.holdWeeks(it, established) } ?: 0
        return (0 until plan.weekCount).map { i ->
            val share = fullWeekShare(input, plan, i)
            if (weekStart(start, i).plus(DAYS_PER_WEEK - 1, DateTimeUnit.DAY) < input.today || share == null) return@map null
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
            val cap = riseCapOf(input, plan, i, away, exempt, ProgressionRule.regaining(from, established), floor = from)
            val kept = minOf(volume, allowed, cap?.limit ?: Double.POSITIVE_INFINITY)
            if (kept > from + tolerance) {
                level = kept
                held = 1
            } else {
                held++
            }
            riseOf(plan, i, allowed, share, from, cap)
        }
    }

    /**
     * Week [i]'s [Rise] for a full week's [level] after [from], scaled to the [share] of a full week it holds, no more than
     * the build-rise [cap] (the most it may hold, and the week before's volume) allows: its races added.
     */
    private fun riseOf(
        plan: AnalysedPlan,
        i: Int,
        level: Double,
        share: Double,
        from: Double,
        cap: RiseCap? = null,
    ): Rise {
        val races = plan.week(i).filter { it.kind == WorkoutKind.RACE }.sumOf { it.volume }
        val runs = plan.week(i).count { it.kind != WorkoutKind.RACE }.takeIf { share < 1.0 }
        val capped = cap?.takeIf { it.limit < level * share }
        return Rise((capped?.limit ?: (level * share)) + races, from, level, runs, races, capped)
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
        trims: WeekTrims,
    ): List<RuleDraft> {
        if (weekStart.plus(DAYS_PER_WEEK - 1, DateTimeUnit.DAY) < input.today) return emptyList()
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
        val spread = WeekSpreads.spread(input, plan, i, limit, spreadLimits(input, plan, i, trims))
        return listOf(weekDraft(plan, weekStart, volume, limit, bound, problem, spread))
    }

    /**
     * How rule 1 spreads a week's cut on [calendar] workouts or a plan: what a run [mustCut] lose, the length a week's
     * longest run must keep for later weeks ([chainNeed]), and, on a plan, the weeks rule 2 flags ([judged]).
     */
    private class WeekTrims(
        val calendar: Boolean,
        val mustCut: (ClassifiedWorkout) -> Double,
        val chainNeed: (Int) -> Double,
        val judged: Set<Int>,
    )

    /**
     * What holds week [i]'s spread beside its limit: a long run's share of the week after the cuts as rule 2 judges it, so
     * the card never leaves a share violation behind. On a calendar schedule a week of [CALENDAR_SHARE_MIN_RUNS] runs or
     * more is held to the method's share, its long run cut to it first when it is over now, as calendar rule 2 would cut
     * it. On a plan, a week rule 2 flags ([WeekTrims.judged]) is held to the share and cut to it first; any other week, an
     * exception, an away week or one within the share, is held to the larger of the share and its long run's share now,
     * so the cut never makes it worse; a lead-in, a plan type without long runs, or a week of too few runs, capped runs
     * counted as runs fewer, to none.
     */
    private fun spreadLimits(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
        trims: WeekTrims,
    ): SpreadLimits {
        val method = plan.method
        val week = plan.week(i)
        val runs = week.count { it.kind != WorkoutKind.RACE }
        val longs = week.filter { it.kind == WorkoutKind.LONG }
        val volumes = week.map { it.volume }
        val base = SpreadLimits(trims.mustCut, trims.chainNeed(i))
        val cap = method.longRunMaxShare
        if (longs.isEmpty()) return base
        if (trims.calendar) {
            if (runs < CALENDAR_SHARE_MIN_RUNS || !method.longRunShareBinds(runs)) return base
            val over = longs.any { !method.longRunPassesShare(it.volume, volumes) }
            return SpreadLimits(trims.mustCut, base.chainNeed, cap, 0, shareFirst = over)
        }
        if (!input.planIntent.planType.hasLongRuns || i < plan.leadInWeeks) return base
        val unit = method.volumeUnit
        val capped =
            week.count { it.kind == WorkoutKind.EASY && input.planIntent.capsRun(it.date, it.volume, plan.requestedStartDate, unit) }
        if (!method.longRunShareBinds(runs - capped)) return base
        if (i in trims.judged) return SpreadLimits(trims.mustCut, base.chainNeed, cap, capped, shareFirst = true)
        val now = longs.maxOf { it.volume } / plan.weekVolume(i)
        return SpreadLimits(trims.mustCut, base.chainNeed, maxOf(cap, now), capped)
    }

    /**
     * Rule 1's one card for the over-limit week [weekStart] of [plan] (DOMAIN "§6 rule 1"): its [volume] over [limit]
     * by [bound], titled by both, and the workouts [spread] changes, or, when no run can be cut, advice to cut the week
     * by hand. It says what the changes take off and why any excess is left.
     */
    private fun weekDraft(
        plan: AnalysedPlan,
        weekStart: LocalDate,
        volume: Double,
        limit: Double,
        bound: Bound,
        problem: String,
        spread: WeekSpread,
    ): RuleDraft {
        val method = plan.method
        val v = { x: Double -> formatVolume(method, x, plan.distanceUnit) }
        val shown = { x: Double -> shownVolume(method, plan.distanceUnit, x) }
        val n = spread.cuts.size
        // The cut as its rows show it, summed, and the week less it, so the figures add up exactly as shown (review RR-4).
        val cut = spread.cuts.sumOf { shown(it.run.volume) - shown(it.run.volume - it.cut) }
        val after = shown(volume) - cut
        val leftOver = (after - shown(limit)).takeIf { spread.left > 0.0 && it > VOLUME_EPSILON }
        val floor = v(spread.easyFloor)
        val held = spread.shareCap?.let { it > method.longRunMaxShare + VOLUME_EPSILON } == true
        // What the long run is held to: the method's share, or, in a week rule 2 excuses, its share now.
        val within =
            if (held) {
                "keep its share of the week no larger than now"
            } else {
                "stay within ${wholePercent(
                    method.longRunMaxShare,
                )}% of the week"
            }
        val short = spread.overShare.isNotEmpty()
        val changes =
            if (n > 0) {
                val what = if (n == 1) "The change below takes" else "The $n changes below take"
                val share =
                    if (short) {
                        "the long run is cut toward ${wholePercent(method.longRunMaxShare)}% of the week, but can't get there"
                    } else {
                        "the long run is cut to ${wholePercent(method.longRunMaxShare)}% of the week"
                    }
                val perRun = "runs over the single-run limit are cut to it"
                val first =
                    when {
                        FirstCut.SHARE in spread.first && FirstCut.PER_RUN in spread.first -> "First $share, and $perRun."
                        FirstCut.SHARE in spread.first -> "First $share."
                        FirstCut.PER_RUN in spread.first -> "First $perRun."
                        else -> null
                    }
                val order =
                    if (first == null) {
                        "Easy runs are cut first, none below $floor, then the long run, then sessions."
                    } else {
                        "After that, easy runs are cut, none below $floor, then the long run, then sessions."
                    }
                val alongside =
                    when {
                        FirstCut.SHARE in spread.first -> null
                        short -> "The long run can't be cut far enough to $within."
                        spread.shareAlongside -> "The long run is cut alongside them to $within."
                        else -> null
                    }
                listOfNotNull("$what ${v(cut)} off, bringing the week to ${v(after)}.", first, order, alongside).joinToString(" ")
            } else {
                null
            }
        val why =
            if (!spread.anyRun) {
                listOf("No run is left to cut this week.")
            } else {
                listOfNotNull(
                    when {
                        spread.editable == 0 -> null
                        spread.chainHeld ->
                            "Its easy runs are at $floor or less, and its longest run keeps the length a later week's long " +
                                "run steps up from."
                        else -> "Its easy runs are at $floor or less, and its long runs and sessions have no more easy running to cut."
                    },
                    spread.unreadable.takeIf { it > 0 }?.let { "${countOf(it, "run")} can't be read or edited here." },
                )
            }.joinToString(" ")
        val problemText =
            listOfNotNull(
                "Week of ${formatShortDate(weekStart)} has ${v(volume)} scheduled, ${v(shown(volume) - shown(limit))} over ${bound.text}.",
                bound.why,
            ).joinToString(" ")
        val left =
            when {
                n == 0 -> "None of its runs can be shortened. $why To fix it, drop a run or shorten a session yourself."
                leftOver != null -> "That still leaves ${v(leftOver)} over. $why To fix the rest, drop a run or shorten a session yourself."
                else -> null
            }
        return RuleDraft(
            ruleId = RuleIds.rule(1),
            reason = listOfNotNull(problemText, changes, left).joinToString(" "),
            finding = problemText,
            citation = bound.citation,
            target = null,
            afterSteps = null,
            currentValue = null,
            proposedValue = null,
            groupKey = weekStart.toString(),
            comparedValues = listOf(weekStart.toString(), limit.toString(), formatVolume(method, volume, plan.distanceUnit)),
            action = SuggestionAction.TrimWeek.takeIf { n > 0 },
            notes = listOfNotNull("Week total: ${v(volume)} → ${v(after)}, with ${v(limit)} allowed.".takeIf { n > 0 }),
            // A finding's week is its first change's calendar week, as a cut workout's was, or the week's own.
            date =
                spread.cuts
                    .firstOrNull()
                    ?.run
                    ?.date ?: weekStart,
            problem = problem,
            title = "Week of ${formatEnglishDayMonth(weekStart)}: ${v(volume)} scheduled, ${v(limit)} allowed",
            edits = spread.cuts,
            // A long run left over its share keeps its own rule 2 card: the week card does not fix it.
            uncovered = spread.overShare,
        )
    }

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
        rise.cap?.let { cap ->
            val share = "${(ProgressionRule.MAX_RISE_SHARE * 100).roundToInt()}%"
            return listOfNotNull(
                if (cap.fromLevel) {
                    "Your weekly level going in is ${v(cap.from)}, and no week may rise more than $share over it."
                } else {
                    "The week before holds ${v(cap.from)}, and no week may rise more than $share over the week before it."
                },
                "The ${v(rise.races)} of racing that week comes on top.".takeIf { rise.races > VOLUME_EPSILON },
            ).joinToString(" ")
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
     * The per-run limits of [plan]'s weeks (AC 56, 79): each week's [limits], [ProgressionRule.perRunLimit] of [basis]'s
     * recent-run [baseline] (floored as the generator floors it for a typed starting weekly volume) and every earlier week's
     * [longest] run, and the runs from today, race excluded, longer than their week's limit ([over]), each with it, as
     * rule 1's advisories judge them. Without a current volume there is no baseline, so a week is checked only against
     * earlier plan weeks, and the first week with runs not at all. A down week the plan's intent names stands for the week
     * it replaced, as the generator guards later weeks by that one (SPEC AC 95, 99): its own runs never count, and it
     * counts as running that week's longest run as the intent stores it, or, for an intent without it, up to its own
     * limit, the most the week it replaced could run. A week an accepted Away card changed counts as running at least the
     * longest run it held before, which the intent stores too, as the weeks the card left were built from it (SPEC AC
     * 220, 221).
     */
    private fun perRunChain(
        input: AnalysisInput,
        plan: AnalysedPlan,
        basis: ProgressionBasis,
        step: Double,
    ): PerRunChain {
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
        val limits = mutableListOf<Double?>()
        val longests = mutableListOf<Double?>()
        val over =
            (0 until plan.weekCount).flatMap { i ->
                val runs = plan.week(i).filter { it.kind != WorkoutKind.RACE }
                val before = earlierLongest
                val limit =
                    if (baseline == null && before == null) null else ProgressionRule.perRunLimit(baseline ?: 0.0, before ?: 0.0, step)
                // On a calendar schedule a loose run from today over the limit counts as cut to it, as its card proposes,
                // so later weeks step up from what the athlete runs once the earlier cards are accepted (LC-2).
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
                limits += limit
                longests += longest
                if (limit == null) return@flatMap emptyList()
                runs.filter { it.date >= input.today && it.volume > limit + VOLUME_EPSILON }.map { it to limit }
            }
        return PerRunChain(baseline, limits, longests, over)
    }

    /** [perRunChain]'s result: the [baseline], each week's [limits] and [longest] run counted, and the runs [over] it. */
    private class PerRunChain(
        val baseline: Double?,
        val limits: List<Double?>,
        val longest: List<Double?>,
        val over: List<Pair<ClassifiedWorkout, Double>>,
    )

    /**
     * The length week [i]'s longest run must keep so that no later week's run, from today and within its per-run limit
     * now, goes past the limit [chain] would give it once week [i]'s runs are shorter: the limit chains from the longest
     * earlier run, so the week may lose only what a later week's runs do not need of it. 0 when nothing later leans on it
     * (the baseline, another earlier week or the longest run the plan's intent records for week [i] covers it), or in a
     * down week, whose own runs never count.
     */
    private fun chainNeed(
        input: AnalysisInput,
        plan: AnalysedPlan,
        chain: PerRunChain,
        i: Int,
        step: Double,
    ): Double {
        if (i in input.planIntent.downWeekIndexes) return 0.0
        val recorded = input.planIntent.replacedLongestRuns[i]
        return (i + 1 until plan.weekCount).maxOfOrNull { j ->
            val limit = chain.limits[j] ?: return@maxOfOrNull 0.0
            val needed =
                plan
                    .week(j)
                    .filter { it.kind != WorkoutKind.RACE && it.date >= input.today && it.volume <= limit + VOLUME_EPSILON }
                    .maxOfOrNull { it.volume } ?: return@maxOfOrNull 0.0
            val others =
                listOfNotNull(chain.baseline, recorded, (0 until j).filter { it != i }.mapNotNull { chain.longest[it] }.maxOrNull())
            if ((others.maxOrNull() ?: 0.0) + step >= needed - VOLUME_EPSILON) 0.0 else needed - step
        } ?: 0.0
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

    private data class SpikeWeekEdits(
        val edits: List<WeekCut>,
        val addressed: Set<Long>,
    )

    /** A week's rule 9 [drafts], the [edits] its card makes and the runs over the guard it cuts ([addressed]). */
    private class SpikeWeekDrafts(
        val drafts: List<RuleDraft>,
        val edits: List<WeekCut>,
        val addressed: Set<Long>,
    )

    private fun spikeSuggestions(
        input: AnalysisInput,
        plan: AnalysedPlan,
        chain: PerRunChain,
        history: List<RunVolume>,
        trimmed: Map<Long, Double>,
        monday: LocalDate,
        weekViolations: List<SpikeViolation>,
    ): SpikeWeekDrafts {
        val result = mutableListOf<RuleDraft>()
        val weekIndex = weekViolations.first().run.weekIndex
        val redistributed = spikeWeekEdits(input, plan, chain, history, trimmed, weekIndex, weekViolations)
        if (redistributed.edits.isNotEmpty()) {
            val runs = weekViolations.filter { it.run.workout.id in redistributed.addressed }
            val reason =
                runs.joinToString(" ") { violation ->
                    "${violation.run.workout.name} on ${formatShortDate(violation.run.date)} is " +
                        "${formatVolume(plan.method, violation.run.volume, plan.distanceUnit)}, over the " +
                        "${formatVolume(plan.method, violation.limit, plan.distanceUnit)} single-run limit. Accept " +
                        "trims it to the limit and moves what fits to this week's easy runs."
                } + " Any excess the easy runs cannot hold leaves the week smaller."
            result +=
                RuleDraft(
                    ruleId = RuleIds.rule(9),
                    reason = reason,
                    citation = SPIKE_CITATION,
                    target = null,
                    afterSteps = null,
                    currentValue = null,
                    proposedValue = null,
                    groupKey = monday.toString(),
                    comparedValues =
                        redistributed.edits.flatMap {
                            listOf(
                                it.run.workout.id
                                    .toString(),
                                it.run.volume.toString(),
                                (it.run.volume - it.cut).toString(),
                            )
                        },
                    action = SuggestionAction.TrimWeek,
                    date = monday,
                    subject = null,
                    problem = RUN_SPIKE,
                    title = "Run spike · week of ${formatEnglishDayMonth(monday)}",
                    edits = redistributed.edits,
                    finding =
                        runs.firstOrNull()?.let { violation ->
                            "${violation.run.workout.name} exceeds 1.3× the longest run in the preceding 30 days."
                        },
                )
        }
        weekViolations.filterNot { it.run.workout.id in redistributed.addressed }.forEach { violation ->
            val why =
                when {
                    violation.run.kind == WorkoutKind.QUALITY || violation.run.kind == WorkoutKind.RACE ->
                        "Quality sessions and races are advisory only; shorten this run yourself."
                    violation.run.workout.id in input.fixedWorkoutIds ->
                        "This workout cannot be rewritten here; shorten it in intervals.icu."
                    violation.run.workout.doc == null ->
                        "RunningCoach cannot rewrite this workout's text exactly; shorten it in intervals.icu."
                    else -> "No other easy run in the week can absorb any of the excess; shorten it yourself."
                }
            result += spikeAdvisory(plan, violation, why)
        }
        return SpikeWeekDrafts(result, redistributed.edits, redistributed.addressed)
    }

    /**
     * Trim each editable easy/long spike run, then put the cut into other easy runs while each remains under its own
     * spike, per-run, Daniels and dated-day caps. When no easy run can take any of the cut, the caller keeps advice only.
     */
    private fun spikeWeekEdits(
        input: AnalysisInput,
        plan: AnalysedPlan,
        chain: PerRunChain,
        history: List<RunVolume>,
        trimmed: Map<Long, Double>,
        weekIndex: Int,
        violations: List<SpikeViolation>,
    ): SpikeWeekEdits {
        val week = plan.week(weekIndex)
        val volumes = week.associate { it.workout.id to it.volume }.toMutableMap()
        val steps = week.associate { it.workout.id to it.workout.doc?.steps }.toMutableMap()
        val originals = week.associateBy { it.workout.id }
        val accepted = mutableSetOf<Long>()
        val editedTargets = mutableSetOf<Long>()

        violations.forEach { violation ->
            val run = violation.run
            if (run.kind !in setOf(WorkoutKind.EASY, WorkoutKind.LONG) ||
                run.workout.id in input.fixedWorkoutIds ||
                run.workout.doc == null
            ) {
                return@forEach
            }
            val beforeSteps = steps[run.workout.id] ?: return@forEach
            val before = volumes.getValue(run.workout.id)
            val reduction = before - violation.limit
            if (reduction > easyVolume(plan, beforeSteps) + VOLUME_EPSILON) return@forEach
            val shortened = shortened(plan, run, beforeSteps, reduction) ?: return@forEach
            val after = workoutVolume(plan, run, shortened)
            if (after > violation.limit + VOLUME_EPSILON) return@forEach
            val cut = before - after
            if (cut <= VOLUME_EPSILON) return@forEach
            // Restored whole, the receivers' additions too, when no easy run takes any of the cut.
            val priorSteps = steps.toMap()
            val priorVolumes = volumes.toMap()
            steps[run.workout.id] = shortened
            volumes[run.workout.id] = after

            var remainingUnits = ProgressionRule.wholeUnits(cut, plan.method.volumeUnit, plan.distanceUnit)
            val receivers =
                week
                    .filter {
                        it.kind == WorkoutKind.EASY &&
                            it.workout.id != run.workout.id &&
                            it.date >= input.today &&
                            it.workout.id !in input.fixedWorkoutIds &&
                            it.workout.doc != null
                    }.sortedBy { it.date }
            receivers.forEach { receiver ->
                if (remainingUnits <= 0) return@forEach
                val receiverSteps = steps[receiver.workout.id] ?: return@forEach
                val current = volumes.getValue(receiver.workout.id)
                val earlier =
                    history +
                        plan.workouts
                            .filter { it.date >= input.today && it.date < receiver.date }
                            .map { prior -> RunVolume(prior.date, volumes[prior.workout.id] ?: trimmed[prior.workout.id] ?: prior.volume) }
                val spikeLimit = RunSpikeGuard.limit(receiver.date, earlier)
                val stepLimit = chain.limits.getOrNull(receiver.weekIndex)
                val danielsLimit =
                    if (plan.method.id == MethodId.DANIELS) {
                        input.planIntent.danielsMaxRun
                            ?: plan.paces[Zone.E]?.slowSecPerMi?.let(DanielsBands::paceMaxRun)
                    } else {
                        null
                    }
                val dayLimit = input.planIntent.runCaps?.get(receiver.date)
                val otherLongest =
                    week
                        .filter { it.workout.id != receiver.workout.id && it.kind != WorkoutKind.RACE }
                        .maxOfOrNull { volumes[it.workout.id] ?: it.volume }
                val max =
                    listOfNotNull(spikeLimit, stepLimit, danielsLimit, dayLimit, otherLongest).minOrNull()
                        ?: return@forEach
                val room = ProgressionRule.wholeUnits(max - current, plan.method.volumeUnit, plan.distanceUnit).coerceAtLeast(0)
                val addUnits = minOf(room, remainingUnits)
                if (addUnits <= 0) return@forEach
                val extended =
                    extended(
                        plan,
                        receiver,
                        receiverSteps,
                        addUnits * ProgressionRule.roundingUnit(plan.method.volumeUnit, plan.distanceUnit),
                    )
                        ?: return@forEach
                val updated = workoutVolume(plan, receiver, extended)
                if (updated <= current + VOLUME_EPSILON || updated > max + VOLUME_EPSILON) return@forEach
                steps[receiver.workout.id] = extended
                volumes[receiver.workout.id] = updated
                remainingUnits -= ProgressionRule.wholeUnits(updated - current, plan.method.volumeUnit, plan.distanceUnit)
            }
            if (remainingUnits < ProgressionRule.wholeUnits(cut, plan.method.volumeUnit, plan.distanceUnit)) {
                accepted += run.workout.id
                editedTargets += run.workout.id
            } else {
                steps.putAll(priorSteps)
                volumes.putAll(priorVolumes)
            }
        }
        val edits =
            (editedTargets + steps.filter { (id, value) -> value != originals[id]?.workout?.doc?.steps }.keys)
                .mapNotNull { id ->
                    val original = originals[id] ?: return@mapNotNull null
                    val afterSteps = steps[id] ?: return@mapNotNull null
                    val after = volumes[id] ?: return@mapNotNull null
                    WeekCut(original, afterSteps, original.volume - after)
                }.filter { kotlin.math.abs(it.cut) > VOLUME_EPSILON }
        return SpikeWeekEdits(edits, accepted)
    }

    private fun spikeAdvisory(
        plan: AnalysedPlan,
        violation: SpikeViolation,
        why: String,
    ): RuleDraft {
        val run = violation.run
        val reason =
            "${run.workout.name} on ${formatShortDate(run.date)} is ${formatVolume(plan.method, run.volume, plan.distanceUnit)}, " +
                "over the ${formatVolume(plan.method, violation.spikeLimit, plan.distanceUnit)} limit (1.3× the longest " +
                "${formatVolume(plan.method, violation.reference, plan.distanceUnit)} run in the preceding 30 days). " +
                why
        return RuleDraft(
            ruleId = RuleIds.rule(9),
            reason = reason,
            citation = SPIKE_CITATION,
            target = null,
            afterSteps = null,
            currentValue = "${run.workout.name} ${formatVolume(
                plan.method,
                run.volume,
                plan.distanceUnit,
            )} on ${formatShortDate(run.date)}",
            proposedValue = "at most ${formatVolume(plan.method, violation.limit, plan.distanceUnit)}",
            groupKey = null,
            comparedValues = listOf(run.workout.id.toString(), run.volume.toString(), violation.limit.toString()),
            date = run.date,
            subject = run,
            problem = RUN_SPIKE,
            finding = reason,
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
                    val limit = longRunLimit(input, plan, i, long, weekVolume)
                    val target = limit.target
                    if (long.volume <= target + VOLUME_EPSILON) return@mapNotNull null
                    val longSteps = checkNotNull(long.workout.doc).steps
                    val needed = long.volume - target
                    // Only top-level easy running shrinks; when it cannot cover the cut, say so rather than claim the cap.
                    val steps =
                        if (needed <= easyVolume(plan, longSteps) + VOLUME_EPSILON) shortened(plan, long, longSteps, needed) else null
                    if (steps == null) return@mapNotNull longRunAdvisory(method, distanceUnit, long, limit, rest, beyond)
                    RuleDraft(
                        ruleId = RuleIds.rule(2),
                        reason =
                            "The long run is ${limit.over}.$beyond Shorten it to " +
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

    /** How long a long run may be in its week, and how the long run is over it, for rule 2's reason. */
    private class LongRunLimit(
        val target: Double,
        val over: String,
    )

    /**
     * The most [long], a long run of week [i] of [weekVolume], may be: the method's share of the rest of its week, or,
     * for a Daniels plan that stores its cap, that cap where it is less ([PlanIntent.danielsMaxRun], [DanielsBands]): its
     * longest run in every week, and, in a 40+ mi week with enough uncapped runs, the Upper band's share
     * of the rest of the week, give or take the rounding tolerance the classifier allows.
     */
    private fun longRunLimit(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
        long: ClassifiedWorkout,
        weekVolume: Double,
    ): LongRunLimit {
        val method = plan.method
        val cap = method.longRunMaxShare
        val rest = weekVolume - long.volume
        val share = cap * rest / (1 - cap)
        val methodLimit =
            LongRunLimit(
                share,
                "${percentageAboveLimit(long.volume / weekVolume, cap)}% of its week, above the ${wholePercent(cap)}% limit",
            )
        val maxRun = input.planIntent.danielsMaxRun
        if (maxRun == null || method.id != MethodId.DANIELS) return methodLimit
        val week = plan.week(i)
        val upper = weekVolume >= DanielsBands.UPPER_FROM_M - VOLUME_EPSILON
        val capped =
            week.count {
                it.kind == WorkoutKind.EASY && input.planIntent.capsRun(it.date, it.volume, plan.requestedStartDate, method.volumeUnit)
            }
        val upperShare = DanielsBands.UPPER_LONG_RUN_SHARE
        val bandShare =
            if (upper && week.size - capped >= DanielsBands.UPPER_SHARE_MIN_RUNS) {
                (upperShare * rest + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)) / (1 - upperShare)
            } else {
                Double.POSITIVE_INFINITY
            }
        val within = " for a week of ${DanielsBands.UPPER_FROM_MILES} mi or more"
        return when {
            maxRun < minOf(share, bandShare) ->
                LongRunLimit(
                    maxRun,
                    "longer than the ${formatVolume(method, maxRun, plan.distanceUnit)} this plan's runs may take " +
                        "(${DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE} minutes at easy pace, or the current volume's share)",
                )
            bandShare < share ->
                LongRunLimit(
                    bandShare,
                    "${percentageAboveLimit(
                        long.volume / weekVolume,
                        upperShare,
                    )}% of its week, above the ${wholePercent(upperShare)}% limit$within",
                )
            else -> methodLimit
        }
    }

    private fun longRunAdvisory(
        method: TrainingMethod,
        distanceUnit: DistanceUnit,
        long: ClassifiedWorkout,
        limit: LongRunLimit,
        rest: Double,
        beyond: String,
    ): RuleDraft {
        val target = limit.target
        return RuleDraft(
            ruleId = RuleIds.rule(2),
            reason =
                "The long run on ${formatShortDate(long.date)} is ${limit.over}.$beyond Cutting its easy running can't bring it down to " +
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
    }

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
                val races =
                    plan
                        .week(
                            i,
                        ).filter { it.kind == WorkoutKind.RACE }
                        .map { it.volume to (it.date == raceDate) }
                shapeVolume(plan.weekVolume(i), races, currentVolume)
            }
        // A week the spike guard held under its build after time away is left out of the peak's shape too, as the generator
        // left it out (rule 1 still holds it to its rise).
        val exempt = exemptWeeks(input, plan, start) + input.planIntent.guardHeldWeeks
        val breaks = peakShapeBreaks(volumes, peak, exempt, VOLUME_EPSILON)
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

    private fun weekStart(
        start: LocalDate,
        week: Int,
    ): LocalDate = start.plus(week, DateTimeUnit.WEEK)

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
