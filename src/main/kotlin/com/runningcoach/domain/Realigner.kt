package com.runningcoach.domain

import com.runningcoach.domain.rules.AwayRule
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.LimitedRule
import com.runningcoach.domain.rules.RuleDraft
import com.runningcoach.domain.rules.plannedVPre
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** How a Base or Maintenance plan is realigned (SPEC AC 141): its workouts moved later, or rebuilt from tomorrow. */
enum class RealignOption { SHIFT_LATER, REBUILD }

/**
 * What an applied plan's record says it was built from, beyond what the analysis reads (SPEC AC 134, 143): its race
 * distance (null without a race), run days, long-run day, peak ceiling and down-week interval (null: Off).
 */
data class RealignInput(
    val raceDistanceM: Double?,
    val runDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val peakCeiling: Double?,
    val downWeekEvery: Int?,
)

/**
 * A realigned plan (SPEC AC 133–148): rebuilt from tomorrow ([plan]) or the applied plan's workouts moved later
 * ([shifted], read from the Monday on or before tomorrow), with its [intent]; null both while there is none to propose.
 * [diff] compares it with the applied plan week by week, and [failingChecks] names each check it fails. A Race plan
 * races on [raceDate]; a Base or Maintenance plan offers [options], [option] the one taken. [notes] are what the card
 * says besides, [goal] the moved goal its record stores, and [layoff] rule 0's layoff it returns from, if any.
 */
data class RealignProposal(
    val plan: GeneratedPlan?,
    val shifted: AnalysedPlan?,
    val intent: PlanIntent,
    val diff: List<PlanDiffLine>,
    val failingChecks: List<String>,
    val options: List<RealignOption>,
    val option: RealignOption?,
    val raceDate: LocalDate?,
    val notes: List<String>,
    val goal: GoalUpdate?,
    val layoff: DateStretch?,
) {
    /** Whether Accept may write it: a plan that passes every check (SPEC AC 140, 145). */
    val acceptable: Boolean get() = (plan != null || shifted != null) && failingChecks.isEmpty()
}

/**
 * Realigns an applied plan to the athlete as of today (SPEC AC 133–148, 228–230). A Race plan is generated again from
 * tomorrow to its race date, kept unless moved, from today's basis and anchor, returning first from rule 0's layoff and
 * every recent away stretch. A Base or Maintenance plan is rebuilt from tomorrow, or, after a layoff, has its workouts
 * from the layoff's first day moved later by whole weeks. Never mutates its input, and the same input always gives
 * the same proposal.
 */
object Realigner {
    /** The card's note when the race is too close to realign to (SPEC AC 140). */
    const val TOO_CLOSE = "Fewer than 6 weeks to the race: move the race date to realign"

    // A diff side for a week without workouts.
    private const val NO_WORKOUTS = "No workouts"

    // The week index, from a realigned folder's start, of the calendar week before it.
    private const val LAST_WEEK = -1

