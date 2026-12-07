package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class DateFormatParityTest {
    @Test
    fun `portable formatting matches existing desktop formatting`() {
        for (year in listOf(-9999, -1, 0, 1, 999, 2024, 2026, 9999, 10000)) {
            for (month in 1..12) {
                val date = LocalDate.of(year, month, 1)
                assertEquals(formatShortDate(date), formatShortDate(date.toKotlinLocalDate()))
                assertEquals(formatDisplayDate(date), formatDisplayDate(date.toKotlinLocalDate()))
            }
        }
    }
}
