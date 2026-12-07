package com.runningcoach.domain

import com.runningcoach.domain.rules.AwayRule
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.LimitedRule
import com.runningcoach.domain.rules.RuleDraft
import com.runningcoach.domain.rules.plannedVPre
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** How a Base or Maintenance plan is realigned (SPEC AC 141): its workouts moved later, or rebuilt from today. */
enum class RealignOption { SHIFT_LATER, REBUILD }

/**
 * What an applied plan's record says it was built from, beyond what the analysis reads (SPEC AC 134, 143): its race
 * distance (null without a race), run days, long-run day, peak ceiling and down-week interval (null: Off), and the
 * athlete's past-year peak week it was built under ([buildPeakWeek], 0.0 for none; null in a record from before it was
 * stored, too-hard COR-1).
 */
data class RealignInput(
    val raceDistanceM: Double?,
    val runDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val peakCeiling: Double?,
    val downWeekEvery: Int?,
    val buildPeakWeek: Double? = null,
)

/** What a realignment writes: the plan [Rebuilt] from its first day, or the applied plan's workouts [Shifted] later. */
sealed interface RealignedPlan {
    data class Rebuilt(
        val plan: GeneratedPlan,
    ) : RealignedPlan

    data class Shifted(
        val plan: AnalysedPlan,
    ) : RealignedPlan
}

/**
 * A realigned plan (SPEC AC 133–148), [realigned]: rebuilt from its first day ([plan]), today, or tomorrow once today's
 * run is done ([AnalysisInput.firstChangeableDay], REQUEST 14), or the applied plan's workouts moved later ([shifted],
 * read from the Monday on or before that day), with its [intent]; null while there is none to propose.
 * [diff] compares it with the applied plan week by week, and [failingChecks] names each check it fails. A Race plan
 * races on [raceDate]; a Base or Maintenance plan offers [options], [option] the one taken. [notes] are what the card
 * says besides, [goal] the moved goal its record stores, and [layoff] rule 0's layoff it returns from, if any. [basis]
 * is the basis it was built from and judged by, which its record stores (AC 224), and [limitedSpans] the limited days
 * shifted workouts were moved around, each with its cap, as the record stores them. Without [encodable], a workout it
 * changes has no text Accept can write, so it is advisory only. [tooHard] marks one proposed for the too-hard card,
 * which the card's race date and option changes propose again as, with [tooHardReason], why the plan is too hard, which
 * the card states first among its notes (QA-12).
 */
data class RealignProposal(
    val realigned: RealignedPlan?,
    val intent: PlanIntent,
    val diff: List<PlanDiffLine>,
    val failingChecks: List<String>,
    val options: List<RealignOption>,
    val option: RealignOption?,
    val raceDate: LocalDate?,
    val notes: List<String>,
    val goal: GoalUpdate?,
    val layoff: DateStretch?,
    val basis: ProgressionBasis = (realigned as? RealignedPlan.Rebuilt)?.plan?.spec?.basis ?: ProgressionBasis(),
    val limitedSpans: List<Pair<DateStretch, Int?>> = emptyList(),
    val encodable: Boolean = true,
    val tooHard: Boolean = false,
    val tooHardReason: String? = null,
) {
    /** The rebuilt plan, when [realigned] is one. */
    val plan: GeneratedPlan? get() = (realigned as? RealignedPlan.Rebuilt)?.plan

    /** The shifted workouts, when [realigned] is them. */
    val shifted: AnalysedPlan? get() = (realigned as? RealignedPlan.Shifted)?.plan

    /** Whether Accept may write it: a plan that passes every check, every workout of it written (SPEC AC 140, 145). */
    val acceptable: Boolean get() = realigned != null && failingChecks.isEmpty() && encodable
}

/** A workout as a Realign card's diff reads it: its [date], its [title] and its [volume]. */
private data class DiffWorkout(
    val date: LocalDate,
    val title: String,
    val volume: Double,
)

