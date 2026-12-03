package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.Availability
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalMove
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** `R/AGENTS.md` §6 rule 0: after six or more days missed, rebuild with easy running before anything else. */
internal object LayoffRule {
    /** The fewest consecutive missed days that make a layoff. */
    const val MIN_MISSED_DAYS = GradedReturn.LAYOFF_MIN_DAYS

    // Complete weeks before the layoff whose mean sets the return volume.
    private const val PRE_BREAK_WEEKS = 4L

    // The goal slows 1% per full week missed; past four weeks, pick a new race instead.
    private const val NEW_RACE_AFTER_DAYS = GoalMove.NEW_RACE_AFTER_DAYS

    private const val PERCENT = 100

    // The goal card's value when the goal stands, and past four weeks.
    private const val KEEP_GOAL = "keep the race goal"
    private const val NEW_RACE = "choose a new race"
    private const val NEW_RACE_ADVICE = "Too much fitness is lost to race the current goal; $NEW_RACE."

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
     * window (its length again, from the day after its last) reaches today (AC 38, 42). Every planned run in the window
     * from today becomes one easy step capped per run by the graded return: the pre-break mean week × 50% then 75% after
     * up to 28 days, × 33%, 50% then 75% after more (AC 39, 40, AC 231), never with strides, plus one goal card when a
     * goal is set (AC 41, 84). Without a complete pre-break week only one advisory is given (AC 43), followed by the
     * goal card when a goal is set.
     */
    fun rule0(input: AnalysisInput): List<RuleDraft> {
        val layoff = missedStretches(input).firstOrNull { it.missedDays >= MIN_MISSED_DAYS } ?: return emptyList()
        val days = layoff.missedDays
        val window = GradedReturn.window(layoff.first, layoff.last) ?: return emptyList()
        if (window.last < input.today) return emptyList()
        val plan = input.plan ?: return listOfNotNull(goalDraft(layoff, input))
        val method = plan.method
        val mean = preBreakMean(input, method, layoff.first) ?: return noBaseline(layoff, input)
        // A baseline too small to give even the window's first run a whole unit sizes nothing: never propose an empty run.
        val firstCap = GradedReturn.cap(window, window.first, mean, input.runsPerWeek, method.volumeUnit) ?: 0.0
        if (firstCap <= 0.0) return noBaseline(layoff, input)
        val runs =
            plan.workouts
                .filter { it.date in maxOf(window.first, input.today)..window.last && it.workout.doc != null }
                .mapNotNull { workout ->
                    val share = GradedReturn.share(window, workout.date) ?: return@mapNotNull null
                    val cap = GradedReturn.cap(window, workout.date, mean, input.runsPerWeek, method.volumeUnit) ?: return@mapNotNull null
                    // The workout keeps its own easy pace ("pace bands stay as they are"); the plan's only without one.
                    val ownEasy = WorkoutClassifier.labelledPaces(listOf(workout.workout))[Zone.E] ?: plan.paces[Zone.E]
                    val after = listOf(easyLeaf(plan, minOf(workout.volume, cap), ownEasy))
                    if (after == workout.workout.doc?.steps) return@mapNotNull null
                    RuleDraft(
                        ruleId = RuleIds.rule(0),
                        reason =
                            "Back from $days missed days: easy running only through ${window.last}, this run at most " +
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
        return runs + listOfNotNull(goalDraft(layoff, input))
    }

    /**
     * Every stretch of consecutive missed days before today in the window, latest first. A day is missed when it has no
     * counted run or an UNAVAILABLE SICK or INJURED span covers it, run or not (AC 36, AC 18); holidays, away periods and
     * NORMAL or LIMITED illness spans cover none (AC 38). Separate stretches never add up: only one stretch can be a
     * layoff. A stretch reaching the window start has no run before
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
                .filter { it.kind.illness && it.effectiveAvailability == Availability.UNAVAILABLE }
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

    /**
     * The goal card, or null with no goal set: there is no goal to move. It moves the goal 1% per full week missed from the goal before this layoff, rounded half-up to the whole second, and
     * accepting stores it (AC 84); a goal that already allows for the weeks missed, or a layoff past four weeks, leaves
     * nothing to accept. The goal before this layoff is the stored one when it was moved for a layoff sharing a day with
     * this one, so the same days never move the goal twice, however this layoff's first or last day has shifted since.
     */
    private fun goalDraft(
        layoff: Layoff,
        input: AnalysisInput,
    ): RuleDraft? {
        val goal = input.goalTimeSec ?: return null
        val weeks = GoalMove.weeksAway(layoff.missedDays)
        val weeksMissed = "$weeks full ${if (weeks == 1) "week" else "weeks"} missed"
        val current = "Goal ${formatDuration(goal.toLong())}"
        val detail = "$weeksMissed (${layoff.missedDays} days, ${layoff.first} to ${layoff.last})"
        if (layoff.missedDays > NEW_RACE_AFTER_DAYS) {
            return goalCard(layoff, "$current, $detail. $NEW_RACE_ADVICE", current, NEW_RACE, goal)
        }
        val before = input.goalBeforeLayoff?.takeIf { it.overlaps(layoff.first, layoff.last) }?.goalSec ?: goal
        val line = GoalMove.line(goal, before, listOf(layoff.missedDays))
        val adjusted = line.movedSec ?: return goalCard(layoff, "${line.text}, $detail.", current, KEEP_GOAL, goal)
        return goalCard(
            layoff,
            "${line.text}, $detail. Pace bands stay as they are.",
            current,
            formatDuration(adjusted.toLong()),
            goal,
            SuggestionAction.StoreGoal(GoalUpdate(adjusted, GoalBeforeLayoff(layoff.first, before, layoff.last))),
        )
    }

    /** A goal card for [layoff]; the [goal] it compared is part of its fingerprint. */
    private fun goalCard(
        layoff: Layoff,
        reason: String,
        current: String,
        proposed: String,
        goal: Int,
        action: SuggestionAction? = null,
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
            comparedValues = listOf(layoff.first.toString(), layoff.missedDays.toString(), goal.toString()),
            action = action,
        )

    /** The advisory for a layoff with no pre-break week to size the return from (AC 43), then the goal card when a goal is set. */
    private fun noBaseline(
        layoff: Layoff,
        input: AnalysisInput,
    ): List<RuleDraft> {
        val advisory =
            RuleDraft(
                ruleId = RuleIds.rule(0),
                reason =
                    "${layoff.missedDays} days missed (${layoff.first} to ${layoff.last}), but no complete week of running " +
                        "before them to size the return from: run easy only for the next ${layoff.missedDays} days and build gradually.",
                citation = CITATION,
                target = null,
                afterSteps = null,
                currentValue = "${layoff.missedDays} missed days, no pre-break week on record",
                proposedValue = "easy running only for ${layoff.missedDays} days",
                groupKey = null,
                comparedValues = listOf(layoff.first.toString(), layoff.missedDays.toString()),
            )
        return listOfNotNull(advisory, goalDraft(layoff, input))
    }

    private fun percent(share: Double): Int = (share * PERCENT).roundToInt()
}
