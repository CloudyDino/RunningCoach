package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** `R/AGENTS.md` §6 rules 1 (weekly volume ceiling), 2 (long-run share) and 5 (peak three weeks out). */
internal object VolumeRules {
    private const val DAYS_PER_WEEK = 7

    // Float tolerance on volume comparisons, so a week built exactly at a limit is not over it.
    private const val VOLUME_EPSILON = 1e-6

    // Daniels peaks volume this many weeks before race week.
    private const val PEAK_WEEKS_BEFORE_RACE = 3

    private const val PERCENT = 100

    private const val LONG_RUN_GROUP = "long-run share"

    private const val PEAK_CITATION =
        "Daniels' Running Formula ch. 13 (peak about three weeks before the race, then cut volume each week and keep the intensity)"

    /**
     * Rule 1: in each week ending today or later whose volume is above the ceiling (AC 45, 47), the easy runs from today
     * share the cut in proportion to their size, none below the method's shortest easy run; long runs, sessions and
     * races are untouched. One draft per changed run, plus one advisory naming what the floor leaves over (AC 46).
     */
    fun rule1(input: AnalysisInput): List<RuleDraft> {
        val ceiling = input.volumeCeiling ?: return emptyList()
        val plan = input.plan ?: return emptyList()
        val start = plan.folder.startDate ?: return emptyList()
        val method = plan.method
        return (0 until plan.weekCount).flatMap { i ->
            val weekStart = start.plusDays(DAYS_PER_WEEK * i.toLong())
            val volume = plan.weekVolume(i)
            if (weekStart.plusDays(DAYS_PER_WEEK - 1L) < input.today || volume <= ceiling + VOLUME_EPSILON) return@flatMap emptyList()
            val easyRuns = plan.week(i).filter { it.kind == WorkoutKind.EASY && it.date >= input.today && it.workout.doc != null }
            // A run gives up only its top-level easy steps, and never drops below the method's shortest easy run.
            val floors =
                easyRuns.associateWith { run ->
                    maxOf(method.easyRunMinimum, run.volume - easyVolume(plan, checkNotNull(run.workout.doc).steps))
                }
            val targets = waterFill(easyRuns, volume - ceiling, floors)
            var cut = 0.0
            val cuts =
                easyRuns.mapNotNull { run ->
                    val target = targets.getValue(run)
                    if (target >= run.volume - VOLUME_EPSILON) return@mapNotNull null
                    val runSteps = checkNotNull(run.workout.doc).steps
                    val steps = shortened(plan, runSteps, run.volume - target) ?: return@mapNotNull null
                    // Only easy steps shrink, so a run with less easy volume than its share leaves the rest over.
                    cut += minOf(run.volume - target, easyVolume(plan, runSteps))
                    RuleDraft(
                        ruleId = RuleIds.rule(1),
                        reason =
                            "Week of $weekStart plans ${formatVolume(method, volume)}, over the ${formatVolume(method, ceiling)} " +
                                "ceiling: the easy runs share the cut, this one to ${formatVolume(method, target)}.",
                        citation = ceilingCitation(method),
                        target = run,
                        afterSteps = steps,
                        currentValue = null,
                        proposedValue = null,
                        groupKey = weekStart.toString(),
                        comparedValues = listOf(ceiling.toString(), formatVolume(method, volume)),
                    )
                }
            val left = volume - ceiling - cut
            if (left <= VOLUME_EPSILON) return@flatMap cuts
            cuts + leftoverDraft(method, weekStart, volume, ceiling, left)
        }
    }

    /**
     * Rule 2: each week [WorkoutClassifier.flaggedLongRunWeeks] flags (AC 48, 49) has its long runs from today shortened
     * to the method's share of the rest of the week, `cap × rest / (1 − cap)`.
     */
    fun rule2(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val method = plan.method
        val cap = method.longRunMaxShare
        return WorkoutClassifier.flaggedLongRunWeeks(plan).flatMap { i ->
            val weekVolume = plan.weekVolume(i)
            plan.week(i).filter { it.kind == WorkoutKind.LONG && it.date >= input.today && it.workout.doc != null }.mapNotNull { long ->
                val rest = weekVolume - long.volume
                val target = cap * rest / (1 - cap)
                if (long.volume <= target + VOLUME_EPSILON) return@mapNotNull null
                val longSteps = checkNotNull(long.workout.doc).steps
                val needed = long.volume - target
                // Only top-level easy running shrinks; when it cannot cover the cut, say so rather than claim the cap.
                val steps =
                    if (needed <= easyVolume(plan, longSteps) + VOLUME_EPSILON) shortened(plan, longSteps, needed) else null
                if (steps == null) return@mapNotNull longRunAdvisory(method, long, weekVolume, target, rest)
                RuleDraft(
                    ruleId = RuleIds.rule(2),
                    reason =
                        "The long run is ${percent(long.volume / weekVolume)}% of its week, above ${percent(cap)}%, in more weeks " +
                            "than the ${method.longRunExceptionAllowance} non-consecutive exceptions allow: shorten it to " +
                            "${formatVolume(method, target)}.",
                    citation = longRunCitation(method),
                    target = long,
                    afterSteps = steps,
                    currentValue = null,
                    proposedValue = null,
                    groupKey = LONG_RUN_GROUP,
                    comparedValues = listOf(formatDecimal(cap), formatVolume(method, rest)),
                )
            }
        }
    }

