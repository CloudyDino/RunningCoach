package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviationAcknowledgementTest {
    private val date = LocalDate(2026, 12, 1)
    private val monday = LocalDate(2026, 11, 30)
    private val intent = PlanIntent(taperWeeks = 2)

    private fun acknowledged(
        deviation: AcceptedDeviation,
        rule: Rule,
        workoutId: Long?,
        day: LocalDate? = date,
        plan: PlanIntent? = intent,
    ): Boolean = acknowledgesDeviation(listOf(deviation), rule, workoutId, day, plan)

    @Test
    fun `weekly checks acknowledge the whole stored week only`() {
        val accepted = AcceptedDeviation(1, date, checkNotNull(Rule.R1.checkName), monday, "reason")
        assertTrue(acknowledged(accepted, Rule.R1, 2))
        assertFalse(acknowledged(accepted, Rule.R1, 2, LocalDate(2026, 12, 7)))
        assertFalse(acknowledged(accepted, Rule.R1, 2, null))
    }

    @Test
    fun `workout checks require matching targets and rule labels`() {
        val accepted = AcceptedDeviation(1, date, "Race taper", monday, "reason", mapOf(2L to date))
        assertTrue(acknowledged(accepted, Rule.R4, 2))
        assertFalse(acknowledged(accepted, Rule.R4, 1))
        assertFalse(acknowledged(accepted, Rule.R3, 2))
        assertFalse(acknowledged(accepted, Rule.R4, null))
    }

    @Test
    fun `plan-wide peak checks match the current taper and week`() {
        val accepted = AcceptedDeviation(1, date, checkNotNull(Rule.R5.checkName(intent)), monday, "reason")
        assertTrue(acknowledged(accepted, Rule.R5, null))
        assertFalse(acknowledged(accepted, Rule.R5, null, plan = PlanIntent(taperWeeks = 1)))
        assertFalse(acknowledged(accepted, Rule.R5, null, plan = null))
        assertFalse(acknowledged(accepted.copy(targets = mapOf(2L to date)), Rule.R5, null))
    }
}
