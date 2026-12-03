package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatRaceTime
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.floor
import kotlin.math.roundToInt

/** `R/AGENTS.md` §6 rule 0: after six or more days missed, rebuild with easy running before anything else. */
internal object LayoffRule {
    /** The fewest consecutive missed days that make a layoff. */
    const val MIN_MISSED_DAYS = 6

    // Complete weeks before the layoff whose mean sets the return volume.
    private const val PRE_BREAK_WEEKS = 4L

    // Share of pre-break weekly volume in the first half of the return window, then after it.
    private const val FIRST_HALF_SHARE = 0.50
    private const val SECOND_HALF_SHARE = 0.75

    // The goal slows 1% per full week missed; past four weeks, pick a new race instead.
    private const val DAYS_PER_WEEK = 7
    private const val NEW_RACE_AFTER_DAYS = 28

    private const val PERCENT = 100

    // The goal card's values without a goal, and when the goal stands.
    private const val NO_GOAL = "no goal set"
    private const val KEEP_GOAL = "keep the race goal"

    // Daniels runs are capped to a tenth of a mile, Singles runs to a whole minute.
    private const val TENTH_MILE_M = METERS_PER_MILE / 10

    // Keeps a cap that is a whole unit in exact arithmetic from flooring one unit short.
    private const val FLOOR_SLACK = 1e-9

    private const val CITATION =
        "Daniels' Running Formula ch. 9 (after time off, return at half then three quarters of prior volume; " +
            "a week off costs little fitness, so move the goal rather than the paces)"

    /** A layoff: [missedDays] consecutive missed days, [first] through [last]. */
    internal data class Layoff(
        val first: LocalDate,
        val last: LocalDate,
    ) {
        val missedDays: Int get() = ChronoUnit.DAYS.between(first, last).toInt() + 1
    }

    /**
     * Rule 0 for the latest of the [missedStretches] with at least [MIN_MISSED_DAYS] days, the layoff, when its return
     * window (its length again, from the day after its last) reaches today (AC 38, 42). Every planned run in the window from today becomes one easy
     * step capped at the pre-break mean week × 50% (first half, rounded up) or 75% per run (AC 39, 40), plus one goal
     * card (AC 41, 84, 86). Without a complete pre-break week only one advisory is given (AC 43), followed by the goal
     * card when a goal is set.
     */
    fun rule0(input: AnalysisInput): List<RuleDraft> {
        val layoff = missedStretches(input).firstOrNull { it.missedDays >= MIN_MISSED_DAYS } ?: return emptyList()
        val days = layoff.missedDays
        val windowStart = layoff.last.plusDays(1)
        val windowEnd = layoff.last.plusDays(days.toLong())
        if (windowEnd < input.today) return emptyList()
        val plan = input.plan ?: return listOf(goalDraft(layoff, input))
        val method = plan.method
        val mean = preBreakMean(input, method, layoff.first) ?: return noBaseline(layoff, input)
        // A baseline too small to give even the first-half run a whole unit sizes nothing: never propose an empty run.
        if (floorToUnit(mean * FIRST_HALF_SHARE / input.runsPerWeek, method) <= 0.0) return noBaseline(layoff, input)
        val firstHalfEnd = windowStart.plusDays((days + 1) / 2 - 1L)
        val runs =
            plan.workouts
                .filter { it.date in maxOf(windowStart, input.today)..windowEnd && it.workout.doc != null }
                .mapNotNull { workout ->
                    val share = if (workout.date <= firstHalfEnd) FIRST_HALF_SHARE else SECOND_HALF_SHARE
                    val cap = floorToUnit(mean * share / input.runsPerWeek, method)
                    // The workout keeps its own easy pace ("pace bands stay as they are"); the plan's only without one.
                    val ownEasy = WorkoutClassifier.labelledPaces(listOf(workout.workout))[Zone.E] ?: plan.paces[Zone.E]
                    val after = listOf(easyLeaf(plan, minOf(workout.volume, cap), ownEasy))
                    if (after == workout.workout.doc?.steps) return@mapNotNull null
                    RuleDraft(
                        ruleId = RuleIds.rule(0),
                        reason =
                            "Back from $days missed days: easy running only through $windowEnd, this run at most " +
                                "${formatVolume(method, cap)} (${percent(share)}% of the pre-break ${formatVolume(method, mean)} week " +
                                "over ${input.runsPerWeek} runs). Pace bands stay as they are.",
                        citation = CITATION,
                        target = workout,
                        afterSteps = after,
                        currentValue = null,
                        proposedValue = null,
                        groupKey = layoff.first.toString(),
                        comparedValues = listOf(days.toString(), formatVolume(method, cap)),
                    )
                }
        return runs + goalDraft(layoff, input)
    }