    /**
     * The realigned plan for [input], an analysis whose [AnalysisInput.realignInput] is set, racing on [raceDate] when
     * given, else on the plan's own, and taking [option] when offered, else the first offered.
     */
    fun propose(
        input: AnalysisInput,
        raceDate: LocalDate? = null,
        option: RealignOption? = null,
    ): RealignProposal {
        val realign = checkNotNull(input.realignInput) { "Only a plan that can be realigned is" }
        val plan = checkNotNull(input.plan) { "A realigned plan has one to realign" }
        val type = input.planIntent.planType
        val layoff = LayoffRule.layoff(input)
        val race = if (type.hasRace) raceDate ?: checkNotNull(input.raceDate) { "A Race plan has a race date" } else null
        val options =
            if (type.hasRace) emptyList() else listOfNotNull(RealignOption.SHIFT_LATER.takeIf { layoff != null }, RealignOption.REBUILD)
        val taken = option?.takeIf { it in options } ?: options.firstOrNull()
        val built =
            if (taken == RealignOption.SHIFT_LATER) {
                shiftLater(input, realign, plan, checkNotNull(layoff))
            } else {
                rebuild(input, realign, plan, race, layoff)
            }
        val goal = race?.let { goal(input, built.away, layoff, it) }
        val proposed = built.plan?.workouts?.map { Triple(it.date, it.name, it.volume) } ?: built.shifted?.let(::upcoming)
        val notes =
            listOfNotNull(
                LayoffRule.NEW_RACE_ADVICE.takeIf { race != null && layoff != null && layoff.days > GoalMove.NEW_RACE_AFTER_DAYS },
                race?.let { PlanNotes.raceDayNote(input.calendarSpans, it) },
            ) + built.notes + listOfNotNull(goal?.first)
        return RealignProposal(
            plan = built.plan,
            shifted = built.shifted,
            intent = built.intent,
            diff = proposed?.let { diff(plan.method, upcoming(plan).filter { it.first > input.today }, it, input.today) }.orEmpty(),
            failingChecks = built.failing,
            options = options,
            option = taken,
            raceDate = race,
            notes = notes,
            goal = goal?.second,
            layoff = layoff,
        )
    }

    /** The fingerprint of the automatic card for [layoff] (SPEC AC 147): rejecting the card on request stores it too. */
    fun fingerprint(layoff: DateStretch): String = fingerprint(RuleIds.REALIGN, null, "", comparedValues(layoff))

    /** What the card for [layoff] compares: its first and last day, so a rejected card returns only for another (AC 147). */
    internal fun comparedValues(layoff: DateStretch): List<String> = listOf(layoff.first.toString(), layoff.last.toString())

    /**
     * What a realignment builds: the [plan] or the [shifted] workouts with their [intent], the checks it fails, its notes,
     * and the [away] stretches it was built around.
     */
    private class Built(
        val plan: GeneratedPlan? = null,
        val shifted: AnalysedPlan? = null,
        val intent: PlanIntent = PlanIntent.NONE,
        val failing: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
        val away: List<DateStretch> = emptyList(),
    )

