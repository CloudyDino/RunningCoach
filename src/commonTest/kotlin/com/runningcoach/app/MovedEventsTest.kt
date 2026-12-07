package com.runningcoach.app

import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.CalendarEvent
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class MovedEventsTest {
    @Test
    fun `only own athlete events without an authoritative plan link use moved records`() {
        val record =
            PlanRecord(
                folderId = 10,
                ownerId = "owner",
                athleteId = "athlete",
                method = "synthetic",
                movedEvents =
                    mapOf(
                        1L to MovedEventRecord(101, "athlete"),
                        2L to MovedEventRecord(102, "athlete"),
                        3L to MovedEventRecord(103, "athlete"),
                        4L to MovedEventRecord(104, "athlete"),
                        5L to MovedEventRecord(105, "other"),
                        6L to MovedEventRecord(106, "athlete"),
                    ),
            )

        fun event(
            id: Long,
            folder: Long?,
            workout: Long?,
        ) = CalendarEvent(id, CalendarEvent.WORKOUT, LocalDate(2026, 1, 1), "Run", folder, workout)
        val events =
            listOf(
                event(1, null, null),
                event(2, 10, null),
                event(3, 10, 999),
                event(4, 20, null),
                event(5, null, null),
            )

        assertEquals(mapOf(1L to 101L, 2L to 102L), MovedEvents.of(record, 10, "owner", "athlete", events))
        assertEquals(emptyMap(), MovedEvents.of(record, 11, "owner", "athlete", events))
        assertEquals(emptyMap(), MovedEvents.of(record, 10, "other", "athlete", events))
        assertEquals(emptyMap(), MovedEvents.of(null, 10, "owner", "athlete", events))
    }
}
