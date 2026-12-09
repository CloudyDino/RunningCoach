package com.runningcoach.ui

import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/** The phone agenda's grouping of the month grid (PLAN phase 4): weeks, days, span rows, rest days and today. */
class CalendarAgendaTest {
    private fun dec(day: Int) = LocalDate(2026, 12, day)

    private fun run(date: LocalDate) = DayEntry(date, "Easy 8 km", EntryState.PLANNED, null, false, 8000.0, null, null, null, null)

    private val injury = CalendarSpan(1, SpanKind.INJURED, dec(12), dec(15), "Calf", null, Availability.LIMITED)

    /** Two weeks from Mon 7 Dec, today Wed 9, a run on Tue 8 and an injury Sat 12 through Tue 15; the second plans nothing. */
    private val weeks =
        listOf(dec(7), dec(14)).map { monday ->
            val days =
                (0..6).map { i ->
                    val date = monday.plusDays(i)
                    CalendarDay(
                        date,
                        inMonth = true,
                        isToday = date == dec(9),
                        entries = listOfNotNull(run(date).takeIf { date == dec(8) }),
                        spans = listOfNotNull(SpanEntry(injury, date).takeIf { date in injury.first..injury.last }),
                    )
                }
            CalendarWeek(monday, days, 8000.0, 0.0, if (monday == dec(7)) 1 else 0, 0, 0)
        }

    private fun AgendaWeek.labels() =
        rows.map { row ->
            when (row) {
                is AgendaRow.Span -> "span ${row.entry.date.day}"
                is AgendaRow.Day ->
                    listOfNotNull(
                        "${row.day.date.day}",
                        "rest".takeIf { row.rest },
                        "empty".takeIf { row.empty && !row.rest },
                        "today".takeIf { row.day.isToday },
                    ).joinToString(" ")
            }
        }

    @Test
    fun `each week lists its days in order, a span's row before its first day and again where it carries into a week`() {
        val agenda = agendaWeeks(weeks)

        assertEquals(listOf(dec(7) to dec(13), dec(14) to dec(20)), agenda.map { it.first to it.last })
        assertEquals(listOf("7 rest", "8", "9 rest today", "10 rest", "11 rest", "span 12", "12 rest", "13 rest"), agenda[0].labels())
        // A week that plans nothing has no rest days, only empty ones.
        assertEquals(
            listOf("span 14", "14 empty", "15 empty", "16 empty", "17 empty", "18 empty", "19 empty", "20 empty"),
            agenda[1].labels(),
        )
        assertEquals(listOf(true, false), agenda.map { it.today })
        assertEquals(weeks, agenda.map { it.week })
    }

    @Test
    fun `a range reads as one day, days of one month, or days across two months`() {
        assertEquals("12 Dec", agendaRange(dec(12), dec(12)))
        assertEquals("12–15 Dec", agendaRange(dec(12), dec(15)))
        assertEquals("30 Nov – 2 Dec", agendaRange(LocalDate(2026, 11, 30), dec(2)))
        assertEquals("12–15 Dec · 4 days", rangeBarLabel(dec(12)..dec(15)))
        assertEquals("12 Dec · 1 day", rangeBarLabel(dec(12)..dec(12)))
    }
}
