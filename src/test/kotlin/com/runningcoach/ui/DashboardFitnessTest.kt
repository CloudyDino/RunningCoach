package com.runningcoach.ui

import com.runningcoach.domain.WellnessRecord
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardFitnessTest {
    private val today = LocalDate(2027, 3, 3)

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
                    day(-1, "ctl" to 45.0, "atl" to 50.0),
                    day(1, "ctl" to 44.8, "atl" to 47.0),
                ),
                today,
            )

        assertEquals(listOf(today.minusDays(1), today), view.past.map { it.date })
        assertEquals(listOf(today.plusDays(1), today.plusDays(2)), view.projected.map { it.date })
        val current = view.current!!
        assertEquals(today, current.date)
        assertEquals(45.4 - 52.6, current.form, 1e-9)
        assertEquals(4.0, view.projected.last().form, 1e-9)
        assertEquals("Fitness 45 · Fatigue 53", fitnessFatigueText(current))
        assertEquals("Fri 5 Mar, projected: Fitness 44 · Fatigue 40 · Form 4", projectedText(view))
        assertEquals(
            "Fitness and fatigue, 2 Mar to 5 Mar. Fitness steady at 45 since 2 Mar. Wed 3 Mar: fitness 45, fatigue 53, form \u22127. " +
                "Fri 5 Mar, projected: Fitness 44 · Fatigue 40 · Form 4",
            fitnessChartText(view),
        )
        assertEquals(
            "Thu 4 Mar, projected: fitness 45, fatigue 47, form \u22122",
            fitnessPointText(view.projected.first(), projected = true),
        )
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
        assertEquals(
            "Fitness and fatigue, 1 Mar to 3 Mar. Fitness up from 40 to 42 since 1 Mar. Wed 3 Mar: fitness 42, fatigue 45, form \u22123",
            fitnessChartText(view),
        )
    }

    @Test
    fun `the card keeps six weeks before the athlete's today through two weeks after it, both ends included`() {
        val window = fitnessWindow(today)
        assertEquals(LocalDate(2027, 1, 20), window.start)
        assertEquals(LocalDate(2027, 3, 17), window.endInclusive)

        val view = fitnessView(listOf(-43L, -42L, 0L, 14L, 15L).map { day(it, "ctl" to 40.0, "atl" to 40.0) }, today)

        assertEquals(listOf(window.start, today, window.endInclusive), view.days.map { it.date })
    }

    @Test
    fun `figures round to whole numbers as intervals icu writes them`() {
        assertEquals("45", fitnessFigure(45.4))
        assertEquals("46", fitnessFigure(45.5))
        assertEquals("-7", fitnessFigure(-7.2))
    }

    @Test
    fun `form falls in intervals icu's zones, each holding its floor`() {
        assertEquals(
            listOf(FormZone.TRANSITION, FormZone.FRESH, FormZone.FRESH, FormZone.GREY, FormZone.GREY, FormZone.OPTIMAL, FormZone.HIGH_RISK),
            listOf(25.0, 24.9, 5.0, 4.9, -10.0, -30.0, -30.1).map(FormZone::of),
        )
    }

    @Test
    fun `a headline form takes a true minus sign`() {
        assertEquals("\u22127", formFigure(-7.2))
        assertEquals("4", formFigure(4.0))
    }

    @Test
    fun `percent form is fitness minus fatigue as a percent of fitness and is unavailable without positive fitness`() {
        val day = FitnessDay(today, fitness = 50.0, fatigue = 44.0)
        val noFitness = FitnessDay(today.plusDays(1), fitness = 0.0, fatigue = 4.0)

        assertEquals(6.0, day.formValue(asPercent = false))
        assertEquals(12.0, day.formValue(asPercent = true))
        assertEquals("12%", formText(day, asPercent = true))
        assertNull(noFitness.formValue(asPercent = true))
        assertEquals("—", formText(noFitness, asPercent = true))
        assertTrue(fitnessPointText(noFitness, projected = false, formAsPercent = true).endsWith("form —"))
    }

    @Test
    fun `low positive Fitness keeps its true percentage label but caps the plotted point`() {
        val day = FitnessDay(today, fitness = 3.0, fatigue = 17.0)
        val raw = assertNotNull(day.formValue(asPercent = true))

        assertTrue(raw < -FORM_PERCENT_PLOT_LIMIT)
        assertEquals(-FORM_PERCENT_PLOT_LIMIT, day.formValueForPlot(asPercent = true))
        assertEquals("−467%", formFigure(raw, asPercent = true))
        assertEquals(day.formValue(asPercent = false), day.formValueForPlot(asPercent = false))
    }

    @Test
    fun `percent zones use intervals thresholds and preserve the exact twenty-percent boundary in Fresh`() {
        assertEquals(
            listOf(
                FormZone.FRESH,
                FormZone.FRESH,
                FormZone.TRANSITION,
                FormZone.FRESH,
                FormZone.FRESH,
                FormZone.GREY,
                FormZone.GREY,
                FormZone.OPTIMAL,
                FormZone.OPTIMAL,
                FormZone.OPTIMAL,
                FormZone.HIGH_RISK,
            ),
            listOf(20.49, 20.0, 20.5, 5.0, 4.5, 4.49, -10.0, -10.51, -30.0, -30.5, -30.51)
                .map { FormZone.of(it, asPercent = true) },
        )
        assertEquals("Transition > +20%", formLegendLabel(FormZone.TRANSITION, asPercent = true))
        assertEquals("High risk < −30%", formLegendLabel(FormZone.HIGH_RISK, asPercent = true))
    }

    @Test
    fun `percent display text alternatives and projected summaries show percent and skip invalid zone data`() {
        val view =
            FitnessView(
                today = today,
                days =
                    listOf(
                        FitnessDay(today, 100.0, 80.0),
                        FitnessDay(today.plusDays(1), 0.0, 10.0),
                        FitnessDay(today.plusDays(2), 100.0, 75.0),
                    ),
                includeFormZonesInText = true,
                formAsPercent = true,
            )

        assertEquals(
            "Fri 5 Mar, projected: Fitness 100 · Fatigue 75 · Form 25%",
            projectedText(view),
        )
        assertTrue(fitnessChartText(view).contains("form 20%"))
        assertTrue(fitnessChartText(view).contains("Form percent zones:"))
        assertTrue(formChartText(view).startsWith("Form percent,"))
        assertTrue(formChartText(view).contains("peak transition"))
    }

    @Test
    fun `the zone scale spans each zone in proportion from -40 to 35 and holds a form beyond it at its end`() {
        assertEquals(
            listOf(FormZone.HIGH_RISK to -40.0..-30.0, FormZone.OPTIMAL to -30.0..-10.0, FormZone.GREY to -10.0..5.0) +
                listOf(FormZone.FRESH to 5.0..25.0, FormZone.TRANSITION to 25.0..35.0),
            formScaleZones,
        )
        assertEquals(0f, formScalePosition(-55.0))
        assertEquals(30f / 75, formScalePosition(-10.0), 1e-6f)
        assertEquals(1f, formScalePosition(40.0))
    }

    @Test
    fun `the chart's end labels keep their lines' heights when apart, and are pushed apart and inside the chart when not`() {
        val heights = listOf(10f, 10f)
        assertEquals(listOf(20f, 50f), spreadLabels(listOf(20f, 50f), heights, 2f, 0f, 100f))
        // 3 apart: the lower one moves down to sit 2 below the upper one.
        assertEquals(listOf(20f, 32f), spreadLabels(listOf(20f, 23f), heights, 2f, 0f, 100f))
        // Close at the bottom: both move up so the lower one ends at the bottom.
        assertEquals(listOf(78f, 90f), spreadLabels(listOf(88f, 89f), heights, 2f, 0f, 100f))
        // Above the top: the upper one comes down to it.
        assertEquals(listOf(0f, 12f), spreadLabels(listOf(-4f, -3f), heights, 2f, 0f, 100f))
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
