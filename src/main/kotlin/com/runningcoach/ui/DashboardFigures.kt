package com.runningcoach.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WellnessMetric
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.countOf
import com.runningcoach.domain.leadInWeeks
import com.runningcoach.domain.leaves
import com.runningcoach.domain.methodImpliedBy
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wholeMinutes
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toJavaLocalDate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToLong

/** Days before the latest wellness value whose mean is its baseline. */
const val BASELINE_DAYS = 21L

/** Days of wellness each tile's sparkline shows. */
const val SPARK_DAYS = 14

/** Runs the dashboard lists under Recent runs. */
const val RECENT_RUNS = 10

/**
 * A wellness field the dashboard shows: the readiness [metric] it is, whose key in the series and good direction it
 * takes, its title, how a value reads ([value] then any [unit], which a tile sets smaller) and how a change reads.
 */
data class WellnessField(
    val metric: WellnessMetric,
    val title: String,
    val value: (Double) -> String,
    val unit: String? = null,
    val formatChange: (Double) -> String = { listOfNotNull(value(it), unit).joinToString(" ") },
) {
    val key: String get() = metric.key
    val lowerIsBetter: Boolean get() = metric.lowerIsBetter

    /** [v] with its unit, for example `62 ms`. */
    fun format(v: Double): String = listOfNotNull(value(v), unit).joinToString(" ")
}

/** How the dashboard shows [this] readiness field. */
val WellnessMetric.field: WellnessField
    get() =
        when (this) {
            WellnessMetric.HRV -> WellnessField(this, "HRV", value = { "${it.roundToLong()}" }, unit = "ms")
            WellnessMetric.RESTING_HR -> WellnessField(this, "Resting heart rate", value = { "${it.roundToLong()}" }, unit = "bpm")
            WellnessMetric.SLEEP -> WellnessField(this, "Sleep", value = ::formatSleep, formatChange = { "${wholeMinutes(it)}m" })
        }

/** The wellness fields the dashboard shows, in readiness order. */
val WELLNESS_FIELDS: List<WellnessField> = WellnessMetric.entries.map { it.field }

/** [sec] of sleep as `7h 05m`. */
fun formatSleep(sec: Double): String {
    val minutes = (sec / 60).roundToLong()
    return "${minutes / 60}h ${(minutes % 60).toString().padStart(2, '0')}m"
}

/**
 * One wellness tile: the latest value, its [baseline] (the mean of the [BASELINE_DAYS] before it, null with none) and
 * the change from it, whether that change is good, and the last [SPARK_DAYS] values.
 */
data class WellnessSummary(
    val field: WellnessField,
    val lastDate: LocalDate,
    val last: Double,
    val baseline: Double?,
    val spark: List<Pair<LocalDate, Double>>,
) {
    val change: Double? get() = baseline?.let { last - it }

    /** Whether the change from the baseline is in the field's good direction; no change counts as good. */
    val improving: Boolean? get() = change?.let { if (this.field.lowerIsBetter) it <= 0 else it >= 0 }

    /** The change with its sign, for example `+4 ms` or `−12m`. */
    val changeText: String?
        get() = change?.let { "${if (it >= 0) "+" else "−"}${this.field.formatChange(abs(it))}" }
}

/** A tile for each of [WELLNESS_FIELDS] that has values in [series]. */
fun wellnessSummaries(series: List<WellnessSeries>): List<WellnessSummary> =
    WELLNESS_FIELDS.mapNotNull { field ->
        val points = series.firstOrNull { it.field == field.key }?.points?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val (lastDate, last) = points.last()
        val before = points.filter { (d, _) -> d < lastDate && d.daysUntil(lastDate) <= BASELINE_DAYS }
        val spark = points.takeLast(SPARK_DAYS).map { (date, value) -> date.toJavaLocalDate() to value }
        WellnessSummary(field, lastDate.toJavaLocalDate(), last, before.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), spark)
    }

/**
 * This week against the plan: [runs] run so far, [planned] workouts, [done] and [missed] of them, [toGoM] still planned
 * from today, and the injury or illness [activeSpan] covering today.
 */
data class WeekProgress(
    val runs: Int,
    val planned: Int,
    val done: Int,
    val missed: Int,
    val toGoM: Double,
    val activeSpan: CalendarSpan? = null,
)

/** This week's progress; planned counts are zero without a plan context. */
val DashboardState.weekProgress: WeekProgress
    get() = weekProgress(plan?.thisWeek.orEmpty(), today, weeks.lastOrNull()?.runCount ?: 0, plan?.activeSpan)

