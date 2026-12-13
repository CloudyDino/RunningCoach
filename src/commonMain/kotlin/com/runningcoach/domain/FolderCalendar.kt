package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** A plan folder; [startDate] is null when intervals.icu stores none. */
data class FolderSnapshot(
    val id: Long,
    val name: String,
    val startDate: LocalDate?,
    val description: String? = null,
    val athleteId: String? = null,
    val startingCtl: Int? = null,
    val startingAtl: Int? = null,
)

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
            else -> FolderCalendar.Aligned(workouts.map { it to start.plus(it.day, DateTimeUnit.DAY) })
        }
    }
}
