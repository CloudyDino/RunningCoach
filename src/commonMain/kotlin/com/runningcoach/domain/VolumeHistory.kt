package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** Activity-based progression inputs shared by desktop and browser. */
internal object VolumeHistory {
    const val CURRENT_VOLUME_WEEKS = 4L
    const val ESTABLISHED_LOOKBACK_WEEKS = 52L
    const val RECENT_INJURY_WEEKS = 12L
    private const val ESTABLISHED_RUN_WEEKS = 3

    fun basis(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
        reports: List<InjuryReport>,
        spans: List<CalendarSpan>,
    ): ProgressionBasis =
        ProgressionBasis(
            currentVolume = currentVolume(activities, today, unit, spans, reports),
            establishedVolume = establishedVolume(activities, today, unit),
            recentInjury = recentInjury(reports, spans, today, RECENT_INJURY_WEEKS.toInt()),
            recentLongestRun = longestRun(activities, today, CURRENT_VOLUME_WEEKS.toInt(), unit),
            peakWeek = peakWeek(activities, today, unit),
            recentRuns = RunSpikeGuard.history(activities, today, unit),
        )

    fun currentVolume(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
        spans: List<CalendarSpan>,
        reports: List<InjuryReport>,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        val weeks =
            weeklyVolumes(
                activities,
                currentWeek.minus(CURRENT_VOLUME_WEEKS.toInt(), DateTimeUnit.WEEK),
                currentWeek.minus(1, DateTimeUnit.WEEK),
            )
        if (weeks.none { it.runCount > 0 }) return null
        return weeks
            .filterNot { leftOut(it, unit, spans, reports, today) }
            .map { it.volume(unit) }
            .takeIf { it.isNotEmpty() }
            ?.average()
    }

    fun leftOut(
        week: WeekVolume,
        unit: VolumeUnit,
        spans: List<CalendarSpan>,
        reports: List<InjuryReport>,
        today: LocalDate,
    ): Boolean =
        restricted(spans, week.weekStart) ||
            (week.volume(unit) == 0.0 && reports.any { overlapsWeek(it.startDate, it.resolvedOn ?: today, week.weekStart) })

    fun establishedVolume(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double? =
        completedWeeks(activities, today, ESTABLISHED_LOOKBACK_WEEKS.toInt())
            .windowed(ESTABLISHED_RUN_WEEKS)
            .maxOfOrNull { window -> window.minOf { it.volume(unit) } }
            ?.takeIf { it > 0.0 }

    fun peakWeek(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double? = completedWeeks(activities, today, ESTABLISHED_LOOKBACK_WEEKS.toInt()).maxOfOrNull { it.volume(unit) }?.takeIf { it > 0.0 }

    fun longestRun(
        activities: List<RunActivity>,
        today: LocalDate,
        weeks: Int,
        unit: VolumeUnit,
    ): Double? {
        val currentWeek = mondayOnOrBefore(today)
        val from = currentWeek.minus(weeks, DateTimeUnit.WEEK)
        return activities
            .filter { countsForVolume(it) && it.startDateLocal.date.let { day -> day >= from && day < currentWeek } }
            .mapNotNull {
                when (unit) {
                    VolumeUnit.DISTANCE_M -> it.distanceM
                    VolumeUnit.TIME_SEC -> it.movingTimeSec?.toDouble()
                }
            }.maxOrNull()
    }

    private fun completedWeeks(
        activities: List<RunActivity>,
        today: LocalDate,
        weeks: Int,
    ): List<WeekVolume> {
        val currentWeek = mondayOnOrBefore(today)
        return weeklyVolumes(activities, currentWeek.minus(weeks, DateTimeUnit.WEEK), currentWeek.minus(1, DateTimeUnit.WEEK))
    }

    fun restricted(
        spans: List<CalendarSpan>,
        weekStart: LocalDate,
    ): Boolean = spans.any { it.restricts && overlapsWeek(it.first, it.last, weekStart) }

    private fun overlapsWeek(
        first: LocalDate,
        last: LocalDate,
        weekStart: LocalDate,
    ): Boolean = first < weekStart.plus(1, DateTimeUnit.WEEK) && last >= weekStart
}