    /**
     * [plan] generated again of its own type from tomorrow (SPEC AC 134, 135, 143): a Race plan to [race], a Base plan to
     * its last full week or 6 full weeks, whichever is longer, a Maintenance plan for its 16 weeks; with the record's
     * request values, today's basis and anchor, and the away and limited days resolved today, returning first from
     * [layoff] and from every away stretch whose return window reaches tomorrow. A race closer than 6 plan weeks gives
     * none (AC 140).
     */
    private fun rebuild(
        input: AnalysisInput,
        realign: RealignInput,
        plan: AnalysedPlan,
        race: LocalDate?,
        layoff: DateStretch?,
    ): Built {
        val today = input.today
        val tomorrow = today.plusDays(1)
        val goal =
            when (input.planIntent.planType) {
                PlanType.RACE -> {
                    val date = checkNotNull(race)
                    if (date <= today || PlanRequestValidator.planWeeks(tomorrow, date) < PlanRequestValidator.PLAN_WEEKS.first) {
                        return Built(notes = listOf(TOO_CLOSE))
                    }
                    PlanGoalInput.Race(date, checkNotNull(realign.raceDistanceM) { "A Race plan's record has its distance" })
                }
                PlanType.BASE -> PlanGoalInput.Base(baseWeeks(plan, tomorrow))
                PlanType.MAINTENANCE -> PlanGoalInput.Maintenance
                PlanType.POST_RACE -> error("A Post-race plan is not realigned")
            }
        val recorded = listOfNotNull(layoff) + input.planIntent.awayStretches
        val around =
            PlanAvailability.around(
                input.calendarSpans,
                input.activitiesFrom,
                tomorrow,
                checkNotNull(goal.goal()).lastDay(tomorrow),
                recorded.flatMap { it.first.datesUntil(it.last.plusDays(1)).toList() },
            )
        val held =
            input.planIntent
                .copy(awayStretches = (input.planIntent.awayStretches + around.awayStretches()).distinct())
                .heldWeekIndexes(checkNotNull(plan.folder.startDate), plan.requestedStartDate)
        val vPre =
            around.earlierStretches
                .mapNotNull { stretch ->
                    val known =
                        if (layoff != null && stretch.first <= layoff.last && stretch.last >= layoff.first) {
                            LayoffRule.preBreakMean(input, plan.method, layoff.first)
                        } else {
                            plannedVPre(plan, input.planIntent, held, stretch)
                        }
                    known?.let { stretch.first to it }
                }.toMap()
        val basis = input.athleteBasis
        val request =
            PlanRequest(
                name = plan.folder.name,
                method = plan.method,
                anchor = input.anchor,
                goal = goal,
                startDate = tomorrow,
                runsPerWeek = input.runsPerWeek,
                unavailableDays = DayOfWeek.entries.toSet() - realign.runDays,
                longRunDay = realign.longRunDay,
                volumeCeiling = realign.peakCeiling,
                today = today,
                currentVolume = basis.currentVolume,
                establishedVolume = basis.establishedVolume,
                recentLongestRun = basis.recentLongestRun,
                recentInjury = basis.recentInjury,
                goalTimeSec = input.goalTimeSec.takeIf { race != null },
                downWeekEvery = realign.downWeekEvery,
                availability = around.copy(earlierVPre = vPre),
                limitedWeekdays = input.planIntent.limitedWeekdays,
            )
        return when (val validation = PlanRequestValidator.validate(request)) {
            is PlanValidation.Ok -> {
                val generated = PlanGenerator.generate(validation.spec)
                val realigned = generated.copy(intent = generated.intent.copy(realignedLayoff = layoff))
                val checks =
                    RulesEngine.planChecks(realigned, today).failing() + PlanVerifier.preWrite(realigned, today).failing.map { it.name }
                Built(
                    plan = realigned,
                    intent = realigned.intent,
                    failing = checks,
                    notes = listOfNotNull(realigned.laterRaceNote?.message()),
                    away = around.awayStretches(),
                )
            }
            is PlanValidation.Invalid -> Built(failing = validation.errors.map { it.message })
            is PlanValidation.Blocked -> Built(failing = listOf(validation.message))
        }
    }

    /**
     * Full weeks of a Base plan rebuilt from [start]: through the last full week of [plan] when at least 6 remain, else
     * 6 (SPEC AC 143).
     */
    private fun baseWeeks(
        plan: AnalysedPlan,
        start: LocalDate,
    ): Int {
        val monday = mondayOnOrBefore(start)
        val lastWeek = checkNotNull(plan.folder.startDate).plusWeeks(plan.weekCount - 1L)
        return maxOf(weekIndexFrom(monday, lastWeek) + 1 - leadInWeeks(monday, start), PlanRequestValidator.BASE_WEEKS.first)
    }

