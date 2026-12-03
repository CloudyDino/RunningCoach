package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FormatTest {
    private val firstOfDecember = LocalDate.of(2026, 12, 1)

    @Test
    fun `race times parse as m_ss or h_mm_ss into whole seconds (§0d AC 83)`() {
        assertEquals(3120, parseRaceTime("52:00"))
        assertEquals(3750, parseRaceTime("1:02:30"))
        assertEquals(3750, parseRaceTime(" 1:02:30 "))
        assertEquals(59, parseRaceTime("0:59"))
        assertEquals(36_000, parseRaceTime("10:00:00"))
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = ["", "52", "52 min", "0:00", "0:00:00", "52:60", "1:60:00", "-1:00", "1:-1", "1:2:3:4", "1.5:00", "a:bc"])
    fun `text that is no positive m_ss or h_mm_ss time does not parse (§0d AC 83)`(text: String) {
        assertNull(parseRaceTime(text))
        assertNull(parseGoalTime(text))
    }

    @Test
    fun `a time too large for an Int does not parse, and a goal is at most a day`() {
        assertNull(parseRaceTime("600000:00:00"))
        assertEquals(MAX_GOAL_TIME_SEC, parseGoalTime("24:00:00"))
        assertNull(parseGoalTime("24:00:01"))
        assertNull(parseGoalTime("6000:00:00"))
        assertEquals(24 * 3600 + 1, parseRaceTime("24:00:01"))
    }

    @Test
    fun `parsing undoes formatDuration`() {
        for (seconds in listOf(59, 3120, 3599, 3600, 5260, MAX_GOAL_TIME_SEC)) {
            assertEquals(seconds, parseRaceTime(formatDuration(seconds.toLong())), formatDuration(seconds.toLong()))
        }
    }

    @Test
    fun `§0f AC 99 durations from an hour show as h_mm_ss and shorter ones as m_ss`() {
        assertEquals("1:27:40", formatDuration(5260))
        assertEquals("59:59", formatDuration(3599))
        assertEquals("1:00:00", formatDuration(3600))
        assertEquals("0:59", formatDuration(59))
        assertEquals("10:05:09", formatDuration(36_309))
    }

    @Test
    fun `§0e AC 95 dates show as weekday, day, short month and year`() {
        assertEquals("Tue 1 Dec 2026", formatDisplayDate(firstOfDecember))
        assertEquals("Mon 23 Nov 2026", formatDisplayDate(LocalDate.of(2026, 11, 23)))
        assertEquals("Mon 14 Sep 2026", formatDisplayDate(LocalDate.of(2026, 9, 14)))
    }

    @Test
    fun `every shown date names the month the same way, Sep, so a date copied from any screen types back in`() {
        val september = LocalDate.of(2026, 9, 14)
        assertEquals("14 Sep 2026", september.format(DAY_MONTH_YEAR))
        assertEquals(september, parseDisplayDate(september.format(DAY_MONTH_YEAR)))
        assertEquals(september, parseDisplayDate(formatDisplayDate(september)))
    }

    @Test
    fun `§0e AC 94 a typed ISO date or the shown form, with any weekday, is read as that date`() {
        assertEquals(firstOfDecember, parseDisplayDate("2026-12-01"))
        assertEquals(firstOfDecember, parseDisplayDate(" 2026-12-01 "))
        assertEquals(firstOfDecember, parseDisplayDate(formatDisplayDate(firstOfDecember)))
        assertEquals(firstOfDecember, parseDisplayDate("Mon 1 Dec 2026"))
        assertEquals(firstOfDecember, parseDisplayDate("1 dec 2026"))
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(
        strings = ["", "   ", "2026-13-01", "2026-02-30", "2026-12-1", "12/01/2026", "next Tuesday", "Tue 1 Dec", "Tue 32 Dec 2026"],
    )
    fun `§0e AC 94 text that is no date reads as none`(text: String) {
        assertNull(parseDisplayDate(text))
    }
}
