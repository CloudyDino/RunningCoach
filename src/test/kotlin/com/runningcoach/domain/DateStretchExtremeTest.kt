package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals

class DateStretchExtremeTest {
    @Test
    fun `days retains desktop narrowing behavior across the java date range`() {
        val dates =
            listOf(
                LocalDate.MIN,
                LocalDate.of(-10_000_000, 3, 1),
                LocalDate.of(-1, 2, 28),
                LocalDate.of(0, 2, 29),
                LocalDate.of(2000, 3, 1),
                LocalDate.of(10_000_000, 3, 1),
                LocalDate.MAX,
            )
        for (first in dates) {
            for (last in dates) {
                assertEquals(
                    ChronoUnit.DAYS.between(first, last).toInt() + 1,
                    DateStretch(first.toKotlinLocalDate(), last.toKotlinLocalDate()).days,
                    "$first through $last",
                )
                assertEquals(ChronoUnit.DAYS.between(first, last).toInt(), daysBetween(first.toKotlinLocalDate(), last.toKotlinLocalDate()))
                assertEquals(
                    Math.floorDiv(ChronoUnit.DAYS.between(first, last), 7).toInt(),
                    weekIndexFrom(first.toKotlinLocalDate(), last.toKotlinLocalDate()),
                )
            }
        }
    }
}