/**
 * Realigns an applied plan to the athlete as of today (SPEC AC 133–148, 228–230). A Race plan is generated again from
 * its first day ([AnalysisInput.firstChangeableDay]: today, or tomorrow once today's run is done) to its race date, kept
 * unless moved, from today's basis and anchor, returning first from rule 0's layoff and every recent away stretch. A
 * Base or Maintenance plan is rebuilt from that day, or, after a layoff, has its workouts
 * from the layoff's first day moved later by whole weeks. Never mutates its input, and the same input always gives
 * the same proposal.
 */
object Realigner {
    /** The card's note when the race is too close to realign to (SPEC AC 140). */
    const val TOO_CLOSE = "Fewer than 6 weeks to the race: move the race date to realign"

    // A diff side for a week without workouts.
    private const val NO_WORKOUTS = "No workouts"

    /**
     * Whether a plan of [type] is realigned for the athlete it is analysed for (SPEC AC 133, 226, 227): one built here, for
     * them, that is their applied plan ([Revisable.YES]), and of type Race, Base or Maintenance. The Plan screen's action,
     * an Away card's Realign action and the automatic card all ask it.
     */
    fun realignable(
        type: PlanType,
        revisable: Revisable,
    ): Boolean = revisable == Revisable.YES && type != PlanType.POST_RACE

    /**
     * The realigned plan for [input], an analysis whose [AnalysisInput.realignInput] is set, racing on [raceDate] when
     * given, else on the plan's own, and taking [option] when offered, else the first offered. For the [tooHard] card a
     * Race rebuild's target is held to the safe default too (COR-2), and a rebuild's to the plan's own highest week left,
     * so it never peaks higher (QA-12); [tooHardReason], why the plan is too hard, leads its notes. Shift later is offered
     * only for a layoff that began on or after the plan's first day (user feedback 2026-12-05): it moves the workouts the
     * layoff missed, and a plan started after the layoff missed none. A plan realigned around a layoff starts after it, so the same volumes are
     * never shifted later twice (COR-5).
     */
    fun propose(
        input: AnalysisInput,
        raceDate: LocalDate? = null,
        option: RealignOption? = null,
        tooHard: Boolean = false,
        tooHardReason: String? = null,
    ): RealignProposal {
        val realign = checkNotNull(input.realignInput) { "Only a plan that can be realigned is" }
        val plan = checkNotNull(input.plan) { "A realigned plan has one to realign" }
        val type = input.planIntent.planType
        val layoff = LayoffRule.layoff(input)
        val race = if (type.hasRace) raceDate ?: checkNotNull(input.raceDate) { "A Race plan has a race date" } else null
        // Rebuild comes first, so it is the option taken unless Shift later is asked for (too-hard SPEC AC 1–3).
        val shiftable =
            layoff != null &&
                layoff.first.toJavaLocalDate() >= (plan.requestedStartDate ?: checkNotNull(plan.folder.startDate).toJavaLocalDate())
        val options =
            if (type.hasRace) emptyList() else listOfNotNull(RealignOption.REBUILD, RealignOption.SHIFT_LATER.takeIf { shiftable })
        val taken = option?.takeIf { it in options } ?: options.firstOrNull()
        val built =
            if (taken == RealignOption.SHIFT_LATER) {
                shiftLater(input, realign, plan, checkNotNull(layoff))
            } else {
                rebuild(input, realign, plan, race, layoff, tooHard)
            }
        val goal = race?.let { goal(input, built.away, layoff, it) }
        val proposed =
            when (val realigned = built.realigned) {
                is RealignedPlan.Rebuilt -> realigned.plan.workouts.map { DiffWorkout(it.date, it.name, it.volume) }
                is RealignedPlan.Shifted -> upcoming(realigned.plan)
                null -> null
            }
        val notes =
            listOfNotNull(
                tooHardReason,
                LayoffRule.NEW_RACE_ADVICE.takeIf { race != null && layoff != null && layoff.days > GoalMove.NEW_RACE_AFTER_DAYS },
                race?.let { PlanNotes.raceDayNote(input.calendarSpans, it) },
            ) + built.notes + listOfNotNull(goal?.first) + droppedNotes(input, plan, built.realigned)
        return RealignProposal(
            realigned = built.realigned,
            intent = built.intent,
            diff =
                proposed
                    ?.let {
                        diff(
                            plan.method,
                            plan.distanceUnit,
                            upcoming(plan).filter { it.date >= input.firstChangeableDay },
                            it,
                            input.firstChangeableDay,
                        )
                    }.orEmpty(),
            failingChecks = built.failing,
            options = options,
            option = taken,
            raceDate = race,
            notes = notes,
            goal = goal?.second,
            layoff = layoff,
            basis = built.basis,
            limitedSpans = built.limitedSpans,
            encodable = built.encodable,
            tooHard = tooHard,
            tooHardReason = tooHardReason,
        )
    }

