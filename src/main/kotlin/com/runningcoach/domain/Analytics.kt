package com.runningcoach.domain

import java.time.LocalDate

/** One Monday–Sunday week of running volume. */
data class WeekVolume(
    val weekStart: LocalDate,
    val distanceM: Double,
    val movingTimeSec: Long,
    val runCount: Int,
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

    /** Completed weeks established volume is looked for in (AC 43); a caller reads this much history for it. */
    const val ESTABLISHED_LOOKBACK_WEEKS = 52L
    private const val ESTABLISHED_RUN_WEEKS = 3

    /** Weeks back from today an injury rules out regain (AC 150): app default (no book source). */
    const val RECENT_INJURY_WEEKS = 12L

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
     * volume, established volume, the longest recent run and whether an injury is recent (AC 40, 43, 56, 150). The
     * plan builder and the analysis both take it from here.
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
        )

    /**
     * Current weekly volume in [unit]: the mean of the [CURRENT_VOLUME_WEEKS] completed weeks before [today]'s week. A
     * zero week overlapping any of [spans] or a report's `startDate` through `resolvedOn` (or [today] while open) is
     * left out (AC 40); any other zero week counts (AC 41). Null when those weeks hold no run (AC 42) or all are left out.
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
        val absences = spans.map { it.first to it.last } + reports.map { it.startDate to (it.resolvedOn ?: today) }
        return weeks
            .filterNot { week ->
                week.volume(unit) == 0.0 &&
                    absences.any { (first, last) -> first < week.weekStart.plusWeeks(1) && last >= week.weekStart }
            }.map { it.volume(unit) }
            .takeIf { it.isNotEmpty() }
            ?.average()
    }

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
     * Whether an injury touches the [RECENT_INJURY_WEEKS] weeks up to [today]: a report from its `startDate` through
     * `resolvedOn` (or [today] while open), or an INJURED span, covers any of those days (AC 150).
     */
    fun recentInjury(
        reports: List<InjuryReport>,
        spans: List<CalendarSpan>,
        today: LocalDate,
    ): Boolean {
        val from = today.minusWeeks(RECENT_INJURY_WEEKS)
        val injuries =
            reports.map { it.startDate to (it.resolvedOn ?: today) } +
                spans.filter { it.kind == SpanKind.INJURED }.map { it.first to it.last }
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
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        val from = currentWeek.minusWeeks(CURRENT_VOLUME_WEEKS)
        return activities
            .filter { countsForVolume(it) && it.startDateLocal.toLocalDate().let { day -> day >= from && day < currentWeek } }
            .mapNotNull {
                when (unit) {
                    VolumeUnit.DISTANCE_M -> it.distanceM
                    VolumeUnit.TIME_SEC -> it.movingTimeSec?.toDouble()
                }
            }.maxOrNull()
    }

    private fun WeekVolume.volume(unit: VolumeUnit): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> distanceM
            VolumeUnit.TIME_SEC -> movingTimeSec.toDouble()
        }
}
