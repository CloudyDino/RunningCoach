package com.runningcoach.ui

import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.wholeMinutes
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ChartBar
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

/** A wellness field the dashboard shows: its key in the series, title, whether lower is better, and how values and changes read. */
data class WellnessField(
    val key: String,
    val title: String,
    val lowerIsBetter: Boolean,
    val format: (Double) -> String,
    val formatChange: (Double) -> String = format,
)

/** The wellness fields the dashboard shows, in order. */
val WELLNESS_FIELDS =
    listOf(
        WellnessField("hrv", "HRV", lowerIsBetter = false, format = { "${it.roundToLong()} ms" }),
        WellnessField("restingHR", "Resting heart rate", lowerIsBetter = true, format = { "${it.roundToLong()} bpm" }),
        WellnessField(
            "sleepSecs",
            "Sleep",
            lowerIsBetter = false,
            format = ::formatSleep,
            formatChange = { "${wholeMinutes(it)}m" },
        ),
    )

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
    val changeText: String? get() = change?.let { "${if (it >= 0) "+" else "−"}${this.field.formatChange(abs(it))}" }
}

/** A tile for each of [WELLNESS_FIELDS] that has values in [series]. */
fun wellnessSummaries(series: List<WellnessSeries>): List<WellnessSummary> =
    WELLNESS_FIELDS.mapNotNull { field ->
        val points = series.firstOrNull { it.field == field.key }?.points?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val (lastDate, last) = points.last()
        val before = points.filter { (d, _) -> d < lastDate && ChronoUnit.DAYS.between(d, lastDate) <= BASELINE_DAYS }
        WellnessSummary(field, lastDate, last, before.takeIf { it.isNotEmpty() }?.map { it.second }?.average(), points.takeLast(SPARK_DAYS))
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
    get() {
        val week = plan?.thisWeek.orEmpty()
        val today = today
        return WeekProgress(
            runs = weeks.lastOrNull()?.runCount ?: 0,
            planned = week.count { it.state.planned },
            done = week.count { it.state == EntryState.COMPLETED },
            missed = week.count { it.state == EntryState.MISSED },
            toGoM =
                week
                    .filter {
                        it.state == EntryState.PLANNED && (today == null || it.date >= today)
                    }.sumOf { it.plannedDistanceM ?: 0.0 },
            activeSpan = plan?.activeSpan,
        )
    }

/** The headline sentence under this week's distance, in [units], led by any injury or illness covering today (AC 39). */
fun WeekProgress.sentence(units: Units): String {
    val since = activeSpan?.let { "${it.kind.displayName} since ${it.first.format(Dates.weekdayDayMonth)}. " }.orEmpty()
    if (planned == 0) {
        return since + if (runs == 0) "No runs yet this week." else "$runs ${if (runs == 1) "run" else "runs"} so far this week."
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
            planUnavailable -> TodayView.UNAVAILABLE
            plan == null -> if (loading) TodayView.LOADING else TodayView.NOTHING
            plan.planId == null -> TodayView.NO_PLAN
            else -> TodayView.REST
        }
    }

/** The weekly distance chart: completed weeks, this week with its planned target, then planned weeks ahead. */
data class VolumeChart(
    val bars: List<ChartBar>,
    val first: LocalDate?,
    val last: LocalDate?,
    val weeksAhead: Int,
)

/** [DashboardState]'s weekly distance chart in [units]; bars are labelled with whole units. */
fun DashboardState.volumeChart(units: Units): VolumeChart {
    val plan = plan
    val ahead = plan?.plannedWeeks.orEmpty().filter { it.second > 0 }
    val bars =
        weeks.mapIndexed { i, w ->
            val now = i == weeks.lastIndex
            ChartBar(
                label = wholeNumber(units.of(w.distanceM)),
                value = units.of(w.distanceM),
                kind = if (now) BarKind.NOW else BarKind.PAST,
                target = if (now) plan?.plannedDistanceThisWeekM?.takeIf { it > 0 }?.let(units::of) else null,
            )
        } + ahead.map { (_, m) -> ChartBar(wholeNumber(units.of(m)), units.of(m), BarKind.PLANNED) }
    val first = weeks.firstOrNull()?.weekStart
    val last = (ahead.lastOrNull()?.first ?: weeks.lastOrNull()?.weekStart)?.plusDays(6)
    return VolumeChart(bars, first, last, ahead.size)
}

/** [v] rounded to a whole number, as a chart axis or bar label. */
fun wholeNumber(v: Double): String = "${v.roundToLong()}"