/** Progress through [week], one week's chips, as of [today], with [runs] run so far and the [activeSpan] covering today. */
fun weekProgress(
    week: List<DayEntry>,
    today: LocalDate?,
    runs: Int,
    activeSpan: CalendarSpan? = null,
): WeekProgress =
    WeekProgress(
        runs = runs,
        planned = week.count { it.state.planned },
        done = week.count { it.state == EntryState.COMPLETED },
        missed = week.count { it.state == EntryState.MISSED },
        toGoM =
            week
                .filter {
                    it.state == EntryState.PLANNED && (today == null || it.date >= today)
                }.sumOf { it.plannedDistanceM ?: 0.0 },
        activeSpan = activeSpan,
    )

/** Whether this week has a missed run; with no plan applied (null) it has none. */
val WeekProgress?.hasMissedRuns: Boolean get() = (this?.missed ?: 0) > 0

/** The athlete switcher's line for an athlete with this week's progress, or with none (null) applied plan (SPEC AC 101). */
fun WeekProgress?.switcherSubtitle(): String =
    when {
        this == null -> "No plan applied"
        hasMissedRuns -> "Missed $missed of $planned · $done done"
        planned == 0 -> "No runs planned this week"
        done == planned -> "On track · $done of $planned"
        else -> "$done of $planned runs this week"
    }

/** Whether an athlete needs attention: a missed run this week or a pending writable suggestion (SPEC AC 102). */
fun attentionFlag(
    progress: WeekProgress?,
    pendingWritable: Int,
): Boolean = progress.hasMissedRuns || pendingWritable > 0

/**
 * The switcher's summary of an athlete with this week's [progress] (null with no plan applied) and [pendingWritable]
 * writable suggestions: the one place a summary and its flags are worked out (SPEC AC 101, 102).
 */
fun athleteSummary(
    progress: WeekProgress?,
    pendingWritable: Int,
): AthleteSummary = AthleteSummary(progress.switcherSubtitle(), attentionFlag(progress, pendingWritable), progress.hasMissedRuns)

/** Whether the switcher's trigger shows the flag: some athlete other than [selected] is flagged (SPEC AC 102). */
fun othersFlagged(
    summaries: Map<String, AthleteSummary>,
    selected: String,
): Boolean = summaries.any { (id, summary) -> id != selected && summary.flagged }

/** The headline sentence under this week's distance, in [units], led by any injury or illness covering today (AC 39). */
fun WeekProgress.sentence(units: Units): String {
    val since = activeSpan?.let { "${it.kind.displayName} since ${it.first.toJavaLocalDate().format(Dates.weekdayDayMonth)}. " }.orEmpty()
    if (planned == 0) {
        return since + if (runs == 0) "No runs yet this week." else "${countOf(runs, "run")} so far this week."
    }
    val toGo = if (toGoM > 0) ", ${units.distanceWithUnit(toGoM)} to go." else "."
    val missedText = if (missed > 0) " $missed missed." else ""
    return "$since$done of $planned planned runs done$toGo$missedText"
}

/** The mean distance of the completed weeks before this one, or null with none. */
val DashboardState.previousWeeksAverageM: Double?
    get() = weeks.dropLast(1).takeIf { it.isNotEmpty() }?.let { w -> w.sumOf { it.distanceM } / w.size }

/** What Today's card shows. */
enum class TodayView {
    /** Today's planned workouts. */
    WORKOUTS,

    /** The plan could not be read. */
    UNAVAILABLE,

    /** The plan is still being read. */
    LOADING,

    /** Nothing to show: the load failed and says so above. */
    NOTHING,

    /** No plan is applied. */
    NO_PLAN,

    /** The applied plan has no workout today. */
    REST,
}

/** Today's planned workouts. */
val DashboardState.todaysWorkouts: List<DayEntry> get() = plan?.upcoming?.filter { it.date == today }.orEmpty()

/** Which of [TodayView] the Today card shows. */
val DashboardState.todayView: TodayView
    get() {
        val plan = plan
        return when {
            todaysWorkouts.isNotEmpty() -> TodayView.WORKOUTS
            // With no plan applied, a calendar that could not be read still has no plan to speak of (QA-17).
            planUnavailable -> if (noPlanApplied) TodayView.NO_PLAN else TodayView.UNAVAILABLE
            plan == null -> if (loading) TodayView.LOADING else TodayView.NOTHING
            plan.planId == null -> TodayView.NO_PLAN
            else -> TodayView.REST
        }
    }

