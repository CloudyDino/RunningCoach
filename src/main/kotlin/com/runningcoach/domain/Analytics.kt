package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt

/** One Monday–Sunday week of running volume. */
data class WeekVolume(
    val weekStart: LocalDate,
    val distanceM: Double,
    val movingTimeSec: Long,
    val runCount: Int,
) {
    /** The week's volume in [unit]: its distance or its moving time. */
    fun volume(unit: VolumeUnit): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> distanceM
            VolumeUnit.TIME_SEC -> movingTimeSec.toDouble()
        }
}

/** How the athlete has been running: [runsPerWeek], the weekdays run on, [runDays], and the usual [longRunDay], one of them. */
data class RunPattern(
    val runsPerWeek: Int,
    val runDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
)

/** One wellness field's values by date, oldest first. */
data class WellnessSeries(
    val field: String,
    val points: List<Pair<LocalDate, Double>>,
)

/** Dashboard figures computed from activities and wellness records. */
object Analytics {
    /** Completed weeks current volume and the recent longest run are taken from (AC 40, 56). */
    const val CURRENT_VOLUME_WEEKS = 4L

    /** Completed weeks race readiness takes the longest run from (SPEC AC 153): app default (no book source). */
    const val READINESS_LONGEST_RUN_WEEKS = 8L

    /** Completed weeks established volume is looked for in (AC 43); a caller reads this much history for it. */
    const val ESTABLISHED_LOOKBACK_WEEKS = 52L
    private const val ESTABLISHED_RUN_WEEKS = 3

    /** Weeks back from today an injury rules out regain (AC 150): app default (no book source). */
    const val RECENT_INJURY_WEEKS = 12L

    /** Completed weeks the run pattern is read from, and the fewest usable ones it needs: app default (no book source). */
    const val RUN_PATTERN_WEEKS = 8L
    private const val RUN_PATTERN_MIN_WEEKS = 3

    // A weekday run on in at least this share of the usable weeks is a run day: app default (no book source).
    private const val RUN_DAY_SHARE = 0.25

    /** Whether [a] adds to weekly volume: a running type with a positive distance (AC 1, 2). */
    fun countsForVolume(a: RunActivity): Boolean = a.type in RUN_TYPES && (a.distanceM ?: 0.0) > 0

    /** Volume of each week from [from]'s Monday through [to]'s Monday, oldest first; a week without runs is zero. */
    fun weeklyVolumes(
        activities: List<RunActivity>,
        from: LocalDate,
        to: LocalDate,
    ): List<WeekVolume> {
        val byWeek = activities.filter(::countsForVolume).groupBy { mondayOnOrBefore(it.startDateLocal.toLocalDate()) }
        return generateSequence(mondayOnOrBefore(from)) { it.plusWeeks(1) }
            .takeWhile { it <= mondayOnOrBefore(to) }
            .map { weekStart ->
                val runs = byWeek[weekStart].orEmpty()
                WeekVolume(
                    weekStart = weekStart,
                    distanceM = runs.sumOf { it.distanceM ?: 0.0 },
                    movingTimeSec = runs.sumOf { (it.movingTimeSec ?: 0).toLong() },
                    runCount = runs.size,
                )
            }.toList()
    }

    /** One series per field present in any of [records], sorted by field name (AC 3). */
    fun wellnessSeries(records: List<WellnessRecord>): List<WellnessSeries> {
        val sorted = records.sortedBy { it.date }
        return sorted
            .flatMap { it.values.keys }
            .toSortedSet()
            .map { field -> WellnessSeries(field, sorted.mapNotNull { r -> r.values[field]?.let { r.date to it } }) }
    }

    /**
     * The ceiling rule 1 and the dashboard ceiling line hold the athlete to (AC 147): the athlete's stored [override]
     * for the unit, else, with an [appliedPlan], the [appliedPlanPeak] its record stores, else that plan's highest
     * week (an external plan, or a record written before peaks were stored); null with neither an override nor an
     * applied plan. A plan that is not applied never sets the ceiling, so pass null for it.
     */
    fun effectiveCeiling(
        override: Double?,
        appliedPlan: AnalysedPlan?,
        appliedPlanPeak: Double?,
    ): Double? = override ?: appliedPlan?.let { plan -> appliedPlanPeak ?: (0 until plan.weekCount).maxOfOrNull(plan::weekVolume) }