    private fun longRunAdvisory(
        method: TrainingMethod,
        long: ClassifiedWorkout,
        weekVolume: Double,
        target: Double,
        rest: Double,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(2),
            reason =
                "The long run on ${long.date} is ${percent(
                    long.volume / weekVolume,
                )}% of its week, above ${percent(method.longRunMaxShare)}%, " +
                    "in more weeks than the ${method.longRunExceptionAllowance} non-consecutive exceptions allow, and its easy running " +
                    "cannot be cut to ${formatVolume(method, target)}: restructure the run or add easy volume to the week.",
            citation = longRunCitation(method),
            target = null,
            afterSteps = null,
            currentValue = "long run ${formatVolume(method, long.volume)} on ${long.date}",
            proposedValue = "long run at most ${formatVolume(method, target)}",
            groupKey = LONG_RUN_GROUP,
            comparedValues =
                listOf(long.workout.id.toString(), long.date.toString(), formatDecimal(method.longRunMaxShare), formatVolume(method, rest)),
        )

    /**
     * Rule 5 (Daniels, with a race date): one advisory when a week out-builds the week three weeks before race week or
     * a later week fails to drop below the one before it; a week merely equal to the peak is fine (AC 57).
     */
    fun rule5(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val raceDate = input.raceDate ?: return emptyList()
        val start = plan.folder.startDate ?: return emptyList()
        if (plan.method.id != MethodId.DANIELS) return emptyList()
        val raceWeek = Math.floorDiv(ChronoUnit.DAYS.between(start, raceDate), DAYS_PER_WEEK.toLong()).toInt()
        val peak = raceWeek - PEAK_WEEKS_BEFORE_RACE
        val last = minOf(raceWeek, plan.weekCount - 1)
        if (peak < 0 || peak > last) return emptyList()
        val volumes = (0..last).map(plan::weekVolume)
        val above = (0..last).filter { volumes[it] > volumes[peak] + VOLUME_EPSILON }
        val flat = (peak + 1..last).filter { volumes[it] > volumes[it - 1] - VOLUME_EPSILON }
        if (above.isEmpty() && flat.isEmpty()) return emptyList()
        val method = plan.method
        val problems =
            above.map { "week of ${weekStart(start, it)} (${formatVolume(method, volumes[it])}) is above the peak" } +
                flat.map { "week of ${weekStart(start, it)} (${formatVolume(method, volumes[it])}) does not drop below the week before" }
        val highest = volumes.indices.maxBy { volumes[it] }
        return listOf(
            RuleDraft(
                ruleId = RuleIds.rule(5),
                reason =
                    "Volume should peak in the week of ${weekStart(start, peak)}, three weeks before race week, then fall every " +
                        "week: ${problems.joinToString("; ")}.",
                citation = PEAK_CITATION,
                target = null,
                afterSteps = null,
                currentValue = "peak ${formatVolume(method, volumes[highest])} in the week of ${weekStart(start, highest)}",
                proposedValue = "peak in the week of ${weekStart(start, peak)}, then lower every week to the race",
                groupKey = null,
                comparedValues = volumes.map { formatVolume(method, it) },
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

    private fun leftoverDraft(
        method: TrainingMethod,
        weekStart: LocalDate,
        volume: Double,
        ceiling: Double,
        left: Double,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(1),
            reason =
                "Week of $weekStart stays ${formatVolume(method, left)} over the ${formatVolume(method, ceiling)} ceiling even with " +
                    "the easy runs cut as far as they go (none below ${formatVolume(
                        method,
                        method.easyRunMinimum,
                    )}): drop a run or shorten a session.",
            citation = ceilingCitation(method),
            target = null,
            afterSteps = null,
            currentValue = formatVolume(method, volume),
            proposedValue = formatVolume(method, ceiling),
            groupKey = weekStart.toString(),
            comparedValues =
                listOf(weekStart.toString(), ceiling.toString(), formatVolume(method, volume), formatVolume(method, left)),
        )

    private fun weekStart(
        start: LocalDate,
        week: Int,
    ): LocalDate = start.plusDays(DAYS_PER_WEEK * week.toLong())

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

    private fun percent(share: Double): String = formatDecimal(share * PERCENT)
}
