package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalMove
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.HardDays
import com.runningcoach.domain.LaterRaceNote
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ReturnWindow
import com.runningcoach.domain.RevisionOp
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.hardDaysNextTo
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.weekIndexFrom
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate
import kotlin.math.abs

/**
 * The Away card (SPEC AC 61–68, 76–79, 83, 208–210, 214, 216): one for each away stretch, from the athlete's away periods
 * and UNAVAILABLE calendar spans, that the analysed plan was not built around (its record lists none with the same first
 * and last day) and that still changes a workout from its first changeable day, today, or tomorrow once today's run is
 * done (AnalysisInput.firstChangeableDay, REQUEST 14). It removes the stretch's workouts from that day, turns those in
 * its return window into one easy step each, moves a removed long run or session onto an easy run of its week where
 * the plan allows it, and moves a set goal. The race is never touched, nor is anything dated before that day.
 */
internal object AwayRule {
    fun drafts(input: AnalysisInput): List<RuleDraft> = cards(input) { away, stretch -> away.card(stretch) }

    /**
     * Every workout the Away cards of [input] change, as accepting them all would (SPEC AC 229): a realigned plan's
     * shifted workouts follow the away rules so.
     */
    fun changes(input: AnalysisInput): List<AwayChange> = cards(input) { away, stretch -> away.revision(stretch)?.changes }.flatten()

    /** [card] of each away stretch the analysed plan was not built around that has not ended before its first changeable day. */
    private fun <T : Any> cards(
        input: AnalysisInput,
        card: (Away, DateStretch) -> T?,
    ): List<T> {
        val plan = input.plan ?: return emptyList()
        val start = plan.folder.startDate?.toJavaLocalDate() ?: return emptyList()
        // A NORMAL span has no planning effect (SPEC AC 83).
        val spans = input.calendarSpans.filter { it.restricts }
        if (plan.workouts.isEmpty() || spans.isEmpty()) return emptyList()
        val availability =
            PlanAvailability(
                Availabilities.resolveRange(spans, spans.minOf { it.first }, spans.maxOf { it.last }),
            )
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
            .filter { it.last.toJavaLocalDate() >= input.firstChangeableDay && it !in recorded.awayStretches }
            .mapNotNull { card(away, it) }
    }
}

/**
 * V_pre for [stretch] from [plan]'s planned weeks (SPEC AC 35, 66, 135): the volume of the last full plan week ending
 * before it that is none of the [heldWeeks], a down week standing for the week it replaced as [intent] stores it; null
 * with none.
 */
internal fun plannedVPre(
    plan: AnalysedPlan,
    intent: PlanIntent,
    heldWeeks: Set<Int>,
    stretch: DateStretch,
): Double? {
    val volumes = (plan.leadInWeeks until plan.weekCount).associateWith { intent.replacedVolumes[it] ?: plan.weekVolume(it) }
    return GradedReturn.vPre(volumes, weekIndexFrom(checkNotNull(plan.folder.startDate), stretch.first), heldWeeks)
}

/**
 * A workout an Away card changes: removed when [replacement] is null, else rewritten in place as [replacement], whose text
 * Accept writes as [written]; null when it cannot be written, which leaves the card advisory.
 */
internal class AwayChange(
    val workout: ClassifiedWorkout,
    val replacement: PlanWorkout? = null,
    val written: String? = null,
)

