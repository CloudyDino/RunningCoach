package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** Rebase a plan's weekly levels onto a new first week, preserving lead-in baselines. */
internal fun rebaseLevels(
    replaced: WeekLevels,
    replacedWeek1: LocalDate,
    revisedWeek1: LocalDate,
    revisedWeeks: Int,
    leadIn: Boolean,
): WeekLevels {
    val offset = (daysBetweenLong(replacedWeek1, revisedWeek1) / DAYS_PER_WEEK).toInt()
    val last = replaced.weeks.lastOrNull() ?: replaced.beforeWeek1
    val level = { week: Int -> if (week < 0) replaced.beforeWeek1 else replaced.weeks.getOrElse(week) { last } }
    return WeekLevels(
        level(offset - 1),
        List(revisedWeeks) { level(offset + it) },
        level(offset - 1).takeIf { leadIn },
        level(offset - 2).takeIf { leadIn },
    )
}