/**
 * The weekly distance chart: completed weeks, this week with its planned target, then planned weeks ahead, and the
 * effective [ceiling] its dashed line marks, null for none (SPEC AC 105). When some runs are matched to the plan's
 * workouts ([split]), each completed bar stacks [VolumeStack]'s parts and [notInPlan] says whether any bar has runs
 * that are not.
 */
data class VolumeChart(
    val bars: List<ChartBar>,
    val first: LocalDate?,
    val last: LocalDate?,
    val weeksAhead: Int,
    val ceiling: Double? = null,
    val split: Boolean = false,
    val notInPlan: Boolean = false,
)

/** The parts a completed week's bar stacks, bottom up: runs not matched to the plan, easy running, then harder running. */
enum class VolumeStack { NOT_IN_PLAN, EASY, HARD }

/** [DashboardState]'s weekly distance chart in [units]; bars are labelled with whole units. */
fun DashboardState.volumeChart(units: Units): VolumeChart {
    val plan = plan
    val ahead = plan?.plannedWeeks.orEmpty().filter { it.second > 0 }
    val splits = plan?.weekSplits.orEmpty()
    val split = weeks.any { (splits[it.weekStart.toJavaLocalDate()]?.matchedM ?: 0.0) > 0 }
    val bars =
        weeks.mapIndexed { i, w ->
            val now = i == weeks.lastIndex
            val s = splits[w.weekStart.toJavaLocalDate()] ?: WeekSplit()
            ChartBar(
                label = wholeNumber(units.of(w.distanceM)),
                value = units.of(w.distanceM),
                kind = if (now) BarKind.NOW else BarKind.PAST,
                target = if (now) plan?.plannedDistanceThisWeekM?.takeIf { it > 0 }?.let(units::of) else null,
                stack = if (split) listOf((w.distanceM - s.matchedM).coerceAtLeast(0.0), s.easyM, s.hardM).map(units::of) else null,
            )
        } + ahead.map { (_, m) -> ChartBar(wholeNumber(units.of(m)), units.of(m), BarKind.PLANNED) }
    val first = weeks.firstOrNull()?.weekStart?.toJavaLocalDate()
    val last = (ahead.lastOrNull()?.first ?: weeks.lastOrNull()?.weekStart?.toJavaLocalDate())?.plusDays(6)
    val notInPlan = split && bars.any { (it.stack?.get(VolumeStack.NOT_IN_PLAN.ordinal) ?: 0.0) > NOT_IN_PLAN_EPSILON }
    return VolumeChart(bars, first, last, ahead.size, ceilingM?.let(units::of), split, notInPlan)
}

/** Below this, in the display unit, a bar's unmatched part is rounding, not a run. */
private const val NOT_IN_PLAN_EPSILON = 0.05

/** The zones the weekly chart and the easy share count as threshold and faster; every other zone counts as easy. */
private val HARD_ZONES = setOf(Zone.SUB_T, Zone.T, Zone.I, Zone.R)

/** A week's distance run in workouts of the plan, split into [easyM], slower than threshold, and [hardM], threshold and faster. */
data class WeekSplit(
    val easyM: Double = 0.0,
    val hardM: Double = 0.0,
) {
    val matchedM: Double get() = easyM + hardM

    operator fun plus(other: WeekSplit) = WeekSplit(easyM + other.easyM, hardM + other.hardM)
}

/**
 * The share of [w]'s planned distance at threshold and faster ([HARD_ZONES]), strides and hill sprints counting as easy;
 * an easy or long run without steps is all easy, and any other workout without steps unknown (null).
 */
fun hardShare(w: ClassifiedWorkout): Double? {
    val total = w.zoneDistanceM.values.sum()
    if (total <= 0) return if (w.kind == WorkoutKind.EASY || w.kind == WorkoutKind.LONG) 0.0 else null
    return w.zoneDistanceM
        .filterKeys { it in HARD_ZONES }
        .values
        .sum() / total
}

/**
 * Each week's (by its Monday) split of the [activities] that count for volume and that [matched] pairs with a plan
 * workout: each run's distance split by that workout's [hardShare]. Runs with no workout, or one of unknown share, are
 * left out, so a week's split can be less than its distance.
 */
fun weekSplits(
    activities: List<RunActivity>,
    matched: (RunActivity) -> ClassifiedWorkout?,
): Map<LocalDate, WeekSplit> =
    activities
        .filter(Analytics::countsForVolume)
        .mapNotNull { a ->
            val share = matched(a)?.let(::hardShare) ?: return@mapNotNull null
            val distance = a.distanceM ?: 0.0
            mondayOnOrBefore(a.startDateLocal.date.toJavaLocalDate()) to WeekSplit(distance * (1 - share), distance * share)
        }.groupBy({ it.first }, { it.second })
        .mapValues { (_, parts) -> parts.reduce(WeekSplit::plus) }