    /**
     * [plan]'s workouts from [layoff]'s first day moved D = 7⌈d/7⌉ days later, those landing on or before today dropped
     * (SPEC AC 142), read from the Monday on or before tomorrow. The runs in the layoff's return window are capped as
     * rule 0 caps them (AC 33, 34), and then those on limited and away days and in away stretches' return windows
     * follow the Limited and Away cards (AC 229). Its intent is [plan]'s, its weeks moved with its workouts, around the
     * layoff and the time away resolved today.
     */
    private fun shiftLater(
        input: AnalysisInput,
        realign: RealignInput,
        plan: AnalysedPlan,
        layoff: DateStretch,
    ): Built {
        val today = input.today
        val tomorrow = today.plusDays(1)
        val start = mondayOnOrBefore(tomorrow)
        val shift = DAYS_PER_WEEK.toLong() * Math.ceilDiv(layoff.days, DAYS_PER_WEEK)
        val folder = FolderSnapshot(GeneratedPlan.PREVIEW_FOLDER_ID, plan.folder.name, start)
        val read = { workouts: List<PlanWorkout> -> WorkoutClassifier.classify(folder, workouts, plan.method, null, plan.paces, tomorrow) }
        val moved =
            read(
                plan.workouts
                    .map { it to it.date.plusDays(shift) }
                    .filter { (workout, date) -> workout.date >= layoff.first && date > today }
                    .map { (workout, date) ->
                        workout.workout.copy(folderId = folder.id, day = ChronoUnit.DAYS.between(start, date).toInt())
                    },
            )
        val last = moved.workouts.maxOfOrNull { it.date } ?: tomorrow
        val resolved = PlanAvailability(Availabilities.resolveRange(input.calendarSpans, tomorrow, last))
        val intent = shiftedIntent(input, plan, layoff, resolved, start, tomorrow, shift, moved.weekCount)
        // Rule 0 finds the same layoff in the moved workouts, unless told they already return from it.
        val returned =
            read(edited(moved, LayoffRule.rule0(input.copy(plan = moved, planIntent = input.planIntent.copy(realignedLayoff = null)))))
        // The Limited and Away cards judge every stretch resolved today, the recorded ones too.
        val unheld =
            input.copy(
                plan = returned,
                raceDate = null,
                planIntent = intent.copy(awayStretches = emptyList(), limitedStretches = emptyList()),
            )
        val limited = read(edited(returned, LimitedRule.drafts(unheld)))
        val changes = AwayRule.changes(unheld.copy(plan = limited)).associateBy { it.workout.workout.id }
        val shifted =
            read(
                limited.workouts.mapNotNull { workout ->
                    val change = changes[workout.workout.id] ?: return@mapNotNull workout.workout
                    change.replacement?.let { it.copy(description = change.written ?: it.description) }
                },
            )
        val basis = input.planBasis ?: input.athleteBasis
        val ceiling = realign.peakCeiling ?: input.volumeCeiling
        val checks =
            RulesEngine.planChecks(shifted, today, input.runsPerWeek, ceiling, null, basis, intent).failing() +
                PlanVerifier.preWrite(shifted, null, intent, today).failing.map { it.name }
        return Built(shifted = shifted, intent = intent, failing = checks, away = resolved.awayStretches())
    }

    /**
     * The intent of [plan]'s workouts moved [shift] days later into a folder from [start], requested from [tomorrow]
     * and running [weeks] weeks: its down weeks, replaced volumes and levels moved with them, a down week that ended the
     * week before kept as week -1; held around [layoff] and the away and limited days [resolved] today; with no stored
     * run caps, so its capped days are judged by date.
     */
    private fun shiftedIntent(
        input: AnalysisInput,
        plan: AnalysedPlan,
        layoff: DateStretch,
        resolved: PlanAvailability,
        start: LocalDate,
        tomorrow: LocalDate,
        shift: Long,
        weeks: Int,
    ): PlanIntent {
        val replacedStart = checkNotNull(plan.folder.startDate)
        val week = { index: Int -> weekIndexFrom(start, replacedStart.plusWeeks(index.toLong()).plusDays(shift)) }
        val moved = { byWeek: Map<Int, Double> -> byWeek.mapKeys { week(it.key) }.filterKeys { it >= 0 } }
        val leadIn = leadInWeeks(start, tomorrow)
        val levels =
            ProgressionRule.planLevels(plan, input.planIntent, input.planBasis, input.runsPerWeek)?.let {
                PlanRevision.rebaseLevels(
                    it,
                    replacedStart.plusWeeks(plan.leadInWeeks.toLong()).plusDays(shift),
                    start.plusWeeks(leadIn.toLong()),
                    (weeks - leadIn).coerceAtLeast(0),
                    leadIn = leadIn > 0,
                )
            }
        val intent = input.planIntent
        return intent.copy(
            downWeekIndexes =
                intent.downWeekIndexes
                    .map(week)
                    .filter { it >= LAST_WEEK }
                    .toSet(),
            replacedLongestRuns = moved(intent.replacedLongestRuns),
            replacedVolumes = moved(intent.replacedVolumes),
            awayStretches = (listOf(layoff) + resolved.awayStretches()).distinct(),
            limitedStretches = resolved.limitedStretches(),
            cappedStretches = resolved.limitedSpans().filter { it.second != null }.map { it.first },
            runCaps = null,
            levels = levels,
            realignedLayoff = layoff,
        )
    }

