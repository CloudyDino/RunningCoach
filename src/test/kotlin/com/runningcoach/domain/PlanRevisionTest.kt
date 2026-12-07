package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

/** [PlanRevision.rebaseLevels] by calendar week (SPEC AC 219), its lead-in level included (AC 220, 221). */
class PlanRevisionTest {
    // The replaced plan's full week 1 starts on this Monday.
    private val week1 = LocalDate.of(2027, 3, 8)
    private val replaced = WeekLevels(10.0, listOf(11.0, 12.0, 13.0))

    private fun rebased(
        offset: Long,
        weeks: Int,
        leadIn: Boolean = false,
        levels: WeekLevels = replaced,
    ) = PlanRevision.rebaseLevels(levels, week1.toKotlinLocalDate(), week1.plusWeeks(offset).toKotlinLocalDate(), weeks, leadIn)

    @Test
    fun `each revised week takes the replaced level of its calendar week, before week 1 its level before, past the last its last`() {
        // A revised week 1 before the replaced one: the weeks before it take the replaced level before week 1.
        assertEquals(WeekLevels(10.0, listOf(10.0, 11.0, 12.0, 13.0)), rebased(-1, 4))
        assertEquals(WeekLevels(10.0, listOf(11.0, 12.0, 13.0, 13.0)), rebased(0, 4))
        assertEquals(WeekLevels(12.0, listOf(13.0, 13.0)), rebased(2, 2))
        assertEquals(WeekLevels(13.0, emptyList()), rebased(3, 0))
        // A replaced plan with no full weeks holds every week to its level before week 1.
        assertEquals(WeekLevels(10.0, listOf(10.0, 10.0)), rebased(1, 2, levels = WeekLevels(10.0, emptyList())))
    }

    @Test
    fun `a lead-in is held whole to its calendar week's level, rising from the week before's`() {
        assertEquals(WeekLevels(12.0, listOf(13.0, 13.0), leadIn = 12.0, beforeLeadIn = 11.0), rebased(2, 2, leadIn = true))
        assertEquals(WeekLevels(11.0, listOf(12.0), leadIn = 11.0, beforeLeadIn = 10.0), rebased(1, 1, leadIn = true))
        // The lead-in on the replaced plan's own lead-in week, or before it: the replaced level before week 1.
        assertEquals(WeekLevels(10.0, listOf(11.0), leadIn = 10.0, beforeLeadIn = 10.0), rebased(0, 1, leadIn = true))
    }
}
