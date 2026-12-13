package com.runningcoach.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.runningcoach.domain.FitnessProjectionDay
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitnessChartProjectionTest {
    private fun chartImage(view: FitnessView): Bitmap {
        val scene =
            ImageComposeScene(600, 180, Density(1f)) {
                RunningCoachTheme(ThemeMode.DARK) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        FitnessChart(view)
                    }
                }
            }
        return try {
            Bitmap.makeFromImage(scene.render())
        } finally {
            scene.close()
        }
    }

    private fun imagesDiffer(
        first: Bitmap,
        second: Bitmap,
    ): Boolean {
        if (first.width != second.width || first.height != second.height) return true
        return (0 until first.height).any { y -> (0 until first.width).any { x -> first.getColor(x, y) != second.getColor(x, y) } }
    }

    @Test
    fun `plan projection hides start and estimated labels while dashboard keeps them`() {
        val start = LocalDate(2026, 12, 10)
        val view =
            fitnessProjectionChartView(
                listOf(
                    FitnessProjectionDay(start, 50.0, 60.0, 0.0),
                    FitnessProjectionDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 51.0, 59.0, 20.0),
                ),
                formAsPercent = false,
            )
        val hidden = chartImage(view)
        val visible = chartImage(view.copy(showProjectionLabels = true))

        assertTrue(imagesDiffer(hidden, visible), "projection callouts should change rendered pixels")
        assertEquals(emptyList(), fitnessProjectionLabels(view))
        assertEquals(listOf("Start", "Estimated"), fitnessProjectionLabels(view.copy(showProjectionLabels = true)))
    }

    @Test
    fun `plan projection has solid lines while Dashboard projections retain their dashed style`() {
        val start = LocalDate(2026, 12, 10)
        val view =
            fitnessProjectionChartView(
                listOf(
                    FitnessProjectionDay(start, 50.0, 60.0, 0.0),
                    FitnessProjectionDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 51.0, 59.0, 20.0),
                ),
                formAsPercent = false,
            )
        val dashboard = FitnessView(start, view.days)

        assertFalse(view.dashProjected)
        assertFalse(projectionIsDashed(view))
        assertTrue(projectionIsDashed(dashboard))
    }

    @Test
    fun `plan preview configures hidden labels solid lines and regular Monday ticks in either form mode`() {
        val start = LocalDate(2026, 12, 7)
        val days =
            listOf(
                FitnessProjectionDay(start, 50.0, 60.0, 0.0),
                FitnessProjectionDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 51.0, 59.0, 20.0),
            )

        listOf(false, true).forEach { asPercent ->
            val view = fitnessProjectionChartView(days, asPercent)

            assertFalse(view.showProjectionLabels)
            assertFalse(view.dashProjected)
            assertTrue(view.regularXAxisTicks)
            assertEquals(asPercent, view.formAsPercent)
        }
    }

    @Test
    fun `plan chart tick dates use weekly, fortnightly or four-week multiples`() {
        val start = LocalDate(2027, 1, 4)
        val cases = listOf(900f to 8, 500f to 16, 320f to 30, 200f to 30, 160f to 30)

        cases.forEach { (width, weeks) ->
            val end = start.plus(weeks * 7, kotlinx.datetime.DateTimeUnit.DAY)
            val selection =
                mondayTickSelection(
                    start..end,
                    width,
                    weeklyLabelWidth = { 35f },
                    gap = 4f,
                )

            assertTrue(selection.dates.isNotEmpty(), "$width px / $weeks weeks")
            assertTrue(
                selection.dates.all { it.dayOfWeek == kotlinx.datetime.DayOfWeek.MONDAY },
                "$width px / $weeks weeks: ${selection.dates}",
            )
            assertTrue(
                selection.weeksPerTick == 1 || selection.weeksPerTick == 2 || selection.weeksPerTick % 4 == 0,
                "$width px / $weeks weeks: ${selection.weeksPerTick}",
            )
            assertTrue(
                selection.dates.all { date ->
                    val center = width * start.daysTo(date) / start.daysTo(end)
                    center >= 35f / 2 && center <= width - 35f / 2
                },
                "$width px / $weeks weeks: ${selection.dates}",
            )
            assertTrue(
                selection.dates.zipWithNext().all { (a, b) ->
                    a.daysTo(b) == selection.weeksPerTick.toLong() * 7
                },
                "$width px / $weeks weeks: ${selection.dates}",
            )
            assertTrue(
                selection.dates.zipWithNext().all { (a, b) ->
                    width * a.daysTo(b) / start.daysTo(end) >= 39f
                },
                "$width px / $weeks weeks: ${selection.dates}",
            )
        }
    }

    @Test
    fun `form zone boundaries belong to the higher zone at each threshold`() {
        assertEquals(
            listOf(
                FormZone.TRANSITION,
                FormZone.FRESH,
                FormZone.FRESH,
                FormZone.GREY,
                FormZone.GREY,
                FormZone.OPTIMAL,
                FormZone.OPTIMAL,
                FormZone.HIGH_RISK,
            ),
            listOf(25.0, 24.9, 5.0, 4.9, -10.0, -10.1, -30.0, -30.1).map(FormZone::of),
        )
    }

    @Test
    fun `form chart legend order starts with the highest zone and descends`() {
        assertEquals(
            listOf(FormZone.TRANSITION, FormZone.FRESH, FormZone.GREY, FormZone.OPTIMAL, FormZone.HIGH_RISK),
            formLegendOrder(),
        )
    }

    @Test
    fun `form lines split in both directions at each zone crossing`() {
        val first = LocalDate(2026, 12, 10)

        fun days(vararg values: Double) =
            values.mapIndexed { index, form -> FitnessDay(first.plus(index, kotlinx.datetime.DateTimeUnit.DAY), form, 0.0) }
        val up = formChartSegments(days(-35.0, 30.0))
        val down = formChartSegments(days(30.0, -35.0))

        assertEquals(
            listOf(FormZone.HIGH_RISK, FormZone.OPTIMAL, FormZone.GREY, FormZone.FRESH, FormZone.TRANSITION),
            up.map { it.zone },
        )
        assertEquals(listOf(-30.0, -10.0, 5.0, 25.0), up.dropLast(1).map { it.points.last().value })
        assertEquals(
            listOf(FormZone.TRANSITION, FormZone.FRESH, FormZone.GREY, FormZone.OPTIMAL, FormZone.HIGH_RISK),
            down.map { it.zone },
        )
        assertEquals(listOf(25.0, 5.0, -10.0, -30.0), down.dropLast(1).map { it.points.last().value })
        up.zipWithNext().forEach { (before, after) -> assertEquals(before.points.last(), after.points.first()) }
        down.zipWithNext().forEach { (before, after) -> assertEquals(before.points.last(), after.points.first()) }
    }

    @Test
    fun `percent form segments use percent thresholds and omit days without positive fitness`() {
        val start = LocalDate(2026, 12, 10)
        val days =
            listOf(
                FitnessDay(start, 100.0, 95.0),
                FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 0.0, 10.0),
                FitnessDay(start.plus(2, kotlinx.datetime.DateTimeUnit.DAY), 100.0, 75.0),
            )

        val segments = formChartSegments(days, formAsPercent = true)

        assertEquals(listOf(FormZone.FRESH, FormZone.TRANSITION), segments.map { it.zone })
        assertEquals(
            listOf(0.0, 2.0),
            listOf(
                segments
                    .first()
                    .points
                    .first()
                    .x,
                segments
                    .last()
                    .points
                    .last()
                    .x,
            ),
        )
        assertEquals(
            20.5,
            segments
                .first()
                .points
                .last()
                .value,
            1e-8,
        )
    }

    @Test
    fun `percent form line zones agree with rounded values at and around positive boundaries`() {
        val start = LocalDate(2026, 12, 10)
        val values = listOf(20.0, 20.4, 20.5, 20.6, 20.4)
        val days =
            values.mapIndexed { index, form ->
                FitnessDay(
                    start.plus(index, kotlinx.datetime.DateTimeUnit.DAY),
                    fitness = 100.0,
                    fatigue = 100.0 - form,
                )
            }

        assertEquals(
            listOf(FormZone.FRESH, FormZone.TRANSITION, FormZone.FRESH),
            formChartSegments(days, formAsPercent = true).map { it.zone },
        )
        val rising = formChartSegments(days.take(3), formAsPercent = true)
        assertEquals(
            20.5,
            rising
                .first()
                .points
                .last()
                .value,
            1e-8,
        )
        assertEquals(FormZone.FRESH, FormZone.of(20.4, asPercent = true))
        assertEquals(FormZone.TRANSITION, FormZone.of(20.5, asPercent = true))
    }

    @Test
    fun `percent plot points stay within the bounded range when Fitness is tiny`() {
        val start = LocalDate(2026, 12, 10)
        val segments =
            formChartSegments(
                listOf(
                    FitnessDay(start, fitness = 3.0, fatigue = 17.0),
                    FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), fitness = 3.0, fatigue = 18.0),
                ),
                formAsPercent = true,
            )

        assertEquals(listOf(FormZone.HIGH_RISK), segments.map { it.zone })
        assertTrue(segments.flatMap { it.points }.all { it.value in -FORM_PERCENT_PLOT_LIMIT..FORM_PERCENT_PLOT_LIMIT })
    }

    @Test
    fun `percent form scale places bands at percentage boundaries without changing absolute scale`() {
        assertEquals(
            listOf(
                FormZone.HIGH_RISK to -40.0..-30.5,
                FormZone.OPTIMAL to -30.5..-10.5,
                FormZone.GREY to -10.5..4.5,
            ) + listOf(FormZone.FRESH to 4.5..20.5, FormZone.TRANSITION to 20.5..30.0),
            formZones(asPercent = true),
        )
        assertEquals(0.5f, formScalePosition(-5.0, asPercent = true), 1e-6f)
        assertEquals(formScalePosition(-10.0), formScalePosition(-10.0, asPercent = false))
    }

    @Test
    fun `form chart text alternative reports start peak and end zones`() {
        val start = LocalDate(2026, 12, 10)
        val view =
            FitnessView(
                today = start,
                days =
                    listOf(
                        FitnessDay(start, -35.0, 0.0),
                        FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 30.0, 0.0),
                        FitnessDay(start.plus(2, kotlinx.datetime.DateTimeUnit.DAY), -12.0, 0.0),
                    ),
                anchorLabel = "Start",
                projectionLabel = "Estimated",
                includeFormZonesInText = true,
            )
        val description = fitnessChartText(view)
        val formDescription = formChartText(view)

        assertTrue(description.contains("start high risk"))
        assertTrue(description.contains("peak transition"))
        assertTrue(description.contains("end optimal"))
        assertTrue(formDescription.startsWith("Form, 10 Dec to 12 Dec. Form zones:"))
        assertTrue(formDescription.contains("start high risk"))
        assertTrue(!formDescription.startsWith("Fitness and fatigue"))
    }

    @Test
    fun `form point text names the grey zone once`() {
        val day = FitnessDay(LocalDate(2026, 12, 10), fitness = 50.0, fatigue = 52.0)

        assertTrue(fitnessPointText(day, projected = false, includeFormZone = true).endsWith("(grey zone)"))
    }

    @Test
    fun `dashboard keeps its two series while plan estimates include form and use estimate labels`() {
        val start = LocalDate(2026, 12, 10)
        val anchor = FitnessDay(start, 54.0, 66.0)
        val estimated = FitnessDay(start.plus(1, kotlinx.datetime.DateTimeUnit.DAY), 55.0, 61.0)
        val dashboard = FitnessView(start, listOf(anchor, estimated))
        val plan = dashboard.copy(anchorLabel = "Start", projectionLabel = "Estimated")

        assertEquals(listOf(FitnessSeries.FITNESS, FitnessSeries.FATIGUE), fitnessChartSeries())
        assertEquals(listOf(FitnessSeries.FORM), fitnessChartSeries(formOnly = true))
        assertEquals(-12.0, FitnessSeries.FORM.value(anchor))
        assertTrue(fitnessChartText(plan).contains("Fitness and fatigue"))
        assertTrue(fitnessChartText(plan).contains("estimated:"))
        assertTrue(fitnessPointText(estimated, projected = true, projectedLabel = "estimated").contains(", estimated:"))
    }

    @Test
    fun `starting values and uncalibrated load both explain their estimates`() {
        val start = LocalDate(2026, 12, 10)
        val decayed =
            startingFitnessSourceText(
                GeneratorState(
                    today = start,
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.DECAYED,
                    startingFitnessDate = start,
                ),
            )

        assertTrue(decayed.contains("decayed assuming no training"))
        assertTrue(
            startingFitnessSourceText(
                GeneratorState(
                    today = start,
                    startingFitnessSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFatigueSource = com.runningcoach.domain.FitnessStartSource.PROJECTED,
                    startingFitnessDate = start,
                ),
            ).contains("Intervals.icu projection"),
        )
        assertTrue(
            loadEstimateCaption(com.runningcoach.domain.TrainingLoadCalibration(1.8, 3, 20.0))
                .contains("in-sample median error 20.0%"),
        )
        assertTrue(loadEstimateCaption(null).contains("Uncalibrated"))
    }

    @Test
    fun `starting field errors wait until touch and loading has no edited label`() {
        val today = LocalDate(2026, 12, 10)
        val untouched =
            GeneratorState(
                today = today,
                prefilled = setOf(Prefill.STARTING_FITNESS, Prefill.STARTING_FATIGUE),
            )
        val touched = untouched.copy(prefilled = emptySet())
        val loading = GeneratorState(loading = true)

        assertNull(startingFitnessFieldError(untouched, Prefill.STARTING_FITNESS, untouched.startingFitnessValue))
        assertEquals(
            "Enter a non-negative number.",
            startingFitnessFieldError(touched, Prefill.STARTING_FITNESS, touched.startingFitnessValue),
        )
        assertNull(startingFitnessFieldError(loading, Prefill.STARTING_FITNESS, loading.startingFitnessValue))
        assertEquals("Loading…", startingFitnessSourceText(loading))
    }
}
