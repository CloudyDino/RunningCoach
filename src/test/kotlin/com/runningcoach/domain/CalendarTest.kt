package com.runningcoach.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CalendarTest {
    private val monday = LocalDate.of(2027, 3, 1)
    private val workouts = listOf(PlanWorkout(1, 9, 0, "Easy 3.0 mi", null, null), PlanWorkout(2, 9, 10, "Long Run 8.0 mi", null, null))

    private fun event(
        id: Long,
        date: LocalDate,
        category: String = CalendarEvent.WORKOUT,
    ) = CalendarEvent(id, category, date, "Easy 3.0 mi", 9, id)

    private fun activity(
        id: String,
        pairedEventId: Long?,
    ) = RunActivity(id, monday.atTime(7, 0), "Run", 5000.0, 1500, 1500, race = false, pairedEventId = pairedEventId)

    @Test
    fun `a workout is dated at the folder start plus its day, day 0 on the start (AC 5)`() {
        val calendar = CalendarMapper.folderCalendar(FolderSnapshot(9, "Spring", monday), workouts)

        assertEquals(FolderCalendar.Aligned(listOf(workouts[0] to monday, workouts[1] to monday.plusDays(10))), calendar)
    }

    @Test
    fun `a non-Monday or absent start yields an alignment error and no dates (AC 6)`() {
        for (start in listOf(monday.plusDays(1), null)) {
            val calendar = CalendarMapper.folderCalendar(FolderSnapshot(9, "Spring", start), workouts)

            val misaligned = assertIs<FolderCalendar.Misaligned>(calendar)
            assertTrue("Spring" in misaligned.error, misaligned.error)
        }
    }

    @Test
    fun `an activity paired with an event marks it COMPLETED with that activity id (AC 7)`() {
        val today = monday.plusDays(2)

        val statuses = CalendarMapper.eventStatuses(listOf(event(5, monday)), listOf(activity("i1", null), activity("i2", 5)), today)

        assertEquals(listOf(EventStatus(event(5, monday), EventState.COMPLETED, "i2")), statuses)
    }

    @Test
    fun `an unpaired past WORKOUT is MISSED and one dated today is not (AC 8)`() {
        val today = monday.plusDays(2)
        val events = listOf(event(1, monday), event(2, today), event(3, monday, category = "NOTE"))

        val states = CalendarMapper.eventStatuses(events, emptyList(), today).map { it.state }

        assertEquals(listOf(EventState.MISSED, EventState.PLANNED, EventState.PLANNED), states)
    }
}