    /**
     * Every stretch of consecutive missed days before today in the window, latest first. A day is missed when it has no
     * counted run or a SICK or INJURED span covers it, run or not (AC 36); holidays cover none (AC 38). Separate
     * stretches never add up: only one stretch can be a layoff. A stretch reaching the window start has no run before
     * it on record, so it is only kept when a span covers that first day (the span began before the window).
     */
    internal fun missedStretches(input: AnalysisInput): List<Layoff> {
        val yesterday = input.today.minusDays(1)
        val runDays =
            input.activities
                .filter(Analytics::countsForVolume)
                .map { it.startDateLocal.toLocalDate() }
                .toSet()
        val illDays =
            input.calendarSpans
                .filter { it.kind.illness }
                .flatMap { it.days(input.activitiesFrom, yesterday) }
                .toSet()
        val stretches = mutableListOf<Layoff>()
        var last: LocalDate? = null
        var day = yesterday
        while (day >= input.activitiesFrom) {
            if (day !in runDays || day in illDays) {
                last = last ?: day
            } else if (last != null) {
                stretches += Layoff(day.plusDays(1), last)
                last = null
            }
            day = day.minusDays(1)
        }
        if (last != null && input.activitiesFrom in illDays) stretches += Layoff(input.activitiesFrom, last)
        return stretches
    }

    /** Mean volume of the up to four complete Monday–Sunday weeks right before [layoffStart] inside the window; null if none. */
    private fun preBreakMean(
        input: AnalysisInput,
        method: TrainingMethod,
        layoffStart: LocalDate,
    ): Double? {
        val lastWeek = mondayOnOrBefore(layoffStart).minusWeeks(1)
        val weeks =
            Analytics
                .weeklyVolumes(input.activities, lastWeek.minusWeeks(PRE_BREAK_WEEKS - 1), lastWeek)
                .filter { it.weekStart >= input.activitiesFrom }
        if (weeks.isEmpty()) return null
        return weeks.sumOf {
            when (method.volumeUnit) {
                VolumeUnit.DISTANCE_M -> it.distanceM
                VolumeUnit.TIME_SEC -> it.movingTimeSec.toDouble()
            }
        } / weeks.size
    }

    private fun floorToUnit(
        volume: Double,
        method: TrainingMethod,
    ): Double {
        val unit =
            when (method.volumeUnit) {
                VolumeUnit.DISTANCE_M -> TENTH_MILE_M
                VolumeUnit.TIME_SEC -> SECONDS_PER_MINUTE.toDouble()
            }
        return floor(volume / unit + FLOOR_SLACK) * unit
    }

