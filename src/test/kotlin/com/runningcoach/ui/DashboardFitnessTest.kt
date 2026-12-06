package com.runningcoach.ui

import com.runningcoach.domain.MISSING
import com.runningcoach.domain.WellnessRecord
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardFitnessTest {
    private val today = LocalDate.of(2027, 3, 3)

    private fun day(
        offset: Long,
        vararg values: Pair<String, Double>,
    ) = WellnessRecord(today.plusDays(offset), mapOf(*values))

    @Test
    fun `days up to today are the past and later ones intervals icu's projection, oldest first, form being fitness less fatigue`() {
        val view =
            fitnessView(
                listOf(
                    day(2, "ctl" to 44.0, "atl" to 40.0),
                    day(0, "ctl" to 45.4, "atl" to 52.6, "rampRate" to 3.25, "hrv" to 60.0),
                    day(-1, "ctl" to 45.0, "atl" to 50.0, "rampRate" to 3.1),
                    day(1, "ctl" to 44.8, "atl" to 47.0),
                ),
                today,
            )

        assertEquals(listOf(today.minusDays(1), today), view.past.map { it.date })
        assertEquals(listOf(today.plusDays(1), today.plusDays(2)), view.projected.map { it.date })
        val current = view.current!!
        assertEquals(today, current.date)
        assertEquals(45.4 - 52.6, current.form, 1e-9)
        assertEquals(3.25, current.rampRate)
        assertEquals(4.0, view.projected.last().form, 1e-9)
        assertEquals("Fri 5 Mar, projected: Fitness 44 · Fatigue 40 · Form 4", projectedText(view))
    }

    @Test
    fun `a day without fitness or fatigue is left out, so future records without them end the chart at today`() {
        val view =
            fitnessView(
                listOf(
                    day(-2, "ctl" to 40.0, "atl" to 42.0),
                    day(-1, "ctl" to 41.0),
                    day(0, "ctl" to 42.0, "atl" to 45.0),
                    day(1, "atl" to 44.0),
                    day(2, "weight" to 70.0),
                ),
                today,
            )

        assertEquals(listOf(today.minusDays(2), today), view.days.map { it.date })
        assertTrue(view.projected.isEmpty())
        assertNull(projectedText(view))
        assertNull(view.current!!.rampRate)
        assertEquals(MISSING, rampRateFigure(view.current!!.rampRate))
    }

    @Test
    fun `the card keeps six weeks before the athlete's today through two weeks after it, both ends included`() {
        val window = fitnessWindow(today)
        assertEquals(LocalDate.of(2027, 1, 20), window.start)
        assertEquals(LocalDate.of(2027, 3, 17), window.endInclusive)

        val view = fitnessView(listOf(-43L, -42L, 0L, 14L, 15L).map { day(it, "ctl" to 40.0, "atl" to 40.0) }, today)

        assertEquals(listOf(window.start, today, window.endInclusive), view.days.map { it.date })
    }

    @Test
    fun `figures round as intervals icu writes them, whole numbers and the ramp rate to one decimal`() {
        assertEquals("45", fitnessFigure(45.4))
        assertEquals("46", fitnessFigure(45.5))
        assertEquals("-7", fitnessFigure(-7.2))
        assertEquals("3.3", rampRateFigure(3.25))
        assertEquals("-1.4", rampRateFigure(-1.44))
    }

    @Test
    fun `form falls in intervals icu's zones, each holding its floor`() {
        assertEquals(
            listOf(FormZone.TRANSITION, FormZone.FRESH, FormZone.FRESH, FormZone.GREY, FormZone.GREY, FormZone.OPTIMAL, FormZone.HIGH_RISK),
            listOf(25.0, 24.9, 5.0, 4.9, -10.0, -30.0, -30.1).map(FormZone::of),
        )
    }

    @Test
    fun `with no day to show the card says it is reading, that the read failed, or that intervals icu holds none`() {
        assertEquals("Reading fitness…", fitnessEmptyText(DashboardState(loading = true)))
        assertEquals("Fitness could not be read from intervals.icu.", fitnessEmptyText(DashboardState(error = "HTTP 500")))
        val none = DashboardState(today = today, fitness = fitnessView(emptyList(), today))
        assertNull(none.fitness!!.current)
        assertEquals("No fitness on record in intervals.icu for these weeks.", fitnessEmptyText(none))
        // Only projected days: nothing on record up to today.
        val ahead = fitnessView(listOf(day(1, "ctl" to 40.0, "atl" to 38.0)), today)
        assertNull(ahead.current)
    }
}
