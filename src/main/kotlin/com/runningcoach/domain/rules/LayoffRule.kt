package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import java.time.LocalDate
import kotlin.math.floor
import kotlin.math.roundToInt

/** `R/AGENTS.md` §6 rule 0: after six or more days missed, rebuild with easy running before anything else. */
internal object LayoffRule {
    /** The fewest missed days that trigger the rule, and the shortest run-free gap that counts as a layoff. */
    const val MIN_GAP_DAYS = 6

    // Complete weeks before the gap whose mean sets the return volume.
    private const val PRE_BREAK_WEEKS = 4L

    // Share of pre-break weekly volume in the first half of the return window, then after it.
    private const val FIRST_HALF_SHARE = 0.50
    private const val SECOND_HALF_SHARE = 0.75

    // The goal slows 1% per full week missed; past four weeks, pick a new race instead.
    private const val DAYS_PER_WEEK = 7
    private const val NEW_RACE_AFTER_DAYS = 28

    private const val PERCENT = 100

    // Daniels runs are capped to a tenth of a mile, Singles runs to a whole minute.
    private const val TENTH_MILE_M = METERS_PER_MILE / 10

    // Keeps a cap that is a whole unit in exact arithmetic from flooring one unit short.
    private const val FLOOR_SLACK = 1e-9

    private const val CITATION =
        "Daniels' Running Formula ch. 9 (after time off, return at half then three quarters of prior volume; " +
            "a week off costs little fitness, so move the goal rather than the paces)"

    /** A layoff of [days] missed days, the first on [start] and the last on [end]. */
    private data class Gap(
        val start: LocalDate,
        val end: LocalDate,
        val days: Int,
    )

    /**
     * Rule 0 for a layoff of at least [MIN_GAP_DAYS] [missedDays] whose return window (the layoff's length again, from
     * the day after its last) reaches today (AC 38, 42). Every planned run in the window from today becomes one easy
     * step capped at the pre-break mean week × 50% (first half, rounded up) or 75% per run (AC 39, 40), plus one goal
     * advisory (AC 41). Without a complete pre-break week only one advisory is given (AC 43).
     */
    fun rule0(input: AnalysisInput): List<RuleDraft> {
        val gap = layoff(input) ?: return emptyList()
        val windowStart = gap.end.plusDays(1)
        val windowEnd = gap.end.plusDays(gap.days.toLong())
        if (windowEnd < input.today) return emptyList()
        val plan = input.plan ?: return listOf(goalDraft(gap))
        val method = plan.method
        val mean = preBreakMean(input, method, gap.start) ?: return listOf(noBaselineDraft(gap))
        // A baseline too small to give even the first-half run a whole unit sizes nothing: never propose an empty run.
        if (floorToUnit(mean * FIRST_HALF_SHARE / input.runsPerWeek, method) <= 0.0) return listOf(noBaselineDraft(gap))
        val firstHalfEnd = windowStart.plusDays((gap.days + 1) / 2 - 1L)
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
                            "Back from ${gap.days} missed days: easy running only through $windowEnd, this run at most " +
                                "${formatVolume(method, cap)} (${percent(share)}% of the pre-break ${formatVolume(method, mean)} week " +
                                "over ${input.runsPerWeek} runs). Pace bands stay as they are.",
                        citation = CITATION,
                        target = workout,
                        afterSteps = after,
                        currentValue = null,
                        proposedValue = null,
                        groupKey = gap.start.toString(),
                        comparedValues = listOf(gap.days.toString(), formatVolume(method, cap)),
                    )
                }
        return runs + goalDraft(gap)
    }

    /** The [missedDays], when there are at least [MIN_GAP_DAYS] of them. */
    private fun layoff(input: AnalysisInput): Gap? {
        val missed = missedDays(input)
        return if (missed.size < MIN_GAP_DAYS) null else Gap(missed.min(), missed.max(), missed.size)
    }

    /**
     * The latest run gap's days and every day before today in the window that a SICK or INJURED span covers, run or
     * not, each once (AC 36); holidays add none (AC 38).
     */
    internal fun missedDays(input: AnalysisInput): Set<LocalDate> {
        val gapDays = latestGap(input)?.let { daysFrom(it.start, it.end) }.orEmpty()
        val spanDays =
            input.calendarSpans
                .filter { it.kind.illness }
                .flatMap { daysFrom(maxOf(it.first, input.activitiesFrom), minOf(it.last, input.today.minusDays(1))) }
        return (gapDays + spanDays).toSet()
    }

    /** [first] through [last], none when [last] is before [first]. */
    private fun daysFrom(
        first: LocalDate,
        last: LocalDate,
    ): List<LocalDate> = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.toList()

    /** The most recent run-free stretch of at least [MIN_GAP_DAYS] days before today with a run before it, within the window. */
    private fun latestGap(input: AnalysisInput): Gap? {
        val runDays =
            input.activities
                .filter(Analytics::countsForVolume)
                .map { it.startDateLocal.toLocalDate() }
                .toSet()
        var end: LocalDate? = null
        var days = 0
        var day = input.today.minusDays(1)
        while (day >= input.activitiesFrom) {
            if (day in runDays) {
                if (end != null && days >= MIN_GAP_DAYS) return Gap(day.plusDays(1), end, days)
                end = null
                days = 0
            } else {
                end = end ?: day
                days++
            }
            day = day.minusDays(1)
        }
        // A stretch reaching the window start has no run before it on record, so it is no layoff to return from.
        return null
    }

    /** Mean volume of the up to four complete Monday–Sunday weeks right before [gapStart] inside the window; null if none. */
    private fun preBreakMean(
        input: AnalysisInput,
        method: TrainingMethod,
        gapStart: LocalDate,
    ): Double? {
        val lastWeek = mondayOnOrBefore(gapStart).minusWeeks(1)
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

    private fun goalDraft(gap: Gap): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(0),
            reason = "${gap.days} days missed (${gap.start} to ${gap.end}). ${goalAdvice(gap)}",
            citation = CITATION,
            target = null,
            afterSteps = null,
            currentValue = "current race goal",
            proposedValue = proposedGoal(gap),
            groupKey = null,
            comparedValues = listOf(gap.start.toString(), gap.days.toString()),
        )

    private fun noBaselineDraft(gap: Gap): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.rule(0),
            reason =
                "${gap.days} days missed (${gap.start} to ${gap.end}), but no complete week of running before them " +
                    "to size the return from: run easy only for the next ${gap.days} days and build gradually. ${goalAdvice(gap)}",
            citation = CITATION,
            target = null,
            afterSteps = null,
            currentValue = "${gap.days} missed days, no pre-break week on record",
            proposedValue = "easy running only for ${gap.days} days; ${proposedGoal(gap)}",
            groupKey = null,
            comparedValues = listOf(gap.start.toString(), gap.days.toString()),
        )

    private fun goalAdvice(gap: Gap): String =
        if (gap.days > NEW_RACE_AFTER_DAYS) {
            "Too much fitness is lost to race the current goal; choose a new race."
        } else {
            "Move the goal about 1% slower per full week missed, not the pace bands."
        }

    private fun proposedGoal(gap: Gap): String =
        when {
            gap.days > NEW_RACE_AFTER_DAYS -> "choose a new race"
            gap.days < DAYS_PER_WEEK -> "keep the race goal"
            else -> "race goal ${gap.days / DAYS_PER_WEEK}% slower"
        }

    private fun percent(share: Double): Int = (share * PERCENT).roundToInt()
}
