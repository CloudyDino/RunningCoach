package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class RevisionNamesTest {
    @Test
    fun `names use English short dates and avoid existing names`() {
        val date = LocalDate(2026, 12, 31)
        val base = "Spring (revised Thu 31 Dec)"
        assertEquals(base, RevisionNames.name("Spring", "revised", date, emptySet()))
        assertEquals("$base 3", RevisionNames.name("Spring", "revised", date, setOf(base, "$base 2")))
        assertEquals("Spring (realigned Sat 29 Feb)", RevisionNames.name("Spring", "realigned", LocalDate(2020, 2, 29), emptySet()))
    }
}
