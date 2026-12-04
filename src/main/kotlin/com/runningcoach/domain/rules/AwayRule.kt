package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalMove
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.REMOVED_WORKOUT
import com.runningcoach.domain.ReturnWindow
import com.runningcoach.domain.RevisionOp
import com.runningcoach.domain.RevisionOpKind
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TitleDeriver
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutTextEditor
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.weekIndexFrom
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The Away card (SPEC AC 61–68, 76–79, 83, 208–210, 214, 216): one for each away stretch, from the athlete's away periods
 * and UNAVAILABLE calendar spans, that the analysed plan was not built around (its record lists none with the same first
 * and last day) and that still changes a workout after today. It removes the stretch's workouts after today, turns those
 * in its return window into one easy step each, moves a removed long run or session onto an easy run of its week where
 * the plan allows it, and moves a set goal. The race is never touched, and nothing dated today or earlier is.
 */
internal object AwayRule {
    fun drafts(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val start = plan.folder.startDate ?: return emptyList()
        // A NORMAL span has no planning effect (SPEC AC 83).
        val spans = input.calendarSpans.filter { it.restricts }
        if (plan.workouts.isEmpty() || spans.isEmpty()) return emptyList()
        val availability = PlanAvailability(Availabilities.resolveRange(spans, spans.minOf { it.first }, spans.maxOf { it.last }))
        val recorded = input.planIntent
        val away =
            Away(
                input,
                plan,
                start,
                PlanIntent(
                    awayStretches = (availability.awayStretches() + recorded.awayStretches).distinct(),
                    limitedStretches = availability.limitedStretches() + recorded.limitedStretches,
                ),
            )
        return availability
            .awayStretches()
            .filter { it.last > input.today && it !in recorded.awayStretches }
            .mapNotNull(away::card)
    }
}

/** A workout an Away card changes: removed when [replacement] is null, else rewritten in place as [replacement]. */
private class Change(
    val workout: ClassifiedWorkout,
    val replacement: PlanWorkout?,
)

/**
 * The Away cards of [input]'s [plan], whose folder starts on [start], around the time away [held]: every away stretch
 * resolved now or recorded on the plan, and every limited one, which no move lands on and V_pre leaves out (SPEC AC 35,
 * 67).
 */