/** Completed weeks the headline's easy share is read over. */
const val EASY_SHARE_WEEKS = 4

/**
 * The easy share of the last [EASY_SHARE_WEEKS] completed weeks: their easy running over all the running matched to
 * the plan; null when that is under half of their distance, so the share speaks for most of the running, or is none.
 */
val DashboardState.easyShare: Double?
    get() {
        val splits = plan?.weekSplits ?: return null
        val recent = weeks.dropLast(1).takeLast(EASY_SHARE_WEEKS)
        val split = recent.mapNotNull { splits[it.weekStart.toJavaLocalDate()] }.fold(WeekSplit(), WeekSplit::plus)
        if (split.matchedM <= 0 || split.matchedM < recent.sumOf { it.distanceM } / 2) return null
        return split.easyM / split.matchedM
    }

/** [share] as a whole percentage, as in "82". */
fun percent(share: Double): String = "${(share * PERCENT).roundToLong()}"

private const val PERCENT = 100

/** [v] rounded to a whole number, as a chart axis or bar label. */
fun wholeNumber(v: Double): String = "${v.roundToLong()}"

/** [rows] as the Today card's one-line step summary, null without steps (SPEC AC 104). */
fun oneLine(rows: List<StepRow>): String? = rows.takeIf { it.isNotEmpty() }?.joinToString(" · ") { it.label }

/** The first paced step in [zone] (SPEC AC 104). */
fun mainSet(
    rows: List<StepRow>,
    zone: Zone?,
): StepRow? = rows.firstOrNull { it.zone == zone && it.pace != null }

/**
 * The Today card's first paced step in the workout's classified main zone, including steps inside repeat blocks
 * (SPEC AC 104). The block's label stays collapsed, while its pace comes from the matching leaf.
 */
fun mainSet(
    rows: List<StepRow>,
    doc: WorkoutDoc?,
    units: Units,
): StepRow? {
    val steps = doc?.steps.orEmpty()
    val zone = WorkoutClassifier.mainZone(steps)
    val leaf = doc?.leaves()?.firstOrNull { WorkoutClassifier.leafZone(it) == zone && it.pace != null } ?: return null
    val rowIndex =
        steps.indexOfFirst { node ->
            when (node) {
                is LeafStep -> node == leaf
                is RepeatBlock -> leaf in node.steps
            }
        }
    val row = rows.getOrNull(rowIndex) ?: return null
    val pace = stepRows(WorkoutDoc(listOf(leaf)), units).single().pace ?: return null
    return row.copy(zone = zone, pace = pace)
}

/** The Today card's hint about [next], the next planned workout after [today]: "Tomorrow: …" when it is tomorrow (SPEC AC 104). */
fun upNext(
    today: LocalDate,
    next: DayEntry,
): String = if (next.date == today.plusDays(1)) "Tomorrow: ${next.title}" else "Next: ${next.date.format(Dates.weekdayDay)} · ${next.title}"

/** One row of the Current paces card. */
data class PaceRow(
    val zone: Zone,
    val label: String,
    val band: PaceBand,
)

/** The Current paces card: the VDOT the plan's paces imply, null when they imply none, and its rows (SPEC AC 106). */
data class PaceCard(
    val vdot: Double?,
    val rows: List<PaceRow>,
)

/** The zones a Daniels plan's paces card lists, in order. */
private val DANIELS_CARD_ZONES = listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R)

/**
 * The Current paces card for a plan whose steps label [paces] (sec/mi by zone), read under the method they imply
 * ([methodImpliedBy]) and the VDOT that method reads from them ([TrainingMethod.vdotFromPaces]). A Singles plan's rows
 * are E and the 3, 6 and 10 minute sub-T bands, a Daniels plan's E, M, T, I and R. A row is the plan's own band where
 * it labels one, else the VDOT's; a Singles plan's own sub-T band stands in for the VDOT's sub-T band nearest it.
 */