    /**
     * The athlete's progression basis in [unit] as of [today], from [activities] covering at least the
     * [ESTABLISHED_LOOKBACK_WEEKS] weeks before it, the in-app injury [reports] and the calendar [spans]: current
     * volume, established volume, the longest recent run, whether an injury is recent (AC 40, 43, 56, 150) and the
     * biggest week of the past year ([peakWeek12]). The plan builder and the analysis both take it from here.
     */
    fun volumeBasis(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
        reports: List<InjuryReport>,
        spans: List<CalendarSpan>,
    ): ProgressionBasis =
        ProgressionBasis(
            currentVolume = currentVolume(activities, today, unit, spans, reports),
            establishedVolume = establishedVolume(activities, today, unit),
            recentInjury = recentInjury(reports, spans, today),
            recentLongestRun = recentLongestRun(activities, today, unit),
            peakWeek = peakWeek12(activities, today, unit),
        )

    /**
     * Current weekly volume in [unit]: the mean of the [CURRENT_VOLUME_WEEKS] completed weeks before [today]'s week. A
     * week overlapping any of [spans] that is LIMITED or UNAVAILABLE is left out whatever its volume (AC 15), and a zero
     * week overlapping a report's `startDate` through `resolvedOn` (or [today] while open) is left out (AC 40); any other
     * week counts, a zero one under only NORMAL spans included (AC 41). Null when those weeks hold no run (AC 42) or
     * all are left out.
     */
    fun currentVolume(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
        spans: List<CalendarSpan>,
        reports: List<InjuryReport>,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        val weeks = weeklyVolumes(activities, currentWeek.minusWeeks(CURRENT_VOLUME_WEEKS), currentWeek.minusWeeks(1))
        if (weeks.none { it.runCount > 0 }) return null
        return weeks
            .filterNot { week -> leftOutOfCurrentVolume(week, unit, spans, reports, today) }
            .map { it.volume(unit) }
            .takeIf { it.isNotEmpty() }
            ?.average()
    }

    /**
     * Whether [currentVolume] leaves [week] out as saying nothing of capacity: it overlaps a LIMITED or UNAVAILABLE one of
     * [spans] (AC 15), or it is a zero week in [unit] overlapping a report's `startDate` through `resolvedOn` (or [today]
     * while open, AC 40). The too-hard check leaves the same weeks out of its plan-adherence comparisons (COR-3).
     */
    fun leftOutOfCurrentVolume(
        week: WeekVolume,
        unit: VolumeUnit,
        spans: List<CalendarSpan>,
        reports: List<InjuryReport>,
        today: LocalDate,
    ): Boolean =
        restricted(spans, week.weekStart) ||
            (week.volume(unit) == 0.0 && reports.any { overlapsWeek(it.startDate, it.resolvedOn ?: today, week.weekStart) })

    /**
     * Established prior volume in [unit]: over the [ESTABLISHED_LOOKBACK_WEEKS] completed weeks before [today]'s week,
     * the largest minimum of any [ESTABLISHED_RUN_WEEKS] consecutive weeks; null when that is not positive (AC 43).
     */
    fun establishedVolume(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        return weeklyVolumes(activities, currentWeek.minusWeeks(ESTABLISHED_LOOKBACK_WEEKS), currentWeek.minusWeeks(1))
            .windowed(ESTABLISHED_RUN_WEEKS)
            .maxOfOrNull { window -> window.minOf { it.volume(unit) } }
            ?.takeIf { it > 0.0 }
    }

    /**
     * The athlete's biggest week in [unit]: the largest volume of the [ESTABLISHED_LOOKBACK_WEEKS] completed weeks
     * before [today]'s week; null when none holds a run. Weeks under any span count like the rest, as time away only
     * lowers a week (DOMAIN "New territory").
     */
    fun peakWeek12(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        return weeklyVolumes(activities, currentWeek.minusWeeks(ESTABLISHED_LOOKBACK_WEEKS), currentWeek.minusWeeks(1))
            .maxOfOrNull { it.volume(unit) }
            ?.takeIf { it > 0.0 }
    }

    /**
     * Whether an injury touches the [RECENT_INJURY_WEEKS] weeks up to [today]: a report from its `startDate` through
     * `resolvedOn` (or [today] while open), or a LIMITED or UNAVAILABLE INJURED span, covers any of those days (AC 150,
     * AC 19).
     */
    fun recentInjury(
        reports: List<InjuryReport>,
        spans: List<CalendarSpan>,
        today: LocalDate,
    ): Boolean {
        val from = today.minusWeeks(RECENT_INJURY_WEEKS)
        val injuries =
            reports.map { it.startDate to (it.resolvedOn ?: today) } +
                spans
                    .filter { it.kind == SpanKind.INJURED && it.restricts }
                    .map { it.first to it.last }
        return injuries.any { (first, last) -> first <= today && last >= from }
    }

