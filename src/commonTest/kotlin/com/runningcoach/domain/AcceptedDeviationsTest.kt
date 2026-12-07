package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class AcceptedDeviationsTest {
    @Test
    fun `a deviation lapses when any involved workout moves or disappears and revives when restored`() {
        val first = LocalDate(2027, 3, 1)
        val other = LocalDate(2027, 3, 4)
        val accepted = AcceptedDeviation(1, first, "label", null, "reason", mapOf(2L to other))
        val matching = mapOf(1L to first, 2L to other)
        assertEquals(listOf(accepted), AcceptedDeviations.live(listOf(accepted), matching))
        assertEquals(emptyList(), AcceptedDeviations.live(listOf(accepted), matching - 2L))
        assertEquals(emptyList(), AcceptedDeviations.live(listOf(accepted), matching + (2L to first)))
        assertEquals(listOf(accepted), AcceptedDeviations.live(listOf(accepted), matching))
    }
}