    /** [plan]'s workouts with each of [drafts]' edits made as Accept writes it ([RulesEngine.editedWorkout]). */
    private fun edited(
        plan: AnalysedPlan,
        drafts: List<RuleDraft>,
    ): List<PlanWorkout> {
        val edits = drafts.mapNotNull { draft -> draft.target?.let { it.workout.id to (it to checkNotNull(draft.afterSteps)) } }.toMap()
        return plan.workouts.map { workout ->
            val (target, after) = edits[workout.workout.id] ?: return@map workout.workout
            val edit = RulesEngine.editedWorkout(target, after, plan.method)
            workout.workout.copy(name = edit.name, description = edit.written ?: edit.text, doc = WorkoutDoc(after))
        }
    }

    /** The check names of the findings among these. */
    private fun List<RuleCheck>.failing(): List<String> = mapNotNull { check -> check.rule.checkName?.takeIf { check.finding != null } }

    /**
     * The goal line and moved goal of a Race plan racing on [race] with a goal (SPEC AC 148, 214): from [layoff] and the
     * other [away] stretches the plan was not built around, each of 6 days or more and before race day.
     */
    private fun goal(
        input: AnalysisInput,
        away: List<DateStretch>,
        layoff: DateStretch?,
        race: LocalDate,
    ): Pair<String, GoalUpdate?>? {
        val goal = input.goalTimeSec ?: return null
        val added =
            away.filter { s ->
                s !in input.planIntent.awayStretches &&
                    (layoff == null || s.last < layoff.first || s.first > layoff.last)
            }
        val stretches = (listOfNotNull(layoff) + added).filter { it.days >= GradedReturn.LAYOFF_MIN_DAYS && it.first < race }
        if (stretches.isEmpty()) return null
        val (line, update) = GoalMove.forStretches(goal, input.goalBeforeLayoff, stretches)
        return line.text to update
    }

    /** [plan]'s workouts as (date, title, volume). */
    private fun upcoming(plan: AnalysedPlan): List<Triple<LocalDate, String, Double>> =
        plan.workouts.map { Triple(it.date, it.workout.name, it.volume) }

    /**
     * One line per Mon–Sun week from tomorrow's to the later of the two plans' last (SPEC AC 144): its Monday, then the
     * [current] and the [proposed] week's volume and workout titles, each in [method]'s unit.
     */
    private fun diff(
        method: TrainingMethod,
        current: List<Triple<LocalDate, String, Double>>,
        proposed: List<Triple<LocalDate, String, Double>>,
        today: LocalDate,
    ): List<PlanDiffLine> {
        val first = mondayOnOrBefore(today.plusDays(1))
        val last = mondayOnOrBefore((current + proposed).maxOfOrNull { it.first } ?: first)
        val week = { workouts: List<Triple<LocalDate, String, Double>>, monday: LocalDate ->
            val inWeek = workouts.filter { mondayOnOrBefore(it.first) == monday }
            if (inWeek.isEmpty()) {
                NO_WORKOUTS
            } else {
                "${formatVolume(
                    method,
                    inWeek.sumOf { it.third },
                )} · ${inWeek.joinToString(", ") { it.second }}"
            }
        }
        return generateSequence(first) { it.plusWeeks(1) }
            .takeWhile { it <= last }
            .map { PlanDiffLine(it.format(DAY_MONTH), week(current, it), week(proposed, it)) }
            .toList()
    }
}