    /**
     * The longest single counted run in [unit] (distance or moving time) of the [CURRENT_VOLUME_WEEKS] completed weeks
     * before [today]'s week, or null when there is none.
     */
    fun recentLongestRun(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double? = longestRun(activities, today, CURRENT_VOLUME_WEEKS, unit)

    /**
     * The longest single counted run in [unit] (distance or moving time) of the [weeks] completed weeks before [today]'s
     * week, or null when there is none: over [CURRENT_VOLUME_WEEKS] for the per-run guard, [READINESS_LONGEST_RUN_WEEKS]
     * for race readiness (SPEC AC 153).
     */
    fun longestRun(
        activities: List<RunActivity>,
        today: LocalDate,
        weeks: Long,
        unit: VolumeUnit,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        val from = currentWeek.minusWeeks(weeks)
        return activities
            .filter { countsForVolume(it) && it.startDateLocal.toLocalDate().let { day -> day >= from && day < currentWeek } }
            .mapNotNull {
                when (unit) {
                    VolumeUnit.DISTANCE_M -> it.distanceM
                    VolumeUnit.TIME_SEC -> it.movingTimeSec?.toDouble()
                }
            }.maxOrNull()
    }

    /** How many of the [weeks] completed weeks before [today]'s week hold a counted run (SPEC AC 153, 155). */
    fun weeksWithRuns(
        activities: List<RunActivity>,
        today: LocalDate,
        weeks: Long,
    ): Int {
        val currentWeek = mondayOnOrBefore(today)
        return weeklyVolumes(activities, currentWeek.minusWeeks(weeks), currentWeek.minusWeeks(1)).count { it.runCount > 0 }
    }

    /**
     * The athlete's [RunPattern] from the [RUN_PATTERN_WEEKS] completed weeks before [today]'s week, counting at most one
     * run a day. A week overlapping a LIMITED or UNAVAILABLE one of [spans] (AC 16), or without a run, says nothing
     * about the habit and is left out; null with fewer than [RUN_PATTERN_MIN_WEEKS] weeks left. Runs per week is the
     * median of their run days, rounded half-up
     * into the range a plan takes. A weekday run on in at least [RUN_DAY_SHARE] of the weeks is a run day, as is the
     * long-run day, the weekday that most often holds a week's longest run (the latest of equal ones, in a week and
     * between weekdays); too few run days for the runs a week are topped up with the most-run other weekdays.
     */
    fun recentRunPattern(
        activities: List<RunActivity>,
        today: LocalDate,
        spans: List<CalendarSpan>,
    ): RunPattern? {
        val currentWeek = mondayOnOrBefore(today)
        val from = currentWeek.minusWeeks(RUN_PATTERN_WEEKS)
        // Each day run on, with its longest run.
        val days =
            activities
                .filter(::countsForVolume)
                .groupBy { it.startDateLocal.toLocalDate() }
                .filterKeys { it >= from && it < currentWeek }
                .mapValues { (_, runs) -> runs.maxOf { it.distanceM ?: 0.0 } }
        val weeks =
            days.entries
                .groupBy { mondayOnOrBefore(it.key) }
                .filterKeys { week -> !restricted(spans, week) }
                .values
        if (weeks.size < RUN_PATTERN_MIN_WEEKS) return null
        val counts = weeks.map { it.size }.sorted()
        val median = (counts[(counts.size - 1) / 2] + counts[counts.size / 2]) / 2.0
        val runsPerWeek = median.roundToInt().coerceIn(PlanRequestValidator.RUNS_PER_WEEK)
        val longRuns = weeks.map { week -> week.maxWith(compareBy({ it.value }, { it.key })).key }
        val longRunDay = longRuns.groupBy { it.dayOfWeek }.maxWith(compareBy({ it.value.size }, { it.value.max() })).key
        val weeksRunOn = weeks.flatMap { week -> week.map { it.key.dayOfWeek } }.groupingBy { it }.eachCount()
        val usual = DayOfWeek.entries.filter { (weeksRunOn[it] ?: 0) >= RUN_DAY_SHARE * weeks.size }.toSet() + longRunDay
        val topUp = DayOfWeek.entries.filter { it !in usual }.sortedByDescending { weeksRunOn[it] ?: 0 }
        return RunPattern(runsPerWeek, usual + topUp.take((runsPerWeek - usual.size).coerceAtLeast(0)), longRunDay)
    }

    /** Whether a LIMITED or UNAVAILABLE one of [spans] shares a day with the Monday–Sunday week from [weekStart] (AC 15, 16). */
    private fun restricted(
        spans: List<CalendarSpan>,
        weekStart: LocalDate,
    ): Boolean = spans.any { it.restricts && overlapsWeek(it.first, it.last, weekStart) }

    /** Whether [first] through [last] shares a day with the Monday–Sunday week from [weekStart]. */
    private fun overlapsWeek(
        first: LocalDate,
        last: LocalDate,
        weekStart: LocalDate,
    ): Boolean = first < weekStart.plusWeeks(1) && last >= weekStart
}
