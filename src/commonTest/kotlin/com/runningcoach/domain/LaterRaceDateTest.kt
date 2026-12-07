package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LaterRaceDateTest {
    @Test
    fun `uses latest overlapping return and preserves the race weekday`() {
        val windows =
            listOf(
                ReturnWindow(DateStretch(LocalDate(2027, 3, 10), LocalDate(2027, 3, 16))),
                ReturnWindow(DateStretch(LocalDate(2027, 3, 24), LocalDate(2027, 3, 30))),
            )
        assertEquals(
            LocalDate(2027, 5, 2),
            laterRaceDate(LocalDate(2027, 4, 11), LocalDate(2027, 3, 22), windows),
        )
        assertEquals(
            "Your return from time away runs into the peak and taper; consider a later race, on or after Sun 2 May 2027.",
            LaterRaceNote.forRace(LocalDate(2027, 4, 11), 2, windows)?.message(),
        )
    }

    @Test
    fun `ignores returns outside peak through race week`() {
        val windows =
            listOf(
                ReturnWindow(DateStretch(LocalDate(2027, 3, 1), LocalDate(2027, 3, 3))),
                ReturnWindow(DateStretch(LocalDate(2027, 4, 12), LocalDate(2027, 4, 14))),
            )
        assertNull(laterRaceDate(LocalDate(2027, 4, 11), LocalDate(2027, 3, 22), windows))
    }
}
