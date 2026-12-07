package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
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
    ) = CalendarEvent(id, category, date.toKotlinLocalDate(), "Easy 3.0 mi", 9, id)

    private fun activity(
        id: String,
        pairedEventId: Long?,
    ) = RunActivity(id, monday.atTime(7, 0).toKotlinLocalDateTime(), "Run", 5000.0, 1500, 1500, race = false, pairedEventId = pairedEventId)

    @Test
    fun `dates group into maximal stretches of consecutive days, earliest first, whatever their order`() {
        val day = { offset: Long -> monday.plusDays(offset) }
        val dates = listOf(5L, 0L, 1L, 4L, 2L, 9L).map(day)

        assertEquals(listOf(DateStretch(day(0), day(2)), DateStretch(day(4), day(5)), DateStretch(day(9), day(9))), stretchesOf(dates))
        assertEquals(emptyList(), stretchesOf(emptyList<LocalDate>()))
    }

    @Test
    fun `a date's week index counts Monday-to-Sunday weeks from the folder Monday, negative before it`() {
        assertEquals(listOf(-1, 0, 0, 1), listOf(-1L, 0L, 6L, 7L).map { weekIndexFrom(monday, monday.plusDays(it)) })
    }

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

        val statuses = eventStatuses(listOf(event(5, monday)), listOf(activity("i1", null), activity("i2", 5)), today.toKotlinLocalDate())

        assertEquals(listOf(EventStatus(event(5, monday), EventState.COMPLETED, "i2")), statuses)
    }

    @Test
    fun `an unpaired past WORKOUT is MISSED and one dated today is not (AC 8)`() {
        val today = monday.plusDays(2)
        val events = listOf(event(1, monday), event(2, today), event(3, monday, category = "NOTE"))

        val states = eventStatuses(events, emptyList(), today.toKotlinLocalDate()).map { it.state }

        assertEquals(listOf(EventState.MISSED, EventState.PLANNED, EventState.PLANNED), states)
    }

    private fun span(
        id: Long,
        category: String,
        first: LocalDate,
        last: LocalDate,
    ) = CalendarEvent(
        id,
        category,
        first.toKotlinLocalDate(),
        "Away",
        null,
        null,
        lastDate = last.toKotlinLocalDate(),
        description = "note $id",
    )

    @Test
    fun `spans give one HOLIDAY span per HOLIDAY event, and holidays are no illness (AC 37)`() {
        val events =
            listOf(
                span(1, SpanKind.HOLIDAY.name, monday, monday.plusDays(4)),
                span(2, SpanKind.SICK.name, monday.plusDays(7), monday.plusDays(9)),
                span(3, SpanKind.HOLIDAY.name, monday.plusDays(20), monday.plusDays(20)),
                span(4, SpanKind.INJURED.name, monday.plusDays(30), monday.plusDays(40)),
                event(5, monday),
            )

        val holidays = EventSpans.spans(events).filter { it.kind == SpanKind.HOLIDAY }
        val illness = EventSpans.spans(events).filter { it.kind.illness }

        assertEquals(
            listOf(
                CalendarSpan(1, SpanKind.HOLIDAY, monday, monday.plusDays(4), "Away", "note 1"),
                CalendarSpan(3, SpanKind.HOLIDAY, monday.plusDays(20), monday.plusDays(20), "Away", "note 3"),
            ),
            holidays,
        )
        assertEquals(listOf(SpanKind.SICK to 2L, SpanKind.INJURED to 4L), illness.map { it.kind to it.eventId })
    }

    @Test
    fun `overlapping keeps a span that started 200 days before the window and still covers it, and drops one that ended before (AC 148)`() {
        val windowEnd = monday.plusDays(34)
        val ongoing = span(1, SpanKind.INJURED.name, monday.minusDays(200), monday)
        val ended = span(2, SpanKind.SICK.name, monday.minusDays(200), monday.minusDays(1))
        val inside = event(3, monday.plusDays(3))
        val after = event(4, windowEnd.plusDays(1))
        val onLast = event(5, windowEnd)

        assertEquals(
            listOf(ongoing, inside, onLast),
            CalendarEventRanges.overlapping(
                listOf(ongoing, ended, inside, after, onLast),
                monday.toKotlinLocalDate(),
                windowEnd.toKotlinLocalDate(),
            ),
        )
    }

    @Test
    fun `covering lists the spans on a day INJURED first, then SICK, then HOLIDAY, each latest start first`() {
        val day = monday.plusDays(3)
        val sick = CalendarSpan(1, SpanKind.SICK, monday.minusDays(9), day, "Flu", null)
        val holiday = CalendarSpan(2, SpanKind.HOLIDAY, monday, monday.plusDays(6), "Lisbon", null)
        val oldInjury = CalendarSpan(3, SpanKind.INJURED, monday.minusDays(5), day.plusDays(2), "Knee", null)
        val newInjury = CalendarSpan(4, SpanKind.INJURED, monday.plusDays(1), day, "Calf", null)
        val ended = CalendarSpan(5, SpanKind.INJURED, monday, day.minusDays(1), "Shin", null)
        val spans = listOf(sick, holiday, oldInjury, newInjury, ended)

        assertEquals(listOf(4L, 3L, 1L, 2L), EventSpans.covering(spans, day.toKotlinLocalDate()).map { it.eventId })
        // The last covered day counts, the day after it does not.
        assertEquals(listOf(2L), EventSpans.covering(spans, day.plusDays(3).toKotlinLocalDate()).map { it.eventId })
    }

    @Test
    fun `a span's days are its covered days clipped to the dates asked for`() {
        val span = CalendarSpan(1, SpanKind.SICK, monday, monday.plusDays(4), "Flu", null)

        assertEquals(
            listOf(monday.plusDays(3), monday.plusDays(4)).map {
                it.toKotlinLocalDate()
            },
            span.days(monday.plusDays(3).toKotlinLocalDate(), monday.plusDays(9).toKotlinLocalDate()),
        )
        assertEquals(
            listOf(monday, monday.plusDays(1)).map {
                it.toKotlinLocalDate()
            },
            span.days(monday.minusDays(9).toKotlinLocalDate(), monday.plusDays(1).toKotlinLocalDate()),
        )
        assertEquals(emptyList(), span.days(monday.plusDays(5).toKotlinLocalDate(), monday.plusDays(9).toKotlinLocalDate()))
        assertTrue(
            span.covers(monday.toKotlinLocalDate()) &&
                span.covers(monday.plusDays(4).toKotlinLocalDate()) &&
                !span.covers(monday.plusDays(5).toKotlinLocalDate()),
        )
    }
}