    /**
     * A line for each live accepted deviation of [plan] from [input]'s first changeable day on whose session [realigned]
     * changes, which its record then drops (move SPEC AC 151).
     */
    private fun droppedNotes(
        input: AnalysisInput,
        plan: AnalysedPlan,
        realigned: RealignedPlan?,
    ): List<String> {
        val revised =
            when (realigned) {
                is RealignedPlan.Rebuilt -> realigned.plan.folderWorkouts()
                is RealignedPlan.Shifted -> realigned.plan.folderWorkouts()
                null -> return emptyList()
            }
        return PlanDeviations.droppedNotes(
            PlanDeviations
                .carry(input.acceptedDeviations, plan, revised)
                .dropped
                .filter { it.date >= input.firstChangeableDay.toKotlinLocalDate() },
        )
    }

    /** The fingerprint of the automatic card for [layoff] (SPEC AC 147): rejecting the card on request stores it too. */
    fun fingerprint(layoff: DateStretch): String = fingerprint(RuleIds.REALIGN, null, "", comparedValues(layoff))

    /** What the card for [layoff] compares: its first and last day, so a rejected card returns only for another (AC 147). */
    internal fun comparedValues(layoff: DateStretch): List<String> = listOf(layoff.first.toString(), layoff.last.toString())

    /**
     * What a realignment builds: the [realigned] plan or shifted workouts with their [intent], the checks it fails, its notes,
     * the [away] stretches it was built around, the [basis] it was built from and judged by, the [limitedSpans] shifted
     * workouts were moved around, and whether every workout it changes can be written ([encodable]).
     */
    private class Built(
        val realigned: RealignedPlan? = null,
        val intent: PlanIntent = PlanIntent.NONE,
        val failing: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
        val away: List<DateStretch> = emptyList(),
        val basis: ProgressionBasis = (realigned as? RealignedPlan.Rebuilt)?.plan?.spec?.basis ?: ProgressionBasis(),
        val limitedSpans: List<Pair<DateStretch, Int?>> = emptyList(),
        val encodable: Boolean = true,
    )

    /**
     * The basis a realigned plan is built from and judged by, which its record stores (SPEC AC 134, 224): the athlete's
     * as of today, but after a [layoff] never below the graded return's first level from rule 0's pre-break mean V_pre
     * (AC 33, 34, 231): half, or after more than 28 days a third, of it. The missed weeks leave today's current volume
     * empty or a fraction of what the athlete returns at, so a plan realigned right after a long layoff still has a level
     * to build from and previews (AC 137).
     */
    private fun basis(
        input: AnalysisInput,
        method: TrainingMethod,
        layoff: DateStretch?,
    ): ProgressionBasis {
        val todays = input.athleteBasis
        val window = layoff?.let(GradedReturn::window) ?: return todays
        val vPre = LayoffRule.preBreakMean(input, method, layoff.first.toJavaLocalDate()) ?: return todays
        val returning = vPre * checkNotNull(GradedReturn.share(window, window.first))
        val current = todays.currentVolume
        return if (current != null && current >= returning) todays else todays.copy(currentVolume = returning)
    }

    /**
     * [layoff] as a realigned plan's record stores it: through the Accept day, today, so a day missed before the
     * realigned plan's first run still counts as the same layoff (SPEC AC 235).
     */
    private fun realigned(
        layoff: DateStretch?,
        today: LocalDate,
    ): DateStretch? = layoff?.let { DateStretch(it.first, maxOf(it.last, today.toKotlinLocalDate())) }

