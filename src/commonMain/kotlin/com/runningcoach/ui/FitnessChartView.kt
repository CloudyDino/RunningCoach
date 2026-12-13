package com.runningcoach.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.theme.FitnessSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/** A series line's stroke and the dot on today's value; a projected day's dash intervals (px) and alpha. */
internal val SeriesStroke = 2.dp
private val TodayDot = 3.5.dp
private val ProjectedDash = floatArrayOf(6f, 5f)
private const val PROJECTED_ALPHA = 0.55f

/** How strongly the projected days' background is tinted. */
private const val FUTURE_TINT_ALPHA = 0.045f

/** The share of the lines' range left above and below them, so a line never touches the plot's edge. */
private const val RANGE_PAD = 0.08
private const val FORM_CHART_MIN = -35.0
private const val FORM_CHART_MAX = 30.0
private const val FORM_PERCENT_CHART_MIN = -35.0
private const val FORM_PERCENT_CHART_MAX = 25.0
private const val FORM_ZONE_BAND_ALPHA = 0.12f

/** The series the Fitness chart draws, each with its value on a day. */
internal enum class FitnessSeries(
    val label: String,
    val value: (FitnessDay) -> Double,
) {
    FITNESS("Fitness", FitnessDay::fitness),
    FATIGUE("Fatigue", FitnessDay::fatigue),
    FORM("Form", FitnessDay::form),
}

internal fun fitnessChartSeries(formOnly: Boolean = false): List<FitnessSeries> =
    if (formOnly) listOf(FitnessSeries.FORM) else listOf(FitnessSeries.FITNESS, FitnessSeries.FATIGUE)

internal fun projectionIsDashed(view: FitnessView): Boolean = view.dashProjected

internal data class FormChartPoint(
    val x: Double,
    val value: Double,
)

internal data class FormChartSegment(
    val zone: FormZone,
    val points: List<FormChartPoint>,
)

internal data class MondayTickSelection(
    val dates: List<LocalDate>,
    val weeksPerTick: Int?,
    val monthsPerTick: Int?,
)

/** Picks one label cadence that fits [plotWidth] and keeps every label at a Monday. */
internal fun mondayTickSelection(
    dates: ClosedRange<LocalDate>,
    plotWidth: Float,
    weeklyLabelWidth: (LocalDate) -> Float,
    monthLabelWidth: (LocalDate) -> Float,
    gap: Float,
): MondayTickSelection {
    val spanDays = dates.start.daysTo(dates.endInclusive)
    if (spanDays <= 0 || plotWidth <= 0f) return MondayTickSelection(emptyList(), weeksPerTick = 1, monthsPerTick = null)

    val mondays =
        buildList {
            var date = dates.start
            while (date.dayOfWeek != DayOfWeek.MONDAY) date = date.plusDays(1)
            while (date <= dates.endInclusive) {
                add(date)
                date = date.plusDays(7)
            }
        }
    if (mondays.isEmpty()) return MondayTickSelection(emptyList(), weeksPerTick = 1, monthsPerTick = null)

    data class PositionedTick(
        val date: LocalDate,
        val center: Float,
        val width: Float,
    )

    fun fittingDates(
        candidates: List<LocalDate>,
        labelWidth: (LocalDate) -> Float,
    ): List<LocalDate>? {
        val visible =
            candidates.mapNotNull { date ->
                val width = labelWidth(date)
                val center = plotWidth * dates.start.daysTo(date) / spanDays
                if (center < width / 2 || center > plotWidth - width / 2) {
                    null
                } else {
                    PositionedTick(date, center, width)
                }
            }
        if (visible.isEmpty()) return null
        val noOverlaps =
            visible.zipWithNext().all { (left, right) ->
                right.center - left.center >= (left.width + right.width) / 2 + gap
            }
        if (!noOverlaps) return null
        return visible.map { it.date }
    }

    for (weeks in listOf(1, 2)) {
        val candidates = mondays.filterIndexed { index, _ -> index % weeks == 0 }
        val selected = fittingDates(candidates, weeklyLabelWidth) ?: continue
        return MondayTickSelection(selected, weeksPerTick = weeks, monthsPerTick = null)
    }

    val firstMondayEachMonth = mondays.filter { it.day <= 7 }
    for (months in 1..firstMondayEachMonth.size.coerceAtLeast(1)) {
        val candidates = firstMondayEachMonth.filterIndexed { index, _ -> index % months == 0 }
        val selected = fittingDates(candidates, monthLabelWidth) ?: continue
        return MondayTickSelection(selected, weeksPerTick = null, monthsPerTick = months)
    }
    return MondayTickSelection(emptyList(), weeksPerTick = null, monthsPerTick = 1)
}