    /**
     * The goal card. With no goal set it says so and gives the general advice (AC 86). With one it moves the goal 1% per
     * full week missed from the goal before this layoff, rounded half-up to the whole second, and accepting stores it
     * (AC 84); a goal that already allows for the weeks missed, or a layoff past four weeks, leaves nothing to accept.
     */
    private fun goalDraft(
        layoff: Layoff,
        input: AnalysisInput,
    ): RuleDraft {
        val goal =
            input.goalTimeSec
                ?: return goalCard(
                    layoff,
                    "${layoff.missedDays} days missed (${layoff.first} to ${layoff.last}). No goal is set. ${goalAdvice(layoff)}",
                    NO_GOAL,
                    proposedGoal(layoff),
                    null,
                )
        val weeks = layoff.missedDays / DAYS_PER_WEEK
        val weeksMissed = "$weeks full ${if (weeks == 1) "week" else "weeks"} missed"
        val current = "Goal ${formatRaceTime(goal.toLong())}"
        val detail = "$weeksMissed (${layoff.missedDays} days, ${layoff.first} to ${layoff.last})"
        if (layoff.missedDays > NEW_RACE_AFTER_DAYS) {
            return goalCard(layoff, "$current, $detail. ${goalAdvice(layoff)}", current, proposedGoal(layoff), goal)
        }
        val before = input.goalBeforeLayoff?.takeIf { it.layoffStart == layoff.first }?.goalSec ?: goal
        val adjusted = (before * (PERCENT + weeks) + PERCENT / 2) / PERCENT
        if (adjusted == goal) return goalCard(layoff, "$current stays, $detail.", current, KEEP_GOAL, goal)
        val proposed = formatRaceTime(adjusted.toLong())
        return goalCard(
            layoff,
            "$current → $proposed, $detail. Pace bands stay as they are.",
            current,
            proposed,
            goal,
            GoalUpdate(adjusted, GoalBeforeLayoff(layoff.first, before)),
        )
    }

    /** A goal card for [layoff]; the [goal] it compared, when set, is part of its fingerprint. */
    private fun goalCard(
        layoff: Layoff,
        reason: String,
        current: String,
        proposed: String,
        goal: Int?,
        update: GoalUpdate? = null,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(0),
            reason = reason,
            citation = CITATION,
            target = null,
            afterSteps = null,
            currentValue = current,
            proposedValue = proposed,
            groupKey = null,
            comparedValues = listOfNotNull(layoff.first.toString(), layoff.missedDays.toString(), goal?.toString()),
            goalUpdate = update,
        )

    /** The advisory for a layoff with no pre-break week to size the return from; a set goal gets its own card. */
    private fun noBaseline(
        layoff: Layoff,
        input: AnalysisInput,
    ): List<RuleDraft> =
        if (input.goalTimeSec == null) {
            listOf(noBaselineDraft(layoff, withGoalAdvice = true))
        } else {
            listOf(noBaselineDraft(layoff, withGoalAdvice = false), goalDraft(layoff, input))
        }

    private fun noBaselineDraft(
        layoff: Layoff,
        withGoalAdvice: Boolean,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(0),
            reason =
                "${layoff.missedDays} days missed (${layoff.first} to ${layoff.last}), but no complete week of running " +
                    "before them to size the return from: run easy only for the next ${layoff.missedDays} days and build " +
                    "gradually." + if (withGoalAdvice) " ${goalAdvice(layoff)}" else "",
            citation = CITATION,
            target = null,
            afterSteps = null,
            currentValue = "${layoff.missedDays} missed days, no pre-break week on record",
            proposedValue = "easy running only for ${layoff.missedDays} days" + if (withGoalAdvice) "; ${proposedGoal(layoff)}" else "",
            groupKey = null,
            comparedValues = listOf(layoff.first.toString(), layoff.missedDays.toString()),
        )

    private fun goalAdvice(layoff: Layoff): String =
        if (layoff.missedDays > NEW_RACE_AFTER_DAYS) {
            "Too much fitness is lost to race the current goal; choose a new race."
        } else {
            "Move the goal about 1% slower per full week missed, not the pace bands."
        }

    private fun proposedGoal(layoff: Layoff): String =
        when {
            layoff.missedDays > NEW_RACE_AFTER_DAYS -> "choose a new race"
            layoff.missedDays < DAYS_PER_WEEK -> KEEP_GOAL
            else -> "race goal ${layoff.missedDays / DAYS_PER_WEEK}% slower"
        }

    private fun percent(share: Double): Int = (share * PERCENT).roundToInt()
}
