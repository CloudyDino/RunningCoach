package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class MoveViolationLineTest {
    @Test
    fun `summarises distinct finding clauses with the week`() {
        assertEquals(
            "In the week of Mon 30 Nov 2026: too long; Too fast",
            moveViolationLine(
                LocalDate(2026, 11, 30),
                listOf("Too long: explanation", "Too long: another", "Too fast: explanation", "Third"),
            ),
        )
    }

    @Test
    fun `preserves a named week and handles no findings`() {
        assertEquals("Week of 30 Nov plans too much", moveViolationLine(null, listOf("Week of 30 Nov plans too much: details")))
        assertEquals("Across the plan's weeks", moveViolationLine(null, emptyList()))
    }
}
