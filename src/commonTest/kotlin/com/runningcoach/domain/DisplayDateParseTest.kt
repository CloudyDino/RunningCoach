package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pinned results the desktop java.time parser gives, checked on every target (DisplayDateParseParityTest compares them). */
class DisplayDateParseTest {
    @Test
    fun `typed dates read as the desktop reads them`() {
        mapOf(
            "2026-12-01" to LocalDate(2026, 12, 1),
            " 2024-02-29 " to LocalDate(2024, 2, 29),
            "-0001-06-15" to LocalDate(-1, 6, 15),
            "+12026-12-01" to LocalDate(12026, 12, 1),
            "+999999999-12-31" to LocalDate(999_999_999, 12, 31),
            "Tue 1 Dec 2026" to LocalDate(2026, 12, 1),
            "tue  1 dEC\t2026" to LocalDate(2026, 12, 1),
            "Xyz 01 Dec 2026" to LocalDate(2026, 12, 1),
            "Tuesday 1 Dec 2026" to LocalDate(2026, 12, 1),
            "31 Feb 2026" to LocalDate(2026, 2, 28),
            "31 Feb 2024" to LocalDate(2024, 2, 29),
            "31 Apr 2026" to LocalDate(2026, 4, 30),
            "1 ſep 2026" to LocalDate(2026, 9, 1),
            "1 Jan +999999999" to LocalDate(999_999_999, 1, 1),
        ).forEach { (text, date) -> assertEquals(date, parseDisplayDateText(text), text) }
    }

    @Test
    fun `texts the desktop refuses are refused`() {
        listOf(
            "",
            "garbage",
            "2026-02-29",
            "2026-02-31",
            "2026-1-01",
            "+2026-12-01",
            "12026-12-01",
            "0000-00-00",
            "-0000-01-01",
            "+1000000000-01-01",
            "32 Jan 2026",
            "0 Jan 2026",
            "+1 Jan 2026",
            "1 Jan 0000",
            "1 Jan 26",
            "1 Jan -2026",
            "1 Jan +2026",
            "1 Jan 12026",
            "1 Jan +1000000000",
            "1 Sept 2026",
            "Tue Wed 1 Dec 2026",
            "Tue\u00A01 Dec 2026",
            "1\u00A0Dec 2026",
            "1 Dec 2026 extra",
            "Tue 1 Dec2026",
        ).forEach { assertEquals(null, parseDisplayDateText(it), it) }
    }
}