    /**
     * [plan] generated again of its own type from its first day (SPEC AC 134, 135, 143; REQUEST 14): a Race plan to
     * [race], a Base plan to its last full week or 6 full weeks, whichever is longer, a Maintenance plan for its 16 weeks;
     * with the record's request values, a Base target, or for the too-hard card ([lowerRace]) a Race target too, held to the
     * default today's basis gives (too-hard SPEC AC 18, COR-2),
     * today's basis and anchor, and the away and limited days resolved today, returning first from [layoff] and from every
     * away stretch whose return window reaches that day. A race closer than 6 plan weeks gives none (AC 140).
     */
    private fun rebuild(
        input: AnalysisInput,
        realign: RealignInput,
        plan: AnalysedPlan,
        race: LocalDate?,
        layoff: DateStretch?,
        lowerRace: Boolean,
    ): Built {
        val today = input.today
        val first = input.firstChangeableDay
        val goal =
            when (input.planIntent.planType) {
                PlanType.RACE -> {
                    val date = checkNotNull(race)
                    // Counted whole, so no date the card can be given is walked day by day past the longest plan.
                    val weeks = PlanRequestValidator.weeksBetween(first, date)
                    val range = PlanRequestValidator.PLAN_WEEKS
                    if (date <= today || weeks < range.first) return Built(notes = listOf(TOO_CLOSE))
                    if (weeks > range.last) return Built(failing = listOf(PlanRequestValidator.planWeeksMessage(date, weeks)))
                    PlanGoalInput.Race(
                        date.toKotlinLocalDate(),
                        checkNotNull(realign.raceDistanceM) { "A Race plan's record has its distance" },
                    )
                }
                PlanType.BASE -> PlanGoalInput.Base(baseWeeks(plan, first))
                PlanType.MAINTENANCE -> PlanGoalInput.Maintenance
                PlanType.POST_RACE -> error("A Post-race plan is not realigned")
            }
        val recorded = listOfNotNull(layoff) + input.planIntent.awayStretches
        val around =
            PlanAvailability.around(
                input.calendarSpans,
                input.activitiesFrom.toKotlinLocalDate(),
                first.toKotlinLocalDate(),
                checkNotNull(goal.goal()).lastDay(first.toKotlinLocalDate()),
                recorded.flatMap { it.dates },
            )
        val held =
            input.planIntent
                .copy(awayStretches = (input.planIntent.awayStretches + around.awayStretches()).distinct())
                .heldWeekIndexes(checkNotNull(plan.folder.startDate), plan.requestedStartDate?.toKotlinLocalDate())
        val vPre =
            around.earlierStretches
                .mapNotNull { stretch ->
                    val known =
                        if (layoff != null && stretch.first <= layoff.last && stretch.last >= layoff.first) {
                            LayoffRule.preBreakMean(input, plan.method, layoff.first.toJavaLocalDate())
                        } else {
                            plannedVPre(plan, input.planIntent, held, stretch)
                        }
                    known?.let { stretch.first to it }
                }.toMap()
        val basis = basis(input, plan.method, layoff)
        val request =
            PlanRequest(
                name = plan.folder.name,
                method = plan.method,
                anchor = input.anchor,
                goal = goal,
                startDate = first.toKotlinLocalDate(),
                runsPerWeek = input.runsPerWeek,
                unavailableDays = (DayOfWeek.entries.toSet() - realign.runDays).map { kotlinx.datetime.DayOfWeek.valueOf(it.name) }.toSet(),
                longRunDay = kotlinx.datetime.DayOfWeek.valueOf(realign.longRunDay.name),
                volumeCeiling = realign.peakCeiling,
                today = today.toKotlinLocalDate(),
                // A realigned plan builds from today's volumes, never from a typed one.
                basis = basis.copy(currentVolumeEdited = false),
                goalTimeSec = input.goalTimeSec.takeIf { race != null },
                downWeekEvery = realign.downWeekEvery,
                availability = around.copy(earlierVPre = vPre),
                limitedWeekdays = input.planIntent.limitedWeekdays,
                // A realigned plan keeps the unit its plan is written in (QA-6).
                distanceUnit = plan.distanceUnit,
            )
        // A Base target is never kept above the default today's basis gives it (too-hard SPEC AC 18, 19), nor a too-hard
        // Race plan's, whose typed target would otherwise keep the rebuilt plan above the cap (COR-2).
        val safe =
            PlanRequestValidator.defaultCeiling(request).takeIf {
                goal is PlanGoalInput.Base ||
                    (lowerRace && goal is PlanGoalInput.Race)
            }
        val recordedTarget = realign.peakCeiling
        val target = listOfNotNull(recordedTarget, safe).minOrNull()
        // A plan too hard for the athlete is never rebuilt to peak above its own highest week left (QA-12), when a plan
        // held to it still validates.
        val peakLeft = remainingPeak(plan, first).takeIf { lowerRace }
        val heldTarget = peakLeft?.let { peak -> target?.let { minOf(it, peak) } ?: peak }
        val heldValidation =
            heldTarget
                ?.let { PlanRequestValidator.validate(request.copy(volumeCeiling = it)) }
                ?.takeIf { it is PlanValidation.Ok }
        val used = if (heldValidation != null) heldTarget else target
        val validation = heldValidation ?: PlanRequestValidator.validate(request.copy(volumeCeiling = target))
        // The plan's own highest week binds when it is below the target the record and today's running allow.
        val heldBinds = heldTarget?.let { t -> heldValidation != null && (target == null || t < target - VolumeMath.VOLUME_EPSILON) }
        val why =
            if (heldBinds == true) {
                "the plan's own highest week left"
            } else {
                "the safe default from your current running"
            }
        // A no-op change, the same figure either side once shown, is no note (QA-12).
        val targetNote =
            if (recordedTarget != null && used != null && shownVolume(plan, recordedTarget) != shownVolume(plan, used)) {
                "Target ${shownVolume(plan, recordedTarget)} → ${shownVolume(plan, used)}: $why"
            } else {
                null
            }
        return when (validation) {
            is PlanValidation.Ok -> {
                val generated = PlanGenerator.generate(validation.spec)
                val realigned = generated.copy(intent = generated.intent.copy(realignedLayoff = realigned(layoff, today)))
                val checks =
                    RulesEngine.planChecks(realigned, today).failing() + PlanVerifier.preWrite(realigned, today).failing.map { it.name }
                Built(
                    RealignedPlan.Rebuilt(realigned),
                    intent = realigned.intent,
                    failing = checks,
                    notes = listOfNotNull(realigned.laterRaceNote?.message(), targetNote),
                    away = around.awayStretches(),
                )
            }
            is PlanValidation.Invalid -> Built(failing = validation.errors.map { it.message })
            is PlanValidation.Blocked -> Built(failing = listOf(validation.message))
        }
    }