/** Splits a time series at every Form-zone threshold, retaining each exact crossing in both adjacent segments. */
internal fun formChartSegments(
    days: List<FitnessDay>,
    formAsPercent: Boolean = false,
): List<FormChartSegment> {
    val samples = days.mapNotNull { day -> day.formValue(formAsPercent)?.takeIf { it.isFinite() }?.let { day to it } }
    val first = samples.firstOrNull() ?: return emptyList()
    val points =
        samples.map { (day, value) ->
            val x =
                first.first.date
                    .daysTo(day.date)
                    .toDouble()
            FormChartPoint(x, value)
        }
    val thresholds =
        FormZone.entries
            .map { it.floor(formAsPercent) }
            .filter { it.isFinite() }
            .distinct()
            .sorted()
    val segments = mutableListOf<FormChartSegment>()
    var zone = FormZone.of(points.first().value, formAsPercent)
    var segment = mutableListOf(points.first())

    points.zipWithNext().forEach { (from, to) ->
        val thresholdsCrossed =
            when {
                to.value > from.value -> thresholds.filter { it > from.value && it <= to.value }
                to.value < from.value -> thresholds.filter { it <= from.value && it > to.value }.reversed()
                else -> emptyList()
            }
        thresholdsCrossed.forEach { threshold ->
            val fraction = (threshold - from.value) / (to.value - from.value)
            val crossing = FormChartPoint(from.x + (to.x - from.x) * fraction, threshold)
            segment += crossing
            segments += FormChartSegment(zone, segment.toList())
            zone = FormZone.of(if (to.value > from.value) threshold + 1e-9 else threshold - 1e-9, formAsPercent)
            segment = mutableListOf(crossing)
        }
        segment += to
    }
    segments += FormChartSegment(zone, segment)
    return segments
}

/** The fallback colour for Fitness and Fatigue; Form line segments use their Form-zone colour. */
@Composable
internal fun fitnessColor(series: FitnessSeries): Color =
    when (series) {
        FitnessSeries.FITNESS -> ext.data1
        FitnessSeries.FATIGUE -> ext.data2
        FitnessSeries.FORM -> ext.data3
    }

/** The colour a series' end figure is written in: a legible line hue or the Form endpoint's zone text colour. */
@Composable
internal fun fitnessTextColor(series: FitnessSeries): Color =
    when (series) {
        FitnessSeries.FITNESS -> ext.figure
        FitnessSeries.FATIGUE -> ext.data2
        FitnessSeries.FORM -> MaterialTheme.colorScheme.onSurface
    }

/**
 * [view]'s fitness and fatigue as one compact plot over its dates: days up to today solid with a dot on today's values,
 * later ones dashed and lighter on a faintly tinted ground, a hairline at today, each line ending in a label with its
 * last value, and each Monday labelled.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FitnessChart(
    view: FitnessView,
    modifier: Modifier = Modifier,
    series: List<FitnessSeries> = fitnessChartSeries(),
) {
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val tint = MaterialTheme.colorScheme.onSurface.copy(alpha = FUTURE_TINT_ALPHA)
    val labelStyle = MaterialTheme.typography.caption.copy(color = muted, lineHeight = TextUnit.Unspecified)
    val lines = series.associateWith { fitnessColor(it) }
    val words = series.associateWith { fitnessTextColor(it) }
    val formColors = FormZone.entries.associateWith { formZoneFill(it) }
    val formWords = FormZone.entries.associateWith { formZoneText(it) }
    val formOnly = series == listOf(FitnessSeries.FORM)
    val chart: @Composable () -> Unit = {
        Box(modifier.fillMaxWidth().height(FitnessSize.chart)) {
            Canvas(
                Modifier.matchParentSize().semantics {
                    role = Role.Image
                    contentDescription =
                        if (formOnly) {
                            formChartText(view)
                        } else {
                            fitnessChartText(view)
                        }
                },
            ) {
                drawFitness(view, measurer, labelStyle, series, lines, words, formColors, formWords, tint, muted)
            }
            FitnessPoints(view, Modifier.matchParentSize())
        }
    }
    if (formOnly) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            chart()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                formLegendOrder().forEach { zone ->
                    LegendItem(formLegendLabel(zone, view.formAsPercent), formColors.getValue(zone))
                }
            }
        }
    } else {
        chart()
    }
}

/**
 * Each of [view]'s days as text over its own slice of the chart, in order, so assistive technology can step through
 * the values the lines draw. Nothing is drawn.
 */
