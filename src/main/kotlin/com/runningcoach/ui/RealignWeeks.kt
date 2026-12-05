package com.runningcoach.ui

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.parseDisplayDate
import com.runningcoach.domain.wholeMinutes
import java.time.LocalDate
import kotlin.math.abs

/** A workout as a chip shows it: its [title] in [zone]'s colour, the race's when [race], a neutral one with neither. */
data class ChipWorkout(
    val title: String,
    val zone: Zone? = null,
    val race: Boolean = false,
)

/**
 * A dated workout a Realign card compares: its [date], its [chip], its [volume] in the plan method's unit and its
 * workout [text].
 */
data class DatedWorkout(
    val date: LocalDate,
    val chip: ChipWorkout,
    val volume: Double,
    val text: String = "",
)

/**
 * One Mon–Sun week a Realign card compares (SPEC AC 144): its [monday], the current plan's workouts in it ([now]) and
 * the realigned plan's ([proposed]), the realigned week's [phase], and whether the athlete is [away] for most of it.
 */
data class RealignWeek(
    val monday: LocalDate,
    val now: List<DatedWorkout>,
    val proposed: List<DatedWorkout>,
    val phase: PlanPhaseName,
    val away: Boolean,
) {
    val nowVolume: Double get() = now.sumOf { it.volume }
    val proposedVolume: Double get() = proposed.sumOf { it.volume }

    /** How far the week's volume moves, either way. */
    val change: Double get() = abs(proposedVolume - nowVolume)
}

/**
 * What a Realign card draws (SPEC AC 144): its [title], the [weeks] from the realigned plan's [firstDay], in the plan
 * method's [unit], the [ceiling] they are built under, the race on [raceDate] (moved from [raceBefore] when that differs)
 * and the goal moved from [goalBefore] to [goalAfter] (each null when there is none).
 */
data class RealignChart(
    val title: String,
    val weeks: List<RealignWeek>,
    val unit: VolumeUnit,
    val ceiling: Double?,
    val firstDay: LocalDate,
    val raceDate: LocalDate?,
    val raceBefore: LocalDate?,
    val goalBefore: Int?,
    val goalAfter: Int?,
) {
    val peakNow: Double get() = weeks.maxOfOrNull { it.nowVolume } ?: 0.0
    val peakProposed: Double get() = weeks.maxOfOrNull { it.proposedVolume } ?: 0.0
}

/** Days of a week an away stretch must cover for the week to count as away, unless the realigned week is empty. */
private const val AWAY_DAYS = 4

/**
 * [current] and [proposed] week by week, Monday to Sunday, from the week of [from] to the later plan's last (SPEC AC
 * 144), each realigned week in the [phase] its plan gives it (Base when it gives none) and [away] when [awayStretches]
 * cover [AWAY_DAYS] of its days, or any of them while the realigned week is empty.
 */
internal fun realignWeeks(
    current: List<DatedWorkout>,
    proposed: List<DatedWorkout>,
    from: LocalDate,
    phase: (LocalDate) -> PlanPhaseName? = { null },
    awayStretches: List<DateStretch> = emptyList(),
): List<RealignWeek> {
    val first = mondayOnOrBefore(from)
    val last = (current + proposed).maxOfOrNull { mondayOnOrBefore(it.date) } ?: first
    val inWeek = {
        workouts: List<DatedWorkout>,
        monday: LocalDate,
        ->
        workouts.filter { mondayOnOrBefore(it.date) == monday }.sortedBy { it.date }
    }
    return generateSequence(first) { it.plusWeeks(1) }
        .takeWhile { it <= last }
        .map { monday ->
            val realigned = inWeek(proposed, monday)
            val covered = (0L..6L).count { d -> awayStretches.any { monday.plusDays(d) in it.first..it.last } }
            RealignWeek(
                monday,
                inWeek(current, monday),
                realigned,
                phase(monday) ?: PlanPhaseName.BASE,
                covered >= AWAY_DAYS || (covered > 0 && realigned.isEmpty()),
            )
        }.toList()
}

/** A changed week as its row shows it: the [week], the current workouts the realigned one drops ([removed]) and adds ([added]). */
internal data class WeekChange(
    val week: RealignWeek,
    val removed: List<ChipWorkout>,
    val added: List<ChipWorkout>,
)

/** The [count] weeks of [weeks] whose volume moves most, in date order, each with the workouts it drops and adds. */
internal fun biggestChanges(
    weeks: List<RealignWeek>,
    count: Int = BIGGEST_CHANGES,
): List<WeekChange> =
    weeks
        .filter { it.change > 0 }
        .sortedByDescending { it.change }
        .take(count)
        .sortedBy { it.monday }
        .map { week ->
            val (removed, added) = chipChanges(week.now.map { it.chip }, week.proposed.map { it.chip })
            WeekChange(week, removed, added)
        }