fun paceCard(paces: Map<Zone, PaceBand>): PaceCard {
    val method = methodImpliedBy(paces)
    val vdot = method.vdotFromPaces(paces)
    val bands = vdot?.let(method::bands)
    if (method.id == MethodId.SINGLES) {
        val easy = (paces[Zone.E] ?: bands?.e)?.let { PaceRow(Zone.E, Zone.E.nameWithCode, it) }
        return PaceCard(vdot, listOfNotNull(easy) + singlesSubTRows(paces[Zone.SUB_T], bands))
    }
    val derived = bands?.byZone().orEmpty().toMap()
    return PaceCard(vdot, DANIELS_CARD_ZONES.mapNotNull { z -> (paces[z] ?: derived[z])?.let { PaceRow(z, z.nameWithCode, it) } })
}

/** The sub-T rows: [bands]' 3, 6 and 10 minute bands with the plan's [own] band in place of the nearest, else [own] alone. */
private fun singlesSubTRows(
    own: PaceBand?,
    bands: MethodBands?,
): List<PaceRow> {
    if (bands == null) return listOfNotNull(own?.let { PaceRow(Zone.SUB_T, Zone.SUB_T.displayName, it) })
    val reps = listOf(bands.subT3 to "3 min", bands.subT6 to "6 min", bands.subT10 to "10 min").mapNotNull { (b, r) -> b?.let { it to r } }
    val replaced = own?.let { o -> reps.indices.minByOrNull { abs(reps[it].first.midSecPerMi - o.midSecPerMi) } }
    return reps.mapIndexed { i, (band, r) -> PaceRow(Zone.SUB_T, "Sub-T $r", if (i == replaced) own else band) }
}

/**
 * A column of the Recent runs table: its [title], [kind] and [weight], and the [cell] it shows of a run. The time is the
 * run's elapsed time beside its moving pace, so its head says "Elapsed" (COR-3).
 */
enum class RecentRunColumn(
    val title: String,
    val kind: CellKind,
    val weight: Float,
    val cell: (RunCells) -> String,
) {
    DATE("Date", CellKind.LABEL, 0.9f, RunCells::date),
    RUN("Run", CellKind.TEXT, 2.4f, RunCells::name),
    DISTANCE("Distance", CellKind.NUMERIC, 1.1f, RunCells::distance),
    TIME("Elapsed", CellKind.NUMERIC, 1.1f, RunCells::time),
    PACE("Pace", CellKind.NUMERIC, 0.9f, RunCells::pace),
    AVG_HR("Avg HR", CellKind.NUMERIC, 1f, RunCells::heartRate),
}

/** The Recent runs columns at [width]: below the Medium width the time is dropped and heart rate stays (DB-8). */
fun recentRunColumns(width: Dp): List<RecentRunColumn> =
    RecentRunColumn.entries.filter { it != RecentRunColumn.TIME || width >= Breakpoints.Medium }

/** The narrowest a wellness tile gets; any narrower and the tiles wrap (DESIGN §Window sizes, SPEC AC 108). */
val TileMinWidth = 220.dp

/** How many wellness tiles fit side by side in [width] with [gap] between them, none narrower than [TileMinWidth]; at least one. */
fun tilesPerRow(
    width: Dp,
    gap: Dp = Spacing.section,
): Int = ((width + gap) / (TileMinWidth + gap)).toInt().coerceAtLeast(1)

/**
 * "week n of N" for a plan applied from [start] whose last workout is [lastDay] days after it, as of [today]; null
 * outside it. Weeks are numbered as the plan builder numbers them: when the plan was asked to start on
 * [requestedStart], a later day of its first week, that week is the "lead-in week" and full week 1 is the next, with N
 * the full weeks (`PlanSpec.fullWeekOf`).
 */
fun planWeek(
    start: LocalDate,
    lastDay: Int,
    today: LocalDate,
    requestedStart: LocalDate? = null,
): String? {
    if (today < start) return null
    val index = ChronoUnit.WEEKS.between(start, today)
    val weeks = ChronoUnit.WEEKS.between(start, start.plusDays(lastDay.toLong())) + 1
    if (index >= weeks) return null
    val leadIn = leadInWeeks(start, requestedStart)
    val fullWeek = index + 1 - leadIn
    return if (fullWeek < 1) "lead-in week" else "week $fullWeek of ${weeks - leadIn}"
}

/** How long ago [loadedAt] was as of [now]: "Updated just now", "… 5 min ago" or "… 2 h ago" (DB-5). */
fun updatedText(
    loadedAt: Instant,
    now: Instant,
): String {
    val elapsed = Duration.between(loadedAt, now)
    return when {
        elapsed.toMinutes() < 1 -> "Updated just now"
        elapsed.toHours() < 1 -> "Updated ${elapsed.toMinutes()} min ago"
        else -> "Updated ${elapsed.toHours()} h ago"
    }
}
