package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.HardDays
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.daysBetweenLong
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.formatPace
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.leaves
import com.runningcoach.domain.wireText
import kotlinx.datetime.LocalDate

/**
 * The checks only calendar workouts that are not part of a plan get (DOMAIN "Calendar workouts"), beside the plan rules
 * that need no plan intent: no long run or session the day after another one, no run on a day the athlete is away or
 * unavailable, and no step faster than the athlete's current fitness allows. They read the whole schedule and edit only
 * its loose workouts, never one of [AnalysisInput.fixedWorkoutIds].
 */
internal object CalendarRules {
    /**
     * A step is too fast once its fast edge is this far ahead of its band's: the calendar's off-target tolerance, so a
     * pace rounded to a whole second, or a band's edge written a few seconds quicker, is not flagged. App default (no book
     * source).
     */
    const val PACE_TOLERANCE_SEC_PER_MI = 5.0

    private const val HARD_DAYS_CITATION =
        "Daniels' Running Formula ch. 13 (hard days need easy days between them); app default (no book source): no long " +
            "run or session the day before or after another one"

    private const val AWAY_CITATION = "App default (no book source): no running on a day you are away or unavailable"

    private const val PACE_CITATION =
        "Daniels' Running Formula ch. 5 (train at the paces your current VDOT gives, not those of a fitness you hope to reach)"

    /**
     * Hard days: walking the schedule's long runs, sessions and races in date order (a race being a race-named workout
     * or one of the athlete's calendar races, [AnalysisInput.raceDays], which count as hard days but never as load), one
     * the day after the last one kept ([HardDays.nextTo]) makes a pair; a loose session of the pair from today, the later
     * one when both are, becomes easy running of the same duration, as rule 6 makes an extra session. A pair whose only
     * loose workout from today is a long run, which easy running would not change, gets an advisory to move it. A pair in
     * which nothing can change is left to its own plan.
     */
    fun hardDays(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val editable = { h: Hard -> h.workout != null && h.date >= input.today && h.workout.workout.id !in input.fixedWorkoutIds }
        val workouts =
            plan.workouts
                .filter { HardDays.isHard(it.kind) || it.kind == WorkoutKind.RACE }
                .map { Hard(it.date, it.workout.id, describe(it), it) }
        val races = input.raceDays.map { (date, name) -> Hard(date, Long.MIN_VALUE, "the race $name on ${formatShortDate(date)}", null) }
        val hard = (workouts + races).sortedWith(compareBy({ it.date }, { it.id }))
        var kept: Hard? = null
        val drafts = mutableListOf<RuleDraft>()
        for (h in hard) {
            val before = kept
            if (before == null || daysBetweenLong(before.date, h.date) != 1L) {
                kept = h
                continue
            }
            val pair = listOf(h, before)
            val target =
                pair.firstOrNull { it.workout?.kind == WorkoutKind.QUALITY && editable(it) }
                    ?: pair.firstOrNull { it.workout?.kind == WorkoutKind.LONG && editable(it) }
            val other = if (target === h) before else h
            when {
                target == null -> kept = h
                target.workout?.kind == WorkoutKind.QUALITY -> {
                    drafts += easedSession(plan, checkNotNull(target.workout), other)
                    if (target === before) kept = h
                }
                else -> {
                    drafts += moveAdvisory(plan, checkNotNull(target.workout), other)
                    kept = h
                }
            }
        }
        return drafts
    }

    /** A hard day: a long run, session or race on [date], [describe]d, with its [workout] when it is one of the schedule's. */
    private class Hard(
        val date: LocalDate,
        val id: Long,
        val describe: String,
        val workout: ClassifiedWorkout?,
    )

