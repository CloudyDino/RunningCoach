package com.runningcoach.ui

import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.ui.components.parseDateInput
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DateFieldTest {
    private val firstOfDecember = LocalDate.of(2026, 12, 1)

    @Test
    fun `§0e AC 95 dates show as weekday, day, short month and year`() {
        assertEquals("Tue 1 Dec 2026", formatDisplayDate(firstOfDecember))
        assertEquals("Mon 23 Nov 2026", formatDisplayDate(LocalDate.of(2026, 11, 23)))
        assertEquals("Mon 14 Sep 2026", formatDisplayDate(LocalDate.of(2026, 9, 14)))
    }

    @Test
    fun `§0e AC 94 a typed ISO date or the shown form, with any weekday, is read as that date`() {
        assertEquals(firstOfDecember, parseDateInput("2026-12-01"))
        assertEquals(firstOfDecember, parseDateInput(" 2026-12-01 "))
        assertEquals(firstOfDecember, parseDateInput(formatDisplayDate(firstOfDecember)))
        assertEquals(firstOfDecember, parseDateInput("Mon 1 Dec 2026"))
        assertEquals(firstOfDecember, parseDateInput("1 dec 2026"))
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(
        strings = ["", "   ", "2026-13-01", "2026-02-30", "2026-12-1", "12/01/2026", "next Tuesday", "Tue 1 Dec", "Tue 32 Dec 2026"],
    )
    fun `§0e AC 94 text that is no date reads as none`(text: String) {
        assertNull(parseDateInput(text))
    }
}