    /**
     * The largest volume [plan] holds in a Monday–Sunday week from [first] on, counting only its workouts from [first],
     * races left out, as the card's peak "now" reads it; null with none.
     */
    private fun remainingPeak(
        plan: AnalysedPlan,
        first: LocalDate,
    ): Double? =
        plan.workouts
            .filter { it.date >= first && it.kind != WorkoutKind.RACE }
            .groupBy { mondayOnOrBefore(it.date) }
            .values
            .maxOfOrNull { week -> week.sumOf { it.volume } }

    /**
     * Full weeks of a Base plan rebuilt from [start]: through the last full week of [plan] when at least 6 remain, else
     * 6 (SPEC AC 143).
     */
    private fun baseWeeks(
        plan: AnalysedPlan,
        start: LocalDate,
    ): Int {
        val monday = mondayOnOrBefore(start)
        val lastWeek = checkNotNull(plan.folder.startDate).toJavaLocalDate().plusWeeks(plan.weekCount - 1L)
        return maxOf(weekIndexFrom(monday, lastWeek) + 1 - leadInWeeks(monday, start), PlanRequestValidator.BASE_WEEKS.first)
    }

    /**
     * [plan]'s workouts from [layoff]'s first day moved D = 7⌈d/7⌉ days later, those landing before its first day
     * ([AnalysisInput.firstChangeableDay]) dropped (SPEC AC 142; REQUEST 14), read from the Monday on or before that day. The runs in the layoff's return window are capped as
     * rule 0 caps them (AC 33, 34), and then those on limited and away days and in away stretches' return windows
     * follow the Limited and Away cards (AC 229). Its intent is [plan]'s, its weeks moved with its workouts, around the
     * layoff and the time away resolved today, each away stretch whole, from before that day too, as the Away card
     * resolves it. It is judged by the basis its record stores ([basis]), so Accept leaves no rule card (AC 222).
     */
    private fun shiftLater(
        input: AnalysisInput,
        realign: RealignInput,
        plan: AnalysedPlan,
        layoff: DateStretch,
    ): Built {
        val today = input.today
        val first = input.firstChangeableDay
        val start = mondayOnOrBefore(first)
        val shift = DAYS_PER_WEEK.toLong() * Math.ceilDiv(layoff.days, DAYS_PER_WEEK)
        val folder = FolderSnapshot(GeneratedPlan.PREVIEW_FOLDER_ID, plan.folder.name, start.toKotlinLocalDate())
        val read = { workouts: List<PlanWorkout> ->
            WorkoutClassifier.classify(
                folder,
                workouts,
                plan.method,
                null,
                plan.paces,
                first,
                distanceUnit = plan.distanceUnit,
                // Its workouts are the plan's, so measured as the plan's are, as its record keeps (COR-1).
                walksCounted = plan.walksCounted,
            )
        }
        val moved =
            read(
                plan.workouts
                    .map { it to it.date.plusDays(shift) }
                    .filter { (workout, date) -> workout.date >= layoff.first.toJavaLocalDate() && date >= first }
                    .map { (workout, date) ->
                        workout.workout.copy(folderId = folder.id, day = ChronoUnit.DAYS.between(start, date).toInt())
                    },
            )
        val last = moved.workouts.maxOfOrNull { it.date } ?: first
        val resolved =
            PlanAvailability.around(
                input.calendarSpans,
                input.activitiesFrom.toKotlinLocalDate(),
                first.toKotlinLocalDate(),
                last.toKotlinLocalDate(),
            )
        val basis = basis(input, plan.method, layoff)
        val intent = shiftedIntent(input, plan, layoff, resolved, basis, start, first, last, shift)
        var encodable = true
        val edited = { analysed: AnalysedPlan, drafts: List<RuleDraft> ->
            val (workouts, written) = edited(analysed, drafts)
            encodable = encodable && written
            read(workouts)
        }
        // Rule 0 finds the same layoff in the moved workouts, unless told they already return from it.
        val returned = edited(moved, LayoffRule.rule0(input.copy(plan = moved, planIntent = input.planIntent.copy(realignedLayoff = null))))
        // The Limited and Away cards judge every stretch resolved today, the recorded ones too.
        val unheld =
            input.copy(
                plan = returned,
                raceDate = null,
                planIntent = intent.copy(awayStretches = emptyList(), limitedStretches = emptyList()),
            )
        val limited = edited(returned, LimitedRule.drafts(unheld))
        val changes = AwayRule.changes(unheld.copy(plan = limited)).associateBy { it.workout.workout.id }
        val shifted =
            read(
                limited.workouts.mapNotNull { workout ->
                    val change = changes[workout.workout.id] ?: return@mapNotNull workout.workout
                    val replacement = change.replacement ?: return@mapNotNull null
                    RulesEngine.writtenWorkout(replacement, change.written) ?: replacement.also { encodable = false }
                },
            )
        val ceiling = realign.peakCeiling ?: input.volumeCeiling
        val checks =
            RulesEngine.planChecks(shifted, today, input.runsPerWeek, ceiling, null, basis, intent).failing() +
                PlanVerifier.preWrite(shifted, null, intent, today).failing.map { it.name }
        return Built(
            RealignedPlan.Shifted(shifted),
            intent = intent,
            failing = checks,
            away = resolved.awayStretches(),
            basis = basis,
            limitedSpans = resolved.limitedSpans(),
            encodable = encodable,
        )
    }

