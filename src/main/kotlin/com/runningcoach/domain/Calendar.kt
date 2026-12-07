package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * The Monday on or before [date]: the first day of its Monday-to-Sunday week, and the folder start intervals.icu dates
 * a plan starting on [date] from (SPEC AC 129).
 */
fun mondayOnOrBefore(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** [date]'s week index counted from the Monday [folderStart]: 0 for that week, negative before it. */
fun weekIndexFrom(
    folderStart: LocalDate,
    date: LocalDate,
): Int = Math.floorDiv(ChronoUnit.DAYS.between(folderStart, date), DAYS_PER_WEEK.toLong()).toInt()

/** A folder's workouts on the calendar, or why they cannot be dated. */
sealed interface FolderCalendar {
    /** Each workout with its date, in folder order. */
    data class Aligned(
        val dated: List<Pair<PlanWorkout, LocalDate>>,
    ) : FolderCalendar

    data class Misaligned(
        val error: String,
    ) : FolderCalendar
}

/** Places plan folders and planned events on the calendar. */
object CalendarMapper {
    /** [workouts] dated at [folder]'s start plus `day` (AC 5); a missing or non-Monday start dates none (AC 6). */
    fun folderCalendar(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
    ): FolderCalendar {
        val start = folder.startDate
        return when {
            start == null -> FolderCalendar.Misaligned("Folder '${folder.name}' (${folder.id}) has no start date")
            start.dayOfWeek != DayOfWeek.MONDAY ->
                FolderCalendar.Misaligned("Folder '${folder.name}' (${folder.id}) starts on ${start.dayOfWeek}, $start, not a Monday")
            else -> FolderCalendar.Aligned(workouts.map { it to start.plusDays(it.day.toLong()) })
        }
    }
}
