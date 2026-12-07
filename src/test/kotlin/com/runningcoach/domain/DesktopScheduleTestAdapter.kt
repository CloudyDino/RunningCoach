package com.runningcoach.domain

import kotlinx.datetime.toJavaDayOfWeek
import kotlinx.datetime.toKotlinDayOfWeek
import java.time.DayOfWeek

internal data class DesktopSchedule(
    val runDays: List<DayOfWeek>,
    val qualityDays: List<DayOfWeek>,
    val raceWeekEasyDays: List<DayOfWeek>,
)

internal fun desktopSchedule(spec: PlanSpec): DesktopSchedule {
    val schedule = schedule(spec)
    return DesktopSchedule(
        schedule.runDays.map { it.toJavaDayOfWeek() },
        schedule.qualityDays.map { it.toJavaDayOfWeek() },
        schedule.raceWeekEasyDays.map { it.toJavaDayOfWeek() },
    )
}

internal fun desktopPickSpaced(
    candidates: List<DayOfWeek>,
    count: Int,
    fixed: Set<DayOfWeek>,
): List<DayOfWeek> =
    pickSpaced(candidates.map { it.toKotlinDayOfWeek() }, count, fixed.map { it.toKotlinDayOfWeek() }.toSet())
        .map { it.toJavaDayOfWeek() }
