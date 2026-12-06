package com.runningcoach.data

import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlin.test.assertEquals

class StoredDateCompatibilityTest {
    @Test
    fun `shared date validation preserves desktop parsing`() {
        val dates =
            listOf(
                "2024-02-29",
                "2023-02-29",
                "2000-02-29",
                "1900-02-29",
                "2026-01-01",
                "2026-1-01",
                "0000-01-01",
                "-0001-12-31",
                "+10000-01-01",
                "10000-01-01",
                "2026-01-01T00:00",
                "",
            )
        dates.forEach { date ->
            val javaValid =
                try {
                    LocalDate.parse(date)
                    true
                } catch (e: DateTimeParseException) {
                    false
                }
            assertEquals(javaValid, isValidStoredDate(date), date)
        }
    }
}