@Composable
private fun FitnessPoints(
    view: FitnessView,
    modifier: Modifier,
) {
    Row(modifier) {
        view.days.forEach { day ->
            val text =
                fitnessPointText(
                    day,
                    projected = day.date > view.today,
                    projectedLabel = view.projectionLabel.lowercase(),
                    includeFormZone = view.includeFormZonesInText,
                    formAsPercent = view.formAsPercent,
                )
            Box(Modifier.weight(1f).fillMaxHeight().semantics { this.text = AnnotatedString(text) })
        }
    }
}

/** The Fitness chart's lines, today's mark and labels for [view] (see [FitnessChart]). */
private fun chartValue(
    series: FitnessSeries,
    day: FitnessDay,
    formAsPercent: Boolean,
): Double? = if (series == FitnessSeries.FORM) day.formValue(formAsPercent) else series.value(day)

private fun DrawScope.drawFitness(
    view: FitnessView,
    measurer: TextMeasurer,
    labelStyle: TextStyle,
    seriesToDraw: List<FitnessSeries>,
    lines: Map<FitnessSeries, Color>,
    words: Map<FitnessSeries, Color>,
    formColors: Map<FormZone, Color>,
    formWords: Map<FormZone, Color>,
    tint: Color,
    muted: Color,
) {
    val days = view.days
    if (days.size < 2) return
    val end = days.last()
    val endValues =
        seriesToDraw.mapNotNull { series ->
            val value = chartValue(series, end, view.formAsPercent) ?: return@mapNotNull null
            Triple(
                series,
                "${series.label} ${
                    if (series == FitnessSeries.FORM && view.formAsPercent) formFigure(value, true) else fitnessFigure(value)
                }",
                value,
            )
        }
    val labelHeight = measurer.measure(view.anchorLabel, labelStyle).size.height
    val left = TodayDot.toPx()
    val right = size.width - endLabelsWidth(endValues.map { it.second }, measurer, labelStyle) - Spacing.s.toPx()
    val plot = Rect(left, labelHeight + Spacing.xs.toPx(), right, size.height - labelHeight - Spacing.s.toPx())
    val first = days.first().date
    val span = first.daysTo(end.date).toFloat()
    val values = seriesToDraw.flatMap { series -> days.mapNotNull { chartValue(series, it, view.formAsPercent) } }
    val low =
        values.minOrNull()?.let {
            if (FitnessSeries.FORM in seriesToDraw) minOf(it, if (view.formAsPercent) FORM_PERCENT_CHART_MIN else FORM_CHART_MIN) else it
        } ?: return
    val high =
        values.maxOrNull()?.let {
            if (FitnessSeries.FORM in seriesToDraw) maxOf(it, if (view.formAsPercent) FORM_PERCENT_CHART_MAX else FORM_CHART_MAX) else it
        } ?: return
    val pad = (high - low).takeIf { it > 0 }?.times(RANGE_PAD) ?: 1.0

    fun x(date: LocalDate): Float = left + (right - left) * first.daysTo(date) / span

    fun x(dayOffset: Double): Float = left + (right - left) * dayOffset.toFloat() / span

    fun y(value: Double): Float = plot.bottom - plot.height * ((value - low + pad) / (high - low + 2 * pad)).toFloat()

    if (FitnessSeries.FORM in seriesToDraw) {
        drawFormBands(plot, ::y, formColors, view.formAsPercent)
    }
    if (view.today in first..end.date) {
        val projectionLabels = fitnessProjectionLabels(view)
        futureRegion(
            x(view.today),
            plot,
            view.projected.isNotEmpty(),
            projectionLabels.getOrNull(0),
            projectionLabels.getOrNull(1),
            tint,
            muted,
            measurer,
            labelStyle,
        )
    }
    seriesToDraw.forEach { series ->
        if (series == FitnessSeries.FORM) {
            formChartSegments(days, view.formAsPercent).forEach { segment ->
                val points = segment.points.map { Offset(x(it.x), y(it.value)) }
                val color = formWords.getValue(segment.zone)
                val dashed = view.projected.isNotEmpty() && projectionIsDashed(view)
                seriesLine(
                    points,
                    color.copy(alpha = if (dashed) PROJECTED_ALPHA else 1f),
                    PathEffect.dashPathEffect(ProjectedDash).takeIf { dashed },
                )
            }
            view.current?.let { current ->
                current.formValue(view.formAsPercent)?.let { form ->
                    val color = formWords.getValue(FormZone.of(form, view.formAsPercent))
                    drawCircle(color, TodayDot.toPx(), Offset(x(current.date), y(form)))
                }
            }
        } else {
            val color = lines.getValue(series)

            fun point(day: FitnessDay) = Offset(x(day.date), y(series.value(day)))
            seriesLine(view.past.map(::point), color, null)
            if (view.projected.isNotEmpty()) {
                val projected = (view.past.takeLast(1) + view.projected).map(::point)
                val dashed = projectionIsDashed(view)
                seriesLine(
                    projected,
                    color.copy(alpha = if (dashed) PROJECTED_ALPHA else 1f),
                    PathEffect.dashPathEffect(ProjectedDash).takeIf { dashed },
                )
            }
            view.current?.let { drawCircle(color, TodayDot.toPx(), point(it)) }
        }
    }
    endLabels(
        endValues.map { (series, text, value) ->
            val color =
                if (series == FitnessSeries.FORM) {
                    formWords.getValue(FormZone.of(value, view.formAsPercent))
                } else {
                    words.getValue(series)
                }
            EndLabel(text, y(value), color)
        },
        right + Spacing.s.toPx(),
        0f,
        size.height,
        measurer,
        labelStyle,
    )
    mondayLabels(first..end.date, left, right, ::x, measurer, labelStyle, view.regularXAxisTicks)
}