    private fun easedSession(
        plan: AnalysedPlan,
        session: ClassifiedWorkout,
        other: Hard,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.HARD_DAYS,
            reason =
                "${session.workout.name} on ${formatShortDate(session.date)} is a hard day next to ${other.describe}: " +
                    "run it as easy running of the same duration, so an easy day sits between them.",
            citation = HARD_DAYS_CITATION,
            target = session,
            afterSteps = listOf(easyOfEqualDuration(plan, session)),
            currentValue = null,
            proposedValue = null,
            groupKey = null,
            comparedValues = listOf(other.date.toString(), other.describe),
        )

    private fun moveAdvisory(
        plan: AnalysedPlan,
        long: ClassifiedWorkout,
        other: Hard,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.HARD_DAYS,
            reason =
                "${long.workout.name} on ${formatShortDate(long.date)} is a long run next to ${other.describe}: move one of " +
                    "them so an easy day sits between them.",
            citation = HARD_DAYS_CITATION,
            target = null,
            afterSteps = null,
            currentValue = "${describe(long)} next to ${other.describe}",
            proposedValue = "an easy day between them",
            groupKey = null,
            comparedValues = listOf(long.workout.id.toString(), long.date.toString(), other.date.toString(), plan.folder.id.toString()),
            date = long.date,
            subject = long,
        )

    private fun describe(w: ClassifiedWorkout): String {
        val kind =
            when (w.kind) {
                WorkoutKind.LONG -> "the long run"
                WorkoutKind.RACE -> "the race"
                else -> "the session"
            }
        return "$kind ${w.workout.name} on ${formatShortDate(w.date)}"
    }

    /**
     * Each loose workout from today on a day the athlete's spans make UNAVAILABLE (an away period, or a sick, injured or
     * holiday event): an advisory to take it off the calendar or move it, as no workout edit makes a day free. A LIMITED
     * day's workouts are the Limited card's.
     */
    fun unavailableDays(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val spans = input.calendarSpans.filter { it.restricts }
        if (spans.isEmpty()) return emptyList()
        return plan.workouts
            .filter { it.date >= input.today && it.workout.id !in input.fixedWorkoutIds }
            .mapNotNull { workout ->
                if (Availabilities.resolve(spans, workout.date).availability != Availability.UNAVAILABLE) return@mapNotNull null
                val span = spans.first { it.covers(workout.date) && it.effectiveAvailability == Availability.UNAVAILABLE }
                RuleDraft(
                    ruleId = RuleIds.AWAY,
                    reason =
                        "${workout.workout.name} on ${formatShortDate(workout.date)} falls on ${span.noteName}, when you are " +
                            "unavailable: take it off the calendar or move it to a day you can run.",
                    citation = AWAY_CITATION,
                    target = null,
                    afterSteps = null,
                    currentValue = "${workout.workout.name} on ${formatShortDate(workout.date)}",
                    proposedValue = "no run that day",
                    groupKey = null,
                    comparedValues =
                        listOf(
                            workout.workout.id.toString(),
                            workout.date.toString(),
                            span.first.toString(),
                            span.last.toString(),
                        ),
                    date = workout.date,
                    subject = workout,
                )
            }
    }