/** How many changed weeks the card lists under "Biggest changes". */
internal const val BIGGEST_CHANGES = 3

/** The chips of [now] that [proposed] does not keep, and the ones it adds, matched by title, each title as often as it occurs. */
internal fun chipChanges(
    now: List<ChipWorkout>,
    proposed: List<ChipWorkout>,
): Pair<List<ChipWorkout>, List<ChipWorkout>> {
    val left = proposed.toMutableList()
    val removed = mutableListOf<ChipWorkout>()
    for (chip in now) {
        val kept = left.indexOfFirst { it.title == chip.title }
        if (kept >= 0) left.removeAt(kept) else removed += chip
    }
    return removed to left
}

/** One replaced day as the review sheet lists it: its [date], what it holds now and what it will hold ([proposed], empty for nothing). */
internal data class DayChange(
    val label: String,
    val now: List<ChipWorkout>,
    val proposed: List<ChipWorkout>,
)

/** Each day of [weeks] whose current workouts the realigned plan changes, in date order. */
internal fun replacedDays(weeks: List<RealignWeek>): List<DayChange> {
    val now = weeks.flatMap { it.now }.groupBy { it.date }
    val proposed = weeks.flatMap { it.proposed }.groupBy { it.date }
    return now.keys.sorted().mapNotNull { date ->
        val before = now.getValue(date).map { it.chip }
        val after = proposed[date].orEmpty().map { it.chip }
        if (before.map { it.title } == after.map { it.title }) null else DayChange(date.format(Dates.weekdayDayMonth), before, after)
    }
}

/** How many workouts a plan write adds, from [first] to [last]. */
internal data class AddedWorkouts(
    val count: Int,
    val first: LocalDate,
    val last: LocalDate,
)

/** The realigned plan's workouts in [weeks], with its first and last day; null without any. */
internal fun addedWorkouts(weeks: List<RealignWeek>): AddedWorkouts? {
    val dates = weeks.flatMap { w -> w.proposed.map { it.date } }
    if (dates.isEmpty()) return null
    return AddedWorkouts(dates.size, dates.min(), dates.max())
}

/**
 * The chart [proposal] draws for [input], the analysis it realigns (SPEC AC 144): the applied plan's workouts from the
 * realigned plan's first day against the realigned plan's, each week in its phase, away where the athlete's away periods
 * and unavailable spans say so; null without a plan to compare.
 */
internal fun realignChart(
    input: AnalysisInput,
    proposal: RealignProposal,
): RealignChart? {
    val applied = input.plan ?: return null
    val first = input.firstChangeableDay
    val current = applied.workouts.filter { it.date >= first }.map(::dated)
    val generated = proposal.plan
    val proposed =
        generated?.workouts?.map(::dated) ?: proposal.shifted
            ?.workouts
            ?.map(::dated)
            .orEmpty()
    val phases =
        generated
            ?.let { plan -> plan.weeks.associate { mondayOnOrBefore(plan.spec.folderStart.plusWeeks(it.index.toLong())) to it.phase } }
            .orEmpty()
    val away =
        input.calendarSpans
            .filter { it.kind == SpanKind.AWAY || it.effectiveAvailability == Availability.UNAVAILABLE }
            .map { DateStretch(it.first, it.last) }
    val from = if (first == input.today) "today" else "tomorrow"
    return RealignChart(
        title = "Realign ${applied.folder.name} from $from",
        weeks = realignWeeks(current, proposed, first, { phases[it] }, away),
        unit = applied.method.volumeUnit,
        ceiling = input.realignInput?.peakCeiling ?: input.volumeCeiling,
        firstDay = first,
        raceDate = proposal.raceDate,
        raceBefore = input.raceDate,
        goalBefore = input.goalTimeSec,
        goalAfter = proposal.goal?.goalSec ?: input.goalTimeSec,
    )
}

private fun dated(w: ClassifiedWorkout) =
    DatedWorkout(
        w.date,
        chip(
            w.workout.name,
            w.kind,
            WorkoutClassifier.mainZone(
                w.workout.doc
                    ?.steps
                    .orEmpty(),
            ),
        ),
        w.volume,
        w.workout.description.orEmpty(),
    )

private fun dated(w: PlannedWorkout) =
    DatedWorkout(w.date, chip(w.name, w.kind, WorkoutClassifier.mainZone(w.steps)), w.volume, w.description)