/** Five intervals.icu Form-zone bands across the plot; the legend below the chart names each tinted band. */
private fun DrawScope.drawFormBands(
    plot: Rect,
    y: (Double) -> Float,
    colors: Map<FormZone, Color>,
    formAsPercent: Boolean,
) {
    fun threshold(zone: FormZone) = zone.floor(formAsPercent)

    fun band(
        zone: FormZone,
        top: Float,
        bottom: Float,
    ) {
        if (bottom > top) {
            drawRect(
                colors.getValue(zone).copy(alpha = FORM_ZONE_BAND_ALPHA),
                Offset(plot.left, top),
                Size(plot.width, bottom - top),
            )
        }
    }

    band(FormZone.TRANSITION, plot.top, y(threshold(FormZone.TRANSITION)))
    band(FormZone.FRESH, y(threshold(FormZone.TRANSITION)), y(threshold(FormZone.FRESH)))
    band(FormZone.GREY, y(threshold(FormZone.FRESH)), y(threshold(FormZone.GREY)))
    band(FormZone.OPTIMAL, y(threshold(FormZone.GREY)), y(threshold(FormZone.OPTIMAL)))
    band(FormZone.HIGH_RISK, y(threshold(FormZone.OPTIMAL)), plot.bottom)
}

/** Each Monday in [dates] labelled along the canvas's bottom edge at [x], between [left] and [right], skipping any that would meet. */
private fun DrawScope.mondayLabels(
    dates: ClosedRange<LocalDate>,
    left: Float,
    right: Float,
    x: (LocalDate) -> Float,
    measurer: TextMeasurer,
    style: TextStyle,
    regularTicks: Boolean,
) {
    if (regularTicks) {
        val selected =
            mondayTickSelection(
                dates,
                right - left,
                weeklyLabelWidth = { date ->
                    measurer
                        .measure(date.format(Dates.dayMonth), style)
                        .size.width
                        .toFloat()
                },
                monthLabelWidth = { date ->
                    measurer
                        .measure(date.format(Dates.abbreviatedMonth), style)
                        .size.width
                        .toFloat()
                },
                gap = Spacing.xxs.toPx(),
            )
        selected.dates.forEach { monday ->
            val label =
                measurer.measure(
                    if (selected.monthsPerTick == null) monday.format(Dates.dayMonth) else monday.format(Dates.abbreviatedMonth),
                    style,
                )
            drawText(label, topLeft = Offset(x(monday) - label.size.width / 2, size.height - label.size.height))
        }
        return
    }

    var labelEnd = left
    generateSequence(dates.start) { it.plusDays(1) }
        .takeWhile { it <= dates.endInclusive }
        .filter { it.dayOfWeek == DayOfWeek.MONDAY }
        .forEach { monday ->
            val label = measurer.measure(monday.format(Dates.dayMonth), style)
            val labelX = x(monday) - label.size.width / 2
            if (labelX >= labelEnd && labelX + label.size.width <= right) {
                drawText(label, topLeft = Offset(labelX, size.height - label.size.height))
                labelEnd = labelX + label.size.width + Spacing.m.toPx()
            }
        }
}

