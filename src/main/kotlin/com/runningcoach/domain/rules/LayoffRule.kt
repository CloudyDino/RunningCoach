package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalMove
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ReturnWindow
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.stretchesOf
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** `R/AGENTS.md` §6 rule 0: after six or more days missed, rebuild with easy running before anything else. */
internal object LayoffRule {
    // Complete weeks before the layoff whose mean sets the return volume.
    private const val PRE_BREAK_WEEKS = 4L

    // The goal card's value when the goal stands, and past four weeks.
    private const val KEEP_GOAL = "keep the race goal"
    private const val NEW_RACE = "choose a new race"

    // Also the Realign card's, for a layoff past four weeks (SPEC AC 137).
    const val NEW_RACE_ADVICE = "Too much fitness is lost to race the current goal; $NEW_RACE."

    // Also the Away card's: the same graded return and goal move.
    const val CITATION =
        "Daniels' Running Formula ch. 9 (after time off, return at half then three quarters of prior volume; " +
            "a week off costs little fitness, so move the goal rather than the paces)"

    /**
     * Rule 0 for the latest of the [missedStretches] with at least [GradedReturn.LAYOFF_MIN_DAYS] days, the layoff, when
     * its return window (its length again, from the day after its last) reaches today (AC 38, 42). Every planned run in the window
     * from today becomes one easy step capped per run by the graded return: the pre-break mean week × 50% then 75% after
     * up to 28 days, × 33%, 50% then 75% after more (AC 39, 40, AC 231), never with strides, plus one goal card when a
     * goal is set (AC 41, 84). Without a complete pre-break week only one advisory is given (AC 43), followed by the
     * goal card when a goal is set. A plan realigned around this layoff, whose record stores it, already returns from it,
     * so only the goal card is given (SPEC AC 235); a plan built after it gives no card at all ([layoff]).
     */
    fun rule0(input: AnalysisInput): List<RuleDraft> {
        val layoff = layoff(input) ?: return emptyList()
        val days = layoff.days
        // A layoff is long enough for a halves or thirds window, so every day of the window has a share.
        val window = ReturnWindow(layoff)
        val plan = input.plan?.takeUnless { input.planIntent.realignedAround(layoff) } ?: return listOfNotNull(goalDraft(layoff, input))
        val method = plan.method
        val mean = preBreakMean(input, method, layoff.first.toJavaLocalDate()) ?: return noBaseline(layoff, input)

        fun shareOn(date: kotlinx.datetime.LocalDate) = checkNotNull(GradedReturn.share(window, date))

        val distanceUnit = plan.distanceUnit

        fun capFor(share: Double) =
            GradedReturn.cap(share, mean, input.runsPerWeek, method.volumeUnit, distanceUnit) *
                ProgressionRule.roundingUnit(method.volumeUnit, distanceUnit)
        // A baseline too small to give even the window's first run a whole unit sizes nothing: never propose an empty run.
        if (capFor(shareOn(window.first)) <= 0.0) return noBaseline(layoff, input)
        val runs =
            plan.workouts
                .filter {
                    it.date in maxOf(window.first, input.today.toKotlinLocalDate())..window.last &&
                        it.workout.doc != null
                }.mapNotNull { workout ->
                    val share = shareOn(workout.date)
                    val cap = capFor(share)
                    val after = listOf(easyLeaf(plan, minOf(workout.volume, cap), ownEasyPace(plan, workout)))
                    if (after == workout.workout.doc?.steps) return@mapNotNull null
                    RuleDraft(
                        ruleId = RuleIds.rule(0),
                        reason =
                            "Back from $days missed days: easy running only through ${formatShortDate(
                                window.last.toJavaLocalDate(),
                            )}, this run at most " +
                                "${formatVolume(
                                    method,
                                    cap,
                                    distanceUnit,
                                )} (${wholePercent(share)}% of the pre-break ${formatVolume(method, mean, distanceUnit)} week " +
                                "over ${input.runsPerWeek} runs). Pace bands stay as they are.",
                        citation = CITATION,
                        target = workout,
                        afterSteps = after,
                        currentValue = null,
                        proposedValue = null,
                        groupKey = layoff.first.toString(),
                        comparedValues = listOf(days.toString(), formatVolume(method, cap, distanceUnit)),
                    )
                }
        return runs + listOfNotNull(goalDraft(layoff, input))
    }

    /**
     * The layoff: the latest of the [missedStretches] with at least [GradedReturn.LAYOFF_MIN_DAYS] days, when its return
     * window (its length again, from the day after its last) reaches today and the analysed plan was not built after it
     * (`PlanIntent.builtAfter`); else null.
     */
    fun layoff(input: AnalysisInput): DateStretch? =
        missedStretches(input)
            .firstOrNull { it.days >= GradedReturn.LAYOFF_MIN_DAYS }
            ?.takeIf {
                ReturnWindow(it).last >= input.today.toKotlinLocalDate() &&
                    !input.planIntent.builtAfter(it, input.today.toKotlinLocalDate())
            }

    /**
     * Every stretch of consecutive missed days before today in the window, latest first. A day is missed when it has no
     * counted run or an UNAVAILABLE SICK or INJURED span covers it, run or not (AC 36, AC 18); holidays, away periods and
     * NORMAL or LIMITED illness spans cover none (AC 38), and neither does an away stretch the analysed plan was built
     * around, which its record lists (SPEC AC 74), but for the days of the layoff it was realigned around, which stay
     * missed (AC 235), nor a day the applied plan prescribes as rest between planned runs that were done
     * ([prescribedRest], QA-7). Separate stretches never add up: only one stretch can be a
     * layoff. A stretch reaching the window start has no run before
     * it on record, so it is only kept when a span covers that first day (the span began before the window).
     */
    internal fun missedStretches(input: AnalysisInput): List<DateStretch> {
        val yesterday = input.today.minusDays(1)
        val runDays =
            input.activities
                .filter(Analytics::countsForVolume)
                .map { it.startDateLocal.date.toJavaLocalDate() }
                .toSet()
        val illDays =
            input.calendarSpans
                .filter { it.stopsTraining }
                .flatMap {
                    it.days(input.activitiesFrom.toKotlinLocalDate(), yesterday.toKotlinLocalDate()).map { day ->
                        day.toJavaLocalDate()
                    }
                }.toSet()
        val intent = input.planIntent
        val planned = { day: LocalDate ->
            intent.awayStretches.any { day.toKotlinLocalDate() in it.first..it.last } &&
                intent.realignedLayoff?.let { day.toKotlinLocalDate() in it.first..it.last } != true
        }
        val rest = prescribedRest(input, runDays)
        val missed =
            generateSequence(input.activitiesFrom) { it.plusDays(1) }
                .takeWhile { it <= yesterday }
                .filter { (it in illDays || (it !in runDays && it !in rest)) && !planned(it) }
                .toList()
        return stretchesOf(missed.map { it.toKotlinLocalDate() })
            .filter { it.first.toJavaLocalDate() != input.activitiesFrom || input.activitiesFrom in illDays }
            .reversed()
    }

    /**
     * The days before today the applied plan built here ([Revisable.YES]) prescribes as rest and the athlete kept to
     * (QA-7): each day from the plan's first day (its requested start, else its first workout) that holds no workout,
     * when the planned workout before it in the plan, if any, was run (a counted run on its day, among [runDays]) and so
     * was the one after it, unless that one is not due yet (today or later). A Post-race plan's prescribed rest starts
     * the day after its race ([PlanIntent.recoveryFrom]), so the run-free days between the race and a plan starting
     * later are kept rest too (batch A COR-5). A Post-race plan's run-free days, and any other day the plan leaves empty,
     * are then not missed; a planned run not done leaves the empty days beside it missed, so a real layoff counts in full.
     */
    private fun prescribedRest(
        input: AnalysisInput,
        runDays: Set<LocalDate>,
    ): Set<LocalDate> {
        val plan = input.plan?.takeIf { input.revisable == Revisable.YES } ?: return emptySet()
        val planned = plan.workouts.map { it.date.toJavaLocalDate() }.toSortedSet()
        if (planned.isEmpty()) return emptySet()
        val start = plan.requestedStartDate?.toJavaLocalDate() ?: planned.first()
        val first =
            input.planIntent.recoveryFrom
                ?.toJavaLocalDate()
                ?.plusDays(1)
                ?.takeIf { it < start } ?: start
        val yesterday = input.today.minusDays(1)
        val done = { day: LocalDate -> day >= input.today || day in runDays }
        return generateSequence(first) { it.plusDays(1) }
            .takeWhile { it <= yesterday }
            .filter { day ->
                day !in planned &&
                    planned.headSet(day).lastOrNull()?.let(done) != false &&
                    planned.tailSet(day).firstOrNull()?.let(done) != false
            }.toSet()
    }

    /**
     * Mean volume of the up to four complete Monday–Sunday weeks right before [layoffStart] inside the window; null if
     * none. A realigned plan returns from the layoff at it too (SPEC AC 135).
     */
    fun preBreakMean(
        input: AnalysisInput,
        method: TrainingMethod,
        layoffStart: LocalDate,
    ): Double? {
        val lastWeek = mondayOnOrBefore(layoffStart).minusWeeks(1)
        val weeks =
            Analytics
                .weeklyVolumes(input.activities, lastWeek.minusWeeks(PRE_BREAK_WEEKS - 1).toKotlinLocalDate(), lastWeek.toKotlinLocalDate())
                .filter { it.weekStart >= input.activitiesFrom.toKotlinLocalDate() }
        if (weeks.isEmpty()) return null
        return weeks.sumOf { it.volume(method.volumeUnit) } / weeks.size
    }

    /**
     * The goal card, or null with no goal set: there is no goal to move. It moves the goal 1% per full week missed from the goal before this layoff, rounded half-up to the whole second, and
     * accepting stores it (AC 84); a goal that already allows for the weeks missed, or a layoff past four weeks, leaves
     * nothing to accept. The goal before this layoff is the stored one when it was moved for a layoff sharing a day with
     * this one, so the same days never move the goal twice, however this layoff's first or last day has shifted since.
     */
    private fun goalDraft(
        layoff: DateStretch,
        input: AnalysisInput,
    ): RuleDraft? {
        val goal = input.goalTimeSec ?: return null
        val weeks = GoalMove.weeksAway(layoff.days)
        val weeksMissed = "${countOf(weeks, "full week")} missed"
        val current = "Goal ${formatDuration(goal.toLong())}"
        val detail = "$weeksMissed (${layoff.days} days, ${formatShortDate(
            layoff.first.toJavaLocalDate(),
        )} to ${formatShortDate(layoff.last.toJavaLocalDate())})"
        if (layoff.days > GoalMove.NEW_RACE_AFTER_DAYS) {
            return goalCard(layoff, "$current, $detail. $NEW_RACE_ADVICE", current, NEW_RACE, goal)
        }
        val (line, update) = GoalMove.forStretch(goal, input.goalBeforeLayoff, layoff)
        if (update == null) return goalCard(layoff, "${line.text}, $detail.", current, KEEP_GOAL, goal)
        return goalCard(
            layoff,
            "${line.text}, $detail. Pace bands stay as they are.",
            current,
            formatDuration(update.goalSec.toLong()),
            goal,
            SuggestionAction.StoreGoal(update),
        )
    }

    /** A goal card for [layoff]; the [goal] it compared is part of its fingerprint. */
    private fun goalCard(
        layoff: DateStretch,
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
            comparedValues = listOf(layoff.first.toString(), layoff.days.toString(), goal.toString()),
            action = action,
        )

    /** The advisory for a layoff with no pre-break week to size the return from (AC 43), then the goal card when a goal is set. */
    private fun noBaseline(
        layoff: DateStretch,
        input: AnalysisInput,
    ): List<RuleDraft> {
        val advisory =
            RuleDraft(
                ruleId = RuleIds.rule(0),
                reason =
                    "${layoff.days} days missed (${formatShortDate(
                        layoff.first.toJavaLocalDate(),
                    )} to ${formatShortDate(layoff.last.toJavaLocalDate())}), but no complete " +
                        "week of running " +
                        "before them to size the return from: run easy only for the next ${layoff.days} days and build gradually.",
                citation = CITATION,
                target = null,
                afterSteps = null,
                currentValue = "${layoff.days} missed days, no pre-break week on record",
                proposedValue = "easy running only for ${layoff.days} days",
                groupKey = null,
                comparedValues = listOf(layoff.first.toString(), layoff.days.toString()),
            )
        return listOfNotNull(advisory, goalDraft(layoff, input))
    }
}
