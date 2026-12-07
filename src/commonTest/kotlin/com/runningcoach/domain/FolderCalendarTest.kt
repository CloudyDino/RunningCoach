package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class FolderCalendarTest {
    private val workouts =
        listOf(
            PlanWorkout(1, 9, 0, "Easy 3.0 mi", null, null),
            PlanWorkout(2, 9, 10, "Long Run 8.0 mi", null, null),
        )

    @Test
    fun datesWorkoutsFromMondayInFolderOrder() {
        val calendar = CalendarMapper.folderCalendar(FolderSnapshot(9, "Spring", LocalDate(2027, 3, 1)), workouts)
        assertEquals(
            FolderCalendar.Aligned(listOf(workouts[0] to LocalDate(2027, 3, 1), workouts[1] to LocalDate(2027, 3, 11))),
            calendar,
        )
    }

    @Test
    fun rejectsMissingOrMisalignedStart() {
        assertEquals(
            FolderCalendar.Misaligned("Folder 'Spring' (9) has no start date"),
            CalendarMapper.folderCalendar(FolderSnapshot(9, "Spring", null), workouts),
        )
        assertEquals(
            FolderCalendar.Misaligned("Folder 'Spring' (9) starts on TUESDAY, 2027-03-02, not a Monday"),
            CalendarMapper.folderCalendar(FolderSnapshot(9, "Spring", LocalDate(2027, 3, 2)), workouts),
        )
    }
}