private class Away(
    private val input: AnalysisInput,
    private val plan: AnalysedPlan,
    private val start: LocalDate,
    private val held: PlanIntent,
) {
    private val method = plan.method
    private val windows = held.awayStretches.mapNotNull(GradedReturn::window)
    private val heldWeeks = held.heldWeekIndexes(start, plan.requestedStartDate)

    fun card(stretch: DateStretch): RuleDraft? {
        val upcoming = plan.workouts.filter { it.date > input.today && it.kind != WorkoutKind.RACE }
        val removed = upcoming.filter { it.date in stretch.first..stretch.last }
        val changes = removed.associate { it.workout.id to Change(it, null) }.toMutableMap()
        val window = GradedReturn.window(stretch)
        val vPre = vPre(stretch)
        if (window != null) {
            upcoming
                .filter { window.covers(it.date) }
                .forEach { workout -> returned(workout, window, vPre)?.let { changes[workout.workout.id] = Change(workout, it) } }
        }
        if (changes.isEmpty()) return null
        val moved = removed.filter { it.kind == WorkoutKind.LONG || it.kind == WorkoutKind.QUALITY }.count { move(it, changes) }
        val sorted = changes.values.sortedWith(compareBy<Change> { it.workout.date }.thenBy { it.workout.workout.id })
        val goal = goalMove(stretch)
        return RuleDraft(
            ruleId = RuleIds.AWAY,
            reason = reason(stretch, window, vPre, moved),
            citation = LayoffRule.CITATION,
            target = null,
            afterSteps = null,
            currentValue = null,
            proposedValue = null,
            groupKey = null,
            // The stretch and the workouts it changes as they read now, so a rejected card returns only when one changes (AC 78).
            comparedValues =
                listOf(stretch.first.toString(), stretch.last.toString()) +
                    sorted.map { it.workout.workout }.flatMap { listOf(it.id.toString(), it.name, it.description.orEmpty()) },
            action = SuggestionAction.ReviseForAway(stretch, sorted.map(::op), goal?.second),
            planDiff =
                sorted.map {
                    PlanDiffLine(
                        formatDisplayDate(it.workout.date),
                        it.workout.workout.name,
                        it.replacement?.name ?: REMOVED_WORKOUT,
                    )
                },
            notes = listOfNotNull(goal?.first),
        )
    }

    /**
     * [workout] in the return [window] as one easy step at its own volume, capped after a stretch of 6 days or more by
     * the graded return from [vPre] (SPEC AC 65, 66); null when it already is no more than that, or has no steps or easy
     * pace to write it with.
     */
    private fun returned(
        workout: ClassifiedWorkout,
        window: ReturnWindow,
        vPre: Double?,
    ): PlanWorkout? {
        val steps = workout.workout.doc?.steps ?: return null
        val pace = ownEasyPace(plan, workout) ?: return null
        // Without a V_pre or with one too small to give a whole unit there is nothing to cap to; the run keeps its volume.
        val cap = vPre?.let { GradedReturn.cap(window, workout.date, it, input.runsPerWeek, method.volumeUnit) }?.takeIf { it > 0.0 }
        val volume = cap?.let { minOf(workout.volume, it) } ?: workout.volume
        val single = steps.singleOrNull() as? LeafStep
        if (workout.kind == WorkoutKind.EASY &&
            single != null &&
            WorkoutClassifier.leafZone(single) == Zone.E &&
            workout.volume <= volume + VOLUME_EPSILON
        ) {
            return null
        }
        return rewritten(workout, listOf(easyLeaf(plan, volume, pace)))
    }

    /** [workout] with [after] as its steps, titled from them and written as its own text edited line by line. */
    private fun rewritten(
        workout: ClassifiedWorkout,
        after: List<StepNode>,
    ): PlanWorkout {
        val before = checkNotNull(workout.workout.doc).steps
        val text = workout.workout.description?.let { WorkoutTextEditor.edit(it, before, after) } ?: WorkoutEncoder.encode(after)
        return workout.workout.copy(
            name = TitleDeriver.derive(WorkoutDoc(after), null, method.titleStyle),
            description = text,
            doc = WorkoutDoc(after),
        )
    }

    /**
     * V_pre for [stretch] (SPEC AC 35, 66): the planned volume of the last full plan week ending before it that holds no
     * away, limited or return-window day, a down week standing for the week it replaced as the plan's intent stores it;
     * else the plan's basis current volume, the athlete's for a plan without one.
     */
    private fun vPre(stretch: DateStretch): Double? {
        val before = minOf(weekIndexFrom(start, stretch.first), plan.weekCount)
        val week = (plan.leadInWeeks until before).lastOrNull { it !in heldWeeks }
        return week?.let { input.planIntent.replacedVolumes[it] ?: plan.weekVolume(it) }
            ?: input.planBasis?.currentVolume
            ?: input.athleteBasis.currentVolume
    }

    /**
     * Moves the removed long run or session [moved] onto the easy run nearest it in its Mon–Sun week, the earlier on a
     * tie, dated after today, unchanged by the card and on no away, limited or return-window day, when the plan still
     * [fits] with it there (SPEC AC 67, 68); whether it moved.
     */
    private fun move(
        moved: ClassifiedWorkout,
        changes: MutableMap<Long, Change>,
    ): Boolean {
        val week = mondayOnOrBefore(moved.date)
        val target =
            plan.workouts
                .filter {
                    it.date > input.today &&
                        mondayOnOrBefore(it.date) == week &&
                        it.kind == WorkoutKind.EASY &&
                        it.workout.id !in changes &&
                        !blocked(it.date)
                }.minWithOrNull(compareBy<ClassifiedWorkout> { abs(ChronoUnit.DAYS.between(moved.date, it.date)) }.thenBy { it.date })
                ?: return false
        val change =
            Change(target, target.workout.copy(name = moved.workout.name, description = moved.workout.description, doc = moved.workout.doc))
        if (!fits(moved.kind, target.workout.id, changes + (target.workout.id to change))) return false
        changes[target.workout.id] = change
        return true
    }

    /** Whether [date] is away, limited or in a return window, where no workout moves (SPEC AC 67). */
    private fun blocked(date: LocalDate): Boolean =
        (held.awayStretches + held.limitedStretches).any { date in it.first..it.last } || windows.any { it.covers(date) }

    /**
     * Whether the plan with every one of [changes] applied keeps, for the [kind] of workout moved to [targetId] (SPEC
     * AC 68): its week's long-run share within the method's exceptions, every session of its week within the per-session
     * caps, no long run or session the day before or after it, and the method's taper windows before the race.
     */
    private fun fits(
        kind: WorkoutKind,
        targetId: Long,
        changes: Map<Long, Change>,
    ): Boolean {
        val revised =
            WorkoutClassifier.classify(
                plan.folder,
                plan.workouts.mapNotNull { w -> changes[w.workout.id].let { if (it == null) w.workout else it.replacement } },
                method,
                input.raceDate,
                plan.paces,
                plan.requestedStartDate,
            )
        val placed = revised.workouts.single { it.workout.id == targetId }
        val share = placed.weekIndex !in WorkoutClassifier.flaggedLongRunWeeks(revised, intent = input.planIntent)
        val caps = revised.week(placed.weekIndex).filter { it.kind == WorkoutKind.QUALITY }.all { QualityRules.withinCaps(revised, it) }
        val spaced =
            revised.workouts.none {
                it !== placed &&
                    (it.kind == WorkoutKind.LONG || it.kind == WorkoutKind.QUALITY) &&
                    abs(ChronoUnit.DAYS.between(placed.date, it.date)) == 1L
            }
        val minDays = if (kind == WorkoutKind.LONG) method.longRunMinDaysBeforeRace else method.qualityMinDaysBeforeRace
        val tapered = input.raceDate?.let { ChronoUnit.DAYS.between(placed.date, it) !in 0 until minDays } ?: true
        return share && caps && spaced && tapered
    }

    /**
     * The goal line and the goal it moves to for a Race plan with a goal, when [stretch] is a layoff before race day
     * (SPEC AC 214, 216): rule 0's line from the goal before the layoff it overlaps, if one moved it; a stretch over 28
     * days asks for a new race and moves nothing.
     */
    private fun goalMove(stretch: DateStretch): Pair<String, GoalUpdate?>? {
        val goal = input.goalTimeSec ?: return null
        val race = input.raceDate ?: return null
        if (!input.planIntent.planType.hasRace || stretch.days < GradedReturn.LAYOFF_MIN_DAYS || stretch.first >= race) return null
        val before = input.goalBeforeLayoff?.takeIf { it.overlaps(stretch.first, stretch.last) }?.goalSec ?: goal
        val line = GoalMove.line(goal, before, listOf(stretch.days))
        return line.text to line.movedSec?.let { GoalUpdate(it, GoalBeforeLayoff(stretch.first, before, stretch.last)) }
    }

    private fun reason(
        stretch: DateStretch,
        window: ReturnWindow?,
        vPre: Double?,
        moved: Int,
    ): String {
        val days = "${stretch.days} ${if (stretch.days == 1) "day" else "days"}"
        val moves = if (moved > 0) "; a long run or session moves to an easy day of its week" else ""
        val shares =
            window
                ?.let { w ->
                    generateSequence(w.first) { it.plusDays(1) }.takeWhile { it <= w.last }.mapNotNull { GradedReturn.share(w, it) }
                }?.distinct()
                ?.toList()
                .orEmpty()
        val back =
            when {
                window == null -> ""
                shares.isEmpty() || vPre == null -> "; runs in the ${window.stretch.days} days after are easy only"
                else ->
                    "; runs in the ${window.stretch.days} days after are easy only, each at most " +
                        "${shares.joinToString(" then ") { "${(it * PERCENT).roundToInt()}%" }} of the ${formatVolume(method, vPre)} " +
                        "pre-away week over ${input.runsPerWeek} runs"
            }
        return "Away ${stretch.first.format(DAY_MONTH)} – ${stretch.last.format(DAY_MONTH)} ($days): its workouts after today are " +
            "removed$moves$back."
    }

    private fun op(change: Change): RevisionOp =
        change.replacement?.let { RevisionOp(change.workout.workout.id, RevisionOpKind.REPLACE, it.name, it.description) }
            ?: RevisionOp(change.workout.workout.id, RevisionOpKind.REMOVE)

    private companion object {
        // Float tolerance on volume comparisons, so a run already at its cap is not edited again.
        const val VOLUME_EPSILON = 1e-6
        const val PERCENT = 100
    }
}
