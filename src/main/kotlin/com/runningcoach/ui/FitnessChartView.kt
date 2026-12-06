package com.runningcoach.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.niceStep
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.floor

/** The chart's height, and the share of its plots the form plot takes under fitness and fatigue. */
private val FitnessChartHeight = 240.dp
private const val FORM_SHARE = 0.4f

/** The left margin the axis labels sit in. */
private val FitnessAxisWidth = 30.dp

/** A series line's stroke and the dot on today's value; a projected day's dash intervals (px) and alpha. */
private val SeriesStroke = 2.dp
private val TodayDot = 3.5.dp
private val ProjectedDash = floatArrayOf(6f, 5f)
private const val PROJECTED_ALPHA = 0.55f

/** How strongly a form zone tints its band, so the zones stay behind the line. */
private const val FORM_ZONE_ALPHA = 0.08f

/** About how many steps each plot's axis takes. */
private const val FITNESS_STEPS = 3
private const val FORM_STEPS = 2

/** The colour each series is drawn in: fitness and fatigue in intervals.icu's blue and violet roles, form in ink. */
@Composable
internal fun fitnessColor(series: FitnessSeries): Color =
    when (series) {
        FitnessSeries.FITNESS -> ext.data1
        FitnessSeries.FATIGUE -> ext.data2
        FitnessSeries.FORM -> MaterialTheme.colorScheme.onSurface
    }

/** The series the Fitness chart draws, each with its value on a day. */
internal enum class FitnessSeries(
    val label: String,
    val value: (FitnessDay) -> Double,
) {
    FITNESS("Fitness", FitnessDay::fitness),
    FATIGUE("Fatigue", FitnessDay::fatigue),
    FORM("Form", FitnessDay::form),
}

/** A form zone's band tint; the grey zone takes none. */
@Composable
private fun formZoneColor(zone: FormZone): Color? =
    when (zone) {
        FormZone.TRANSITION -> ext.attention
        FormZone.FRESH -> ext.data1
        FormZone.GREY -> null
        FormZone.OPTIMAL -> ext.success
        FormZone.HIGH_RISK -> MaterialTheme.colorScheme.error
    }?.copy(alpha = FORM_ZONE_ALPHA)

/** A plot's axis from [low] to [high] rounded out to whole steps of about a [steps]th of the range. */
private class Axis(
    low: Double,
    high: Double,
    steps: Int,
) {
    val step = niceStep((high - low) / steps)
    val min = floor(low / step) * step
    val max = (ceil(high / step) * step).let { if (it > min) it else min + step }
    val ticks = generateSequence(min) { it + step }.takeWhile { it <= max }.toList()

    fun y(
        value: Double,
        plot: Rect,
    ): Float = plot.bottom - plot.height * ((value - min) / (max - min)).toFloat()
}

/**
 * [view]'s days as two plots sharing their dates: fitness and fatigue above, form below over intervals.icu's form zones,
 * tinted faintly. Days after today are dashed and lighter; a line marks today, and each Monday is labelled.
 */