private fun chip(
    title: String,
    kind: WorkoutKind,
    zone: Zone,
) = ChipWorkout(title, zone, race = kind == WorkoutKind.RACE)

/**
 * The review sheet of a realigned plan drawn as [chart] for the athlete [athleteName]: the workouts it adds, the goal it
 * moves and the days it replaces, each when the chart has them.
 */
internal fun realignReview(
    chart: RealignChart?,
    athleteName: String?,
): ReplaceReview {
    val goal = chart?.goalBefore?.let { before -> chart.goalAfter?.takeIf { it != before }?.let { before to it } }
    return ReplaceReview(
        kind = REALIGN_KIND,
        adjective = "realigned",
        athleteName = athleteName,
        adds = chart?.weeks?.let(::addedWorkouts),
        goal = goal,
        days = chart?.weeks?.let(::replacedDays).orEmpty(),
        revision = true,
    )
}

/**
 * The review sheet of the Away card [s]'s revised plan for [athleteName]: what it changes ([awayChanges]), the goal it
 * moves from [goalSec] and the days it changes, each dated in the short form the realigned plan's days use (QA-28).
 */
internal fun awayReview(
    s: Suggestion?,
    goalSec: Int?,
    athleteName: String?,
): ReplaceReview {
    val moved = (s?.action as? SuggestionAction.ReviseForAway)?.goal?.goalSec
    return ReplaceReview(
        kind = "Away period",
        adjective = "revised",
        athleteName = athleteName,
        goal = goalSec?.let { before -> moved?.takeIf { it != before }?.let { before to it } },
        revision = true,
        changes = awayChanges(s?.planDiff.orEmpty()),
        days =
            s?.planDiff.orEmpty().map {
                DayChange(
                    parseDisplayDate(it.label)?.let(::formatShortDate) ?: it.label,
                    listOf(ChipWorkout(it.now)),
                    listOfNotNull(it.proposed?.let(::ChipWorkout)),
                )
            },
    )
}

/**
 * What an Away card's [diff] does to the plan, as its review states it (QA-5): "Removes 5 workouts and eases 5",
 * "Removes 1 workout" or "Eases 3 workouts"; null for an empty diff.
 */
internal fun awayChanges(diff: List<PlanDiffLine>): String? {
    val removed = diff.count { it.proposed == null }
    val eased = diff.size - removed
    return when {
        removed > 0 && eased > 0 -> "Removes ${countOf(removed, "workout")} and eases $eased"
        removed > 0 -> "Removes ${countOf(removed, "workout")}"
        eased > 0 -> "Eases ${countOf(eased, "workout")}"
        else -> null
    }
}

/** A volume in the method's [unit] as the chart's figures show it in [units]: distance without its label, time in minutes. */
internal fun volumeFigure(
    unit: VolumeUnit,
    volume: Double,
    units: Units,
): String = if (unit == VolumeUnit.DISTANCE_M) units.distance(volume) else "${wholeMinutes(volume)}"

/** The label of [volumeFigure]'s figures: the distance unit, or minutes. */
internal fun volumeLabel(
    unit: VolumeUnit,
    units: Units,
): String = if (unit == VolumeUnit.DISTANCE_M) units.distanceLabel else "min"

/** A volume change in [units], as in "35.1 → 22.1 mi". */
internal fun volumeChange(
    unit: VolumeUnit,
    from: Double,
    to: Double,
    units: Units,
): String = "${volumeFigure(unit, from, units)} → ${volumeFigure(unit, to, units)} ${volumeLabel(unit, units)}"

/**
 * The Realign card's one-line verdict in [units] (SPEC AC 144): its peak week now and realigned, the race kept or moved,
 * and the goal kept or moved, each as a label and its figures, as in "Peak" and "47.1 → 37.6 mi".
 */
internal fun realignVerdict(
    chart: RealignChart,
    units: Units,
): List<Pair<String, String>> =
    listOfNotNull(
        "Peak" to volumeChange(chart.unit, chart.peakNow, chart.peakProposed, units),
        chart.raceDate?.let { race ->
            val moved = chart.raceBefore?.takeIf { it != race }
            "Race" to
                "${race.format(Dates.weekdayDayMonth)}, ${moved?.let { "moved from ${it.format(Dates.weekdayDayMonth)}" } ?: "unchanged"}"
        },
        chart.goalBefore?.let { before ->
            val after = chart.goalAfter ?: before
            "Goal" to
                if (after ==
                    before
                ) {
                    "${formatDuration(before.toLong())}, unchanged"
                } else {
                    "${formatDuration(before.toLong())} → ${formatDuration(after.toLong())}"
                }
        },
    )