    /**
     * The intent of [plan]'s workouts moved [shift] days later into a folder from [start] through [last], requested from
     * [first], its first day ([PlanRevision.rebase]): its down weeks, replaced volumes and levels moved with them, judged without
     * stored levels by [basis]; held around [layoff], realigned around it, and the away and limited days [resolved] today;
     * with no stored run caps, so its capped days are judged by date.
     */
    private fun shiftedIntent(
        input: AnalysisInput,
        plan: AnalysedPlan,
        layoff: DateStretch,
        resolved: PlanAvailability,
        basis: ProgressionBasis,
        start: LocalDate,
        first: LocalDate,
        last: LocalDate,
        shift: Long,
    ): PlanIntent {
        val weeks = PlanRevision.rebase(plan, input.planIntent, input.planBasis, basis, input.runsPerWeek, start, first, last, shift)
        return input.planIntent.copy(
            downWeekIndexes = weeks.downWeekIndexes,
            replacedLongestRuns = weeks.replacedLongestRuns,
            replacedVolumes = weeks.replacedVolumes,
            awayStretches = (listOf(layoff) + resolved.awayStretches()).distinct(),
            limitedStretches = resolved.limitedStretches(),
            cappedStretches = resolved.limitedSpans().filter { it.second != null }.map { it.first },
            runCaps = null,
            levels = weeks.levels,
            realignedLayoff = realigned(layoff, input.today),
        )
    }