@Composable
internal fun FitnessChart(
    view: FitnessView,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val grid = MaterialTheme.colorScheme.outline
    val labelStyle = MaterialTheme.typography.caption.copy(color = muted, lineHeight = TextUnit.Unspecified)
    val colors = FitnessSeries.entries.associateWith { fitnessColor(it) }
    val zones = FormZone.entries.associateWith { formZoneColor(it) }
    val days = view.days
    Canvas(modifier.fillMaxWidth().height(FitnessChartHeight)) {
        if (days.size < 2) return@Canvas
        val left = FitnessAxisWidth.toPx()
        val top = Spacing.xl.toPx()
        val bottom = size.height - Spacing.wide.toPx()
        // Wide enough that the two plots' axis labels never meet.
        val gap = Spacing.wide.toPx()
        val formTop = bottom - (bottom - top - gap) * FORM_SHARE
        val loadPlot = Rect(left, top, size.width, formTop - gap)
        val formPlot = Rect(left, formTop, size.width, bottom)
        val first = days.first().date
        val span = ChronoUnit.DAYS.between(first, days.last().date).toFloat()

        fun x(date: LocalDate): Float = left + (size.width - left) * ChronoUnit.DAYS.between(first, date) / span
        val load =
            Axis(days.minOf { minOf(it.fitness, it.fatigue) }, days.maxOf { maxOf(it.fitness, it.fatigue) }, FITNESS_STEPS)
        val form = Axis(minOf(0.0, days.minOf { it.form }), maxOf(0.0, days.maxOf { it.form }), FORM_STEPS)

        clipRect(formPlot.left, formPlot.top, formPlot.right, formPlot.bottom) {
            var ceiling = form.max
            FormZone.entries.forEach { zone ->
                val floor = zone.floor.coerceAtLeast(form.min)
                zones[zone]?.let { tint ->
                    if (ceiling > floor) {
                        val y = form.y(ceiling, formPlot)
                        drawRect(tint, Offset(formPlot.left, y), Size(formPlot.width, form.y(floor, formPlot) - y))
                    }
                }
                ceiling = minOf(ceiling, zone.floor)
            }
        }
        axisLines(load, loadPlot, grid, measurer, labelStyle)
        axisLines(form, formPlot, grid, measurer, labelStyle)

        if (view.today in first..days.last().date) {
            val t = x(view.today)
            drawLine(muted, Offset(t, loadPlot.top), Offset(t, formPlot.bottom), Strokes.hairline.toPx())
            val label = measurer.measure("Today", labelStyle)
            val labelX = (t - label.size.width / 2).coerceIn(left, size.width - label.size.width)
            drawText(label, topLeft = Offset(labelX, loadPlot.top - label.size.height))
        }
        FitnessSeries.entries.forEach { series ->
            val (axis, plot) = if (series == FitnessSeries.FORM) form to formPlot else load to loadPlot
            val color = colors.getValue(series)

            fun point(day: FitnessDay) = Offset(x(day.date), axis.y(series.value(day), plot))
            seriesLine(view.past.map(::point), color, null)
            if (view.projected.isNotEmpty()) {
                val projected = (view.past.takeLast(1) + view.projected).map(::point)
                seriesLine(projected, color.copy(alpha = PROJECTED_ALPHA), PathEffect.dashPathEffect(ProjectedDash))
            }
            view.current?.let { drawCircle(color, TodayDot.toPx(), point(it)) }
        }

        var labelEnd = left
        generateSequence(first) { it.plusDays(1) }
            .takeWhile { it <= days.last().date }
            .filter { it.dayOfWeek == DayOfWeek.MONDAY }
            .forEach { monday ->
                val label = measurer.measure(monday.format(Dates.dayMonth), labelStyle)
                val labelX = x(monday) - label.size.width / 2
                if (labelX >= labelEnd && labelX + label.size.width <= size.width) {
                    drawText(label, topLeft = Offset(labelX, size.height - label.size.height))
                    labelEnd = labelX + label.size.width + Spacing.m.toPx()
                }
            }
    }
}

/** [axis]'s gridlines across [plot], each labelled in the left margin. */
private fun DrawScope.axisLines(
    axis: Axis,
    plot: Rect,
    color: Color,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    axis.ticks.forEach { value ->
        val y = axis.y(value, plot)
        drawLine(color, Offset(plot.left, y), Offset(plot.right, y), Strokes.hairline.toPx())
        val label = measurer.measure(fitnessFigure(value), style)
        drawText(label, topLeft = Offset(plot.left - Spacing.s.toPx() - label.size.width, y - label.size.height / 2))
    }
}

/** A line through [points] in [color], dashed by [dash] when it is given. */
private fun DrawScope.seriesLine(
    points: List<Offset>,
    color: Color,
    dash: PathEffect?,
) {
    if (points.size < 2) return
    val path = Path().apply { points.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) } }
    drawPath(path, color, style = Stroke(SeriesStroke.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dash))
}