    /**
     * Paces for current fitness, with a current VDOT ([AnalysisInput.anchorVdot]) only: each loose workout from today whose
     * paced steps are faster than their band at that VDOT by more than [PACE_TOLERANCE_SEC_PER_MI] is re-paced to the
     * band; a step stating one pace ([LeafStep.statedPace]) is judged, and quoted, by that pace. A step's band is the zone its label states ([WorkoutClassifier.statedZone]), E for a warm-up or cool-down,
     * and for a step that states none the fastest, R, so only a pace beyond all of the athlete's training paces is
     * flagged; recoveries, strides and hill sprints are never judged.
     */
    fun paces(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val vdot = input.anchorVdot ?: return emptyList()
        val bands = plan.method.bands(vdot)
        return plan.workouts
            .filter { it.date >= input.today && it.workout.id !in input.fixedWorkoutIds }
            .mapNotNull { workout ->
                val steps = workout.workout.doc?.steps ?: return@mapNotNull null
                val fast =
                    workout.workout.doc
                        .leaves()
                        .mapNotNull { leaf -> bandOf(leaf, bands)?.let { (zone, band) -> Triple(leaf, zone, band) } }
                        .filter { (leaf, _, band) -> tooFast(leaf, band) }
                if (fast.isEmpty()) return@mapNotNull null
                val repaced = fast.associate { (leaf, _, band) -> leaf to leaf.copy(pace = band, statedPace = null) }
                val (leaf, zone, band) = fast.minBy { (leaf, _, band) -> fastest(leaf) - band.fastSecPerMi }
                val unit = plan.distanceUnit
                RuleDraft(
                    ruleId = RuleIds.PACE,
                    reason =
                        "${workout.workout.name} on ${formatShortDate(workout.date)} asks for ${pace(fastest(leaf), unit)}, " +
                            "faster than your current ${zoneName(zone)} pace of ${band.wireText(unit)} (VDOT ${formatOneDecimal(vdot)}" +
                            "${input.anchorName?.let { " from $it" }.orEmpty()}): run it at your current paces.",
                    citation = PACE_CITATION,
                    target = workout,
                    afterSteps = steps.map { repace(it, repaced) },
                    currentValue = null,
                    proposedValue = null,
                    groupKey = null,
                    comparedValues = listOf(formatDecimal(vdot)) + fast.map { (l, _, b) -> "${l.pace}>${b.fastSecPerMi}" },
                )
            }
    }

    /** The zone [leaf] is judged in and that zone's band in [bands]; null for a step not judged or a zone with no band. */
    private fun bandOf(
        leaf: LeafStep,
        bands: MethodBands,
    ): Pair<Zone, PaceBand>? {
        if (leaf.pace == null) return null
        val stated = WorkoutClassifier.statedZone(leaf)
        val warm = leaf.intensity == StepIntensity.WARMUP || leaf.intensity == StepIntensity.COOLDOWN
        val zone = stated ?: if (warm) Zone.E else Zone.R
        val band =
            when (zone) {
                Zone.E -> bands.e
                Zone.M -> bands.m
                Zone.T -> bands.t
                Zone.I -> bands.i
                Zone.R -> bands.r
                Zone.SUB_T -> listOfNotNull(bands.subT3, bands.subT6, bands.subT10).minByOrNull { it.fastSecPerMi }
                Zone.STRIDE, Zone.HILL, Zone.REST -> null
            }
        return band?.let { zone to it }
    }

    private fun tooFast(
        leaf: LeafStep,
        band: PaceBand,
    ): Boolean = fastest(leaf) < band.fastSecPerMi - PACE_TOLERANCE_SEC_PER_MI

    /** The fastest pace [leaf] asks for in sec/mi: the one pace it states, else its range's fast edge. */
    private fun fastest(leaf: LeafStep): Double = leaf.statedPace ?: checkNotNull(leaf.pace).fastSecPerMi

    private fun repace(
        node: StepNode,
        repaced: Map<LeafStep, LeafStep>,
    ): StepNode =
        when (node) {
            is LeafStep -> repaced[node] ?: node
            is RepeatBlock -> node.copy(steps = node.steps.map { repaced[it] ?: it })
        }

    private fun pace(
        secPerMi: Double,
        unit: DistanceUnit,
    ): String = "${formatPace(secPerMi * unit.metres / METERS_PER_MILE)}/${unit.label}"

    private fun zoneName(zone: Zone): String =
        when (zone) {
            Zone.E -> "easy"
            Zone.M -> "marathon"
            Zone.T -> "threshold"
            Zone.I -> "interval"
            Zone.R -> "fastest (repetition)"
            Zone.SUB_T -> "sub-threshold"
            Zone.STRIDE, Zone.HILL, Zone.REST -> zone.name.lowercase()
        }
}