    /**
     * [plan]'s workouts with each of [drafts]' edits made as Accept writes it ([RulesEngine.editedPlanWorkout]), and
     * whether every edit can be written; one that cannot keeps the text only a preview shows, and is never written.
     */
    private fun edited(
        plan: AnalysedPlan,
        drafts: List<RuleDraft>,
    ): Pair<List<PlanWorkout>, Boolean> {
        val edits = drafts.mapNotNull { draft -> draft.target?.let { it.workout.id to (it to checkNotNull(draft.afterSteps)) } }.toMap()
        var encodable = true
        val workouts =
            plan.workouts.map { workout ->
                val (target, after) = edits[workout.workout.id] ?: return@map workout.workout
                val (edited, written) = RulesEngine.editedPlanWorkout(target, after, plan.method, plan.distanceUnit)
                RulesEngine.writtenWorkout(edited, written) ?: edited.also { encodable = false }
            }
        return workouts to encodable
    }

    /** The check names of the findings among these. */
    private fun List<RuleCheck>.failing(): List<String> = mapNotNull { check -> check.name.takeIf { check.finding != null } }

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
        val stretches =
            (listOfNotNull(layoff) + added).filter {
                it.days >= GradedReturn.LAYOFF_MIN_DAYS &&
                    it.first.toJavaLocalDate() < race
            }
        if (stretches.isEmpty()) return null
        val (line, update) = GoalMove.forStretches(goal, input.goalBeforeLayoff, stretches)
        return line.text to update
    }

    /** [volume] in [plan]'s method and unit, as a note states it. */
    private fun shownVolume(
        plan: AnalysedPlan,
        volume: Double,
    ): String = formatVolume(plan.method, volume, plan.distanceUnit)

    /** [plan]'s workouts as the diff reads them. */
    private fun upcoming(plan: AnalysedPlan): List<DiffWorkout> = plan.workouts.map { DiffWorkout(it.date, it.workout.name, it.volume) }

    /**
     * One line per Mon–Sun week from the week of [from], the realigned plan's first day, to the later of the two plans'
     * last (SPEC AC 144): its Monday, then the [current] and the [proposed] week's volume and workout titles, each in
     * [method]'s unit, a distance in [unit].
     */
    private fun diff(
        method: TrainingMethod,
        unit: DistanceUnit,
        current: List<DiffWorkout>,
        proposed: List<DiffWorkout>,
        from: LocalDate,
    ): List<PlanDiffLine> {
        val first = mondayOnOrBefore(from)
        val last = mondayOnOrBefore((current + proposed).maxOfOrNull { it.date } ?: first)
        val week = { workouts: List<DiffWorkout>, monday: LocalDate ->
            val inWeek = workouts.filter { mondayOnOrBefore(it.date) == monday }
            val volume = formatVolume(method, inWeek.sumOf { it.volume }, unit)
            if (inWeek.isEmpty()) NO_WORKOUTS else "$volume · ${inWeek.joinToString(", ") { it.title }}"
        }
        return generateSequence(first) { it.plusWeeks(1) }
            .takeWhile { it <= last }
            .map { PlanDiffLine(it.format(DAY_MONTH), week(current, it), week(proposed, it)) }
            .toList()
    }
}