/**
 * The days after the anchor at [todayX] tinted with [tint] over [plot]'s right part when [projected], a hairline in
 * [line] at the anchor, and the two labels above the plot either side of it.
 */
private fun DrawScope.futureRegion(
    todayX: Float,
    plot: Rect,
    projected: Boolean,
    anchorLabel: String?,
    projectionLabel: String?,
    tint: Color,
    line: Color,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    if (projected) drawRect(tint, Offset(todayX, plot.top), Size(plot.right - todayX, plot.height))
    drawLine(line, Offset(todayX, plot.top), Offset(todayX, plot.bottom), Strokes.hairline.toPx())
    if (anchorLabel == null) return
    val gap = Spacing.xs.toPx()
    val anchor = measurer.measure(anchorLabel, style)
    val anchorX = (todayX - gap - anchor.size.width).coerceAtLeast(plot.left)
    val labelY = plot.top - anchor.size.height - Spacing.xxs.toPx()
    drawText(anchor, topLeft = Offset(anchorX, labelY))
    if (projected && projectionLabel != null) {
        val caption = measurer.measure(projectionLabel, style)
        val captionX = maxOf(todayX + gap, anchorX + anchor.size.width + gap)
        if (captionX + caption.size.width <= plot.right) drawText(caption, topLeft = Offset(captionX, labelY))
    }
}

/** A label at the right end of a line: its [text] in [color], centred on [y] where it can be. */
private class EndLabel(
    val text: String,
    val y: Float,
    val color: Color,
)

/** How wide the widest of [labels] is in [style]. */
private fun endLabelsWidth(
    labels: List<String>,
    measurer: TextMeasurer,
    style: TextStyle,
): Float =
    labels.maxOfOrNull {
        measurer
            .measure(it, style)
            .size.width
            .toFloat()
    } ?: 0f

/** [labels] from [x] rightwards, each centred on its line's end where it can be, spread by [spreadLabels] within [top]..[bottom]. */
private fun DrawScope.endLabels(
    labels: List<EndLabel>,
    x: Float,
    top: Float,
    bottom: Float,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    val measured = labels.sortedBy { it.y }.map { measurer.measure(it.text, style.copy(color = it.color)) }
    val heights = measured.map { it.size.height.toFloat() }
    val tops = spreadLabels(labels.map { it.y }.sorted().zip(heights) { y, h -> y - h / 2 }, heights, Spacing.xxs.toPx(), top, bottom)
    measured.forEachIndexed { i, text -> drawText(text, topLeft = Offset(x, tops[i])) }
}

/**
 * Labels' tops, each [heights] tall and wanting to sit at its [wanted] top (in order, top first), moved as little as
 * needed so that each is at least [gap] below the one above and all lie within [top]..[bottom].
 */
internal fun spreadLabels(
    wanted: List<Float>,
    heights: List<Float>,
    gap: Float,
    top: Float,
    bottom: Float,
): List<Float> {
    val tops = wanted.toMutableList()
    for (i in tops.indices) {
        val floor = if (i == 0) top else tops[i - 1] + heights[i - 1] + gap
        tops[i] = tops[i].coerceAtLeast(floor)
    }
    for (i in tops.indices.reversed()) {
        val ceiling = if (i == tops.lastIndex) bottom else tops[i + 1] - gap
        tops[i] = tops[i].coerceAtMost(ceiling - heights[i])
    }
    return tops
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