/** The workouts an Away card changes, in date order, after its stretch with return [window] from [vPre], [moved] of them moved. */
private class AwayRevision(
    val changes: List<AwayChange>,
    val window: ReturnWindow?,
    val vPre: Double?,
    val moved: Int,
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
    private val windows = held.returnWindows(plan.requestedStartDate?.toKotlinLocalDate())
    private val heldWeeks = held.heldWeekIndexes(start.toKotlinLocalDate(), plan.requestedStartDate?.toKotlinLocalDate())

    // The workouts whose accepted unavailable or limited day applies: no card removes, changes or moves onto them (move
    // SPEC AC 123, 124).
    private val acknowledged =
        PlanDeviations.live(input.acceptedDeviations, plan).let { live ->
            plan.workouts
                .filter { PlanDeviations.acknowledges(live, Rule.AWAY, it.workout.id, it.date.toJavaLocalDate()) }
                .map { it.workout.id }
                .toSet()
        }

    /** What [stretch]'s card changes; null when it changes nothing. */
    fun revision(stretch: DateStretch): AwayRevision? {
        val upcoming =
            plan.workouts.filter {
                it.date >= input.firstChangeableDay.toKotlinLocalDate() && it.kind != WorkoutKind.RACE && it.workout.id !in acknowledged
            }
        val removed = upcoming.filter { it.date in stretch.first..stretch.last }
        val changes = removed.associate { it.workout.id to AwayChange(it) }.toMutableMap()
        val window = GradedReturn.window(stretch)
        val vPre = vPre(stretch)
        if (window != null) {
            upcoming
                .filter { window.covers(it.date) }
                .forEach { workout -> returned(workout, window, vPre)?.let { changes[workout.workout.id] = it } }
        }
        if (changes.isEmpty()) return null
        val moved = removed.filter { it.kind == WorkoutKind.LONG || it.kind == WorkoutKind.QUALITY }.count { move(it, changes) }
        val sorted = changes.values.sortedWith(compareBy<AwayChange> { it.workout.date }.thenBy { it.workout.workout.id })
        return AwayRevision(sorted, window, vPre, moved)
    }

    fun card(stretch: DateStretch): RuleDraft? {
        val revision = revision(stretch) ?: return null
        val sorted = revision.changes
        val window = revision.window
        val goal = goalMove(stretch)
        // A return running into the peak or taper suggests a later race, or realigning the plan to the race (AC 77), where
        // the plan is realigned at all (the analysis sets its realign input only then).
        val laterRace =
            input.raceDate?.takeIf { input.planIntent.planType.hasRace }?.let {
                LaterRaceNote.forRace(it.toKotlinLocalDate(), input.planIntent.peakWeeksBeforeRace, listOfNotNull(window))
            }
        return RuleDraft(
            ruleId = RuleIds.AWAY,
            reason = reason(stretch, window, revision.vPre, revision.moved),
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
            action =
                SuggestionAction.ReviseForAway(
                    stretch,
                    sorted.map(::op),
                    goal?.second,
                    laterRace,
                    realignOffered = laterRace != null && input.realignInput != null,
                ),
            planDiff =
                sorted.map {
                    PlanDiffLine(formatDisplayDate(it.workout.date.toJavaLocalDate()), it.workout.workout.name, it.replacement?.name)
                },
            notes = listOfNotNull(goal?.first),
            encodable = sorted.all { it.replacement == null || it.written != null },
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
    ): AwayChange? {
        val steps = workout.workout.doc?.steps ?: return null
        val pace = ownEasyPace(plan, workout) ?: return null
        // Without a V_pre or with one too small to give a whole unit there is nothing to cap to; the run keeps its volume.
        val cap =
            vPre
                ?.let {
                    GradedReturn.cap(
                        window,
                        workout.date,
                        it,
                        input.runsPerWeek,
                        method.volumeUnit,
                        plan.distanceUnit,
                    )
                }?.takeIf { it > 0 }
                ?.let { it * ProgressionRule.roundingUnit(method.volumeUnit, plan.distanceUnit) }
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

    /** [workout] with [after] as its steps, edited as the engine edits any workout ([RulesEngine.editedPlanWorkout]). */
    private fun rewritten(
        workout: ClassifiedWorkout,
        after: List<StepNode>,
    ): AwayChange {
        val (replacement, written) = RulesEngine.editedPlanWorkout(workout, after, method, plan.distanceUnit)
        return AwayChange(workout, replacement, written)
    }

    /**
     * V_pre for [stretch] (SPEC AC 35, 66): the planned volume of the last full plan week ending before it that holds no
     * away, limited or return-window day, a down week standing for the week it replaced as the plan's intent stores it;
     * else the plan's basis current volume, the athlete's for a plan without one.
     */
    private fun vPre(stretch: DateStretch): Double? =
        plannedVPre(plan, input.planIntent, heldWeeks, stretch)
            ?: input.planBasis?.currentVolume
            ?: input.athleteBasis.currentVolume

    /**
     * Moves the removed long run or session [moved] onto the easy run nearest it in its Mon–Sun week, the earlier on a
     * tie, dated from the first changeable day, unchanged by the card and on no away, limited or return-window day, when the plan still
     * [fits] with it there (SPEC AC 67, 68); whether it moved.
     */
    private fun move(
        moved: ClassifiedWorkout,
        changes: MutableMap<Long, AwayChange>,
    ): Boolean {
        val week = mondayOnOrBefore(moved.date)
        val target =
            plan.workouts
                .filter {
                    it.date >= input.firstChangeableDay.toKotlinLocalDate() &&
                        mondayOnOrBefore(it.date) == week &&
                        it.kind == WorkoutKind.EASY &&
                        it.workout.id !in changes &&
                        it.workout.id !in acknowledged &&
                        !blocked(it.date)
                }.minWithOrNull(
                    compareBy<ClassifiedWorkout> { abs(com.runningcoach.domain.daysBetweenLong(moved.date, it.date)) }.thenBy { it.date },
                )
                ?: return false
        // The moved workout is written as it reads: its own text, else its steps encoded (RulesEngine.snapshot).
        val text = RulesEngine.snapshot(moved.workout).text.takeIf { it.isNotBlank() }
        val replacement = target.workout.copy(name = moved.workout.name, description = moved.workout.description, doc = moved.workout.doc)
        val change = AwayChange(target, replacement, text)
        if (!fits(moved.kind, target.workout.id, changes + (target.workout.id to change))) return false
        changes[target.workout.id] = change
        return true
    }

    /** Whether [date] is away, limited or in a return window, where no workout moves (SPEC AC 67). */
    private fun blocked(date: kotlinx.datetime.LocalDate): Boolean =
        (held.awayStretches + held.limitedStretches).any { date in it.first..it.last } || windows.any { it.covers(date) }

    /**
     * Whether the plan with every one of [changes] applied keeps, for the [kind] of workout moved to [targetId] (SPEC
     * AC 68): its week's long-run share within the method's exceptions, every session of its week within the per-session
     * caps, no long run or session the day before or after it, and the method's taper windows before the race.
     */
    private fun fits(
        kind: WorkoutKind,
        targetId: Long,
        changes: Map<Long, AwayChange>,
    ): Boolean {
        val revised =
            WorkoutClassifier.classify(
                plan.folder,
                plan.workouts.mapNotNull { w -> changes[w.workout.id].let { if (it == null) w.workout else it.replacement } },
                method,
                input.raceDate,
                plan.paces,
                plan.requestedStartDate,
                plan.external,
                plan.distanceUnit,
                plan.walksCounted,
            )
        val placed = revised.workouts.single { it.workout.id == targetId }
        val share = placed.weekIndex !in WorkoutClassifier.judgedLongRunWeeks(revised, input.planIntent)
        val caps = revised.week(placed.weekIndex).filter { it.kind == WorkoutKind.QUALITY }.all { QualityRules.withinCaps(revised, it) }
        val spaced = revised.workouts.none { hardDaysNextTo(placed, it) }
        val tapered =
            input.raceDate?.let {
                !HardDays.inRaceWindow(method, kind, placed.date, it.toKotlinLocalDate(), input.planIntent.raceWeek)
            } ?: true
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
        if (!input.planIntent.planType.hasRace ||
            stretch.days < GradedReturn.LAYOFF_MIN_DAYS ||
            stretch.first.toJavaLocalDate() >= race
        ) {
            return null
        }
        val (line, update) = GoalMove.forStretch(goal, input.goalBeforeLayoff, stretch)
        return line.text to update
    }

    private fun reason(
        stretch: DateStretch,
        window: ReturnWindow?,
        vPre: Double?,
        moved: Int,
    ): String {
        val days = countOf(stretch.days, "day")
        val moves = if (moved > 0) "; a long run or session moves to an easy day of its week" else ""
        val shares =
            window
                ?.let { w ->
                    generateSequence(
                        w.first,
                    ) { it.plus(1, DateTimeUnit.DAY) }.takeWhile { it <= w.last }.mapNotNull { GradedReturn.share(w, it) }
                }?.distinct()
                ?.toList()
                .orEmpty()
        val back =
            when {
                window == null -> ""
                shares.isEmpty() || vPre == null -> "; runs in the ${window.stretch.days} days after are easy only"
                else ->
                    "; runs in the ${window.stretch.days} days after are easy only, each at most " +
                        "${shares.joinToString(
                            " then ",
                        ) { "${wholePercent(it)}%" }} of the ${formatVolume(method, vPre, plan.distanceUnit)} " +
                        "pre-away week over ${input.runsPerWeek} runs"
            }
        return "Away ${stretch.first.toJavaLocalDate().format(
            DAY_MONTH,
        )} – ${stretch.last.toJavaLocalDate().format(DAY_MONTH)} ($days): its workouts from " +
            "${if (input.firstChangeableDay == input.today) "today" else "tomorrow"} on are removed$moves$back."
    }

    private fun op(change: AwayChange): RevisionOp {
        val id = change.workout.workout.id
        // An advisory card's replacement is never written, so it carries the text the card previews.
        return change.replacement?.let { RevisionOp.Replace(id, it.name, change.written ?: it.description.orEmpty()) }
            ?: RevisionOp.Remove(id)
    }
}
