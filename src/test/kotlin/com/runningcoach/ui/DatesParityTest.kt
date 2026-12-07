package com.runningcoach.ui

import kotlinx.datetime.format
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinYearMonth
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every [Dates] pattern writes a date as the desktop's java.time pattern it replaced did, years of era included. */
class DatesParityTest {
    private fun java(pattern: String) = DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH)

    @Test
    fun `the shared date patterns match the desktop's java patterns in every era`() {
        for (year in listOf(-10000, -1, 0, 1, 999, 2026, 9999, 10000, 123456)) {
            for (date in listOf(LocalDate.of(year, 1, 1), LocalDate.of(year, 6, 15), LocalDate.of(year, 12, 31))) {
                val k = date.toKotlinLocalDate()
                assertEquals(date.format(java("d MMM")), k.format(Dates.dayMonth), "$date")
                assertEquals(date.format(java("d MMM yyyy")), k.format(Dates.dayMonthYear), "$date")
                assertEquals(date.format(java("EEE d")), k.format(Dates.weekdayDay), "$date")
                assertEquals(date.format(java("EEE d MMM")), k.format(Dates.weekdayDayMonth), "$date")
                assertEquals(date.format(java("EEE d MMM yyyy")), k.format(Dates.weekdayDayMonthYear), "$date")
                assertEquals(date.format(java("MMM yyyy")), k.format(Dates.shortMonthYear), "$date")
                val month = YearMonth.from(date)
                assertEquals(month.format(java("MMMM yyyy")), month.toKotlinYearMonth().format(Dates.monthYear), "$month")
            }
        }
    }
}
