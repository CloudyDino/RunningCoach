package com.runningcoach.ui.components

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** The web picker labels each of its UTC-midnight dates at an instant whose local date is that date, in any zone. */
class PickerLabelTest {
    /** A zone `before` minutes behind UTC until [changeAt], then `after`, as `Date.getTimezoneOffset` reports. */
    private fun zone(
        changeAt: Instant,
        before: Int,
        after: Int,
    ): (Long) -> Int = { millis -> if (millis < changeAt.toEpochMilliseconds()) before else after }

    /** The local date of [millis] in a zone whose offset is [offsetMinutes]. */
    private fun localDate(
        millis: Long,
        offsetMinutes: (Long) -> Int,
    ): LocalDate = LocalDate.fromEpochDays((millis - offsetMinutes(millis) * 60_000L).floorDiv(86_400_000L))

    private fun assertLabelled(
        zone: (Long) -> Int,
        dates: List<LocalDate>,
    ) = dates.forEach { date ->
        val utcMidnight = date.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
        assertEquals(date, localDate(localNoonOf(utcMidnight, zone), zone), "$date")
    }

    private fun around(day: LocalDate) = (-2..2).map { LocalDate.fromEpochDays(day.toEpochDays() + it) }

    @Test
    fun `a spring-forward at local midnight east of UTC labels its day as itself (Beirut, Cairo)`() {
        // 00:00 local, +02:00 → +03:00, on Sunday 29 March 2026: 22:00Z on the Saturday.
        val change = LocalDateTime(2026, 3, 29, 0, 0).toInstant(UtcOffset(hours = 2))
        assertLabelled(zone(change, before = -120, after = -180), around(LocalDate(2026, 3, 29)))
    }

    @Test
    fun `a fall-back at local midnight west of UTC labels its day as itself (Santiago)`() {
        // 24:00 local, −03:00 → −04:00, ending Saturday 4 April 2026: 03:00Z on the Sunday.
        val change = LocalDateTime(2026, 4, 5, 0, 0).toInstant(UtcOffset(hours = -3))
        assertLabelled(zone(change, before = 180, after = 240), around(LocalDate(2026, 4, 5)))
    }

    @Test
    fun `the zones furthest east and west of UTC label each day as itself`() {
        val never = Instant.DISTANT_FUTURE
        val days = around(LocalDate(2026, 12, 1)) + LocalDate(2024, 2, 29) + LocalDate(2026, 1, 1)
        listOf(-840, 660, 0, 360).forEach { assertLabelled(zone(never, it, it), days) }
    }
}
