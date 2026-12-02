package com.runningcoach.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.domain.Zone
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.EntryState
import com.runningcoach.ui.LocalUnits
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.ext
import kotlin.math.ceil
import kotlin.math.max

enum class BarKind { PAST, NOW, DOWN, PLANNED }

/** One bar; [label] is printed under it, [target] (NOW only) draws a soft cap up to the planned value. */
data class ChartBar(
    val label: String?,
    val value: Double,
    val kind: BarKind,
    val target: Double? = null,
)

/** Vertical bars on a light grid; PLANNED bars are dashed outlines; [ceiling] draws a dashed limit line. */
@Composable
fun BarChart(
    bars: List<ChartBar>,
    axisLabel: (Double) -> String,
    modifier: Modifier = Modifier,
    height: Dp = 210.dp,
    ceiling: Double? = null,
    ceilingLabel: String? = null,
) {
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val hair = MaterialTheme.colorScheme.outline
    val colors = ext
    val labelStyle = TextStyle(fontSize = 11.sp, color = muted, fontFamily = MaterialTheme.typography.bodySmall.fontFamily)
    val valueStyle = DataStyle.copy(fontSize = 10.5.sp, color = muted)
    Canvas(modifier.fillMaxWidth().height(height)) {
        if (bars.isEmpty()) return@Canvas
        val left = 34.dp.toPx()
        val bottom = 22.dp.toPx()
        val top = 14.dp.toPx()
        val plotH = size.height - bottom - top
        val rawMax = max(bars.maxOf { max(it.value, it.target ?: 0.0) }, ceiling ?: 0.0).coerceAtLeast(1.0)
        val step = niceStep(rawMax / 4)
        val max = ceil(rawMax / step) * step

        fun y(v: Double) = top + plotH * (1 - (v / max)).toFloat()
        var g = 0.0
        while (g <= max + 1e-9) {
            drawLine(hair, Offset(left, y(g)), Offset(size.width, y(g)), strokeWidth = if (g == 0.0) 1f else 0.6f)
            val t = measurer.measure(axisLabel(g), labelStyle)
            drawText(t, topLeft = Offset(left - 8.dp.toPx() - t.size.width, y(g) - t.size.height / 2))
            g += step
        }
        val bw = (size.width - left) / bars.size
        bars.forEachIndexed { i, bar ->
            val x = left + i * bw + bw * 0.18f
            val w = bw * 0.64f
            val h = (y(0.0) - y(bar.value)).coerceAtLeast(0f)
            val radius = CornerRadius(4.dp.toPx())
            when (bar.kind) {
                BarKind.PLANNED ->
                    if (h > 0) {
                        drawRoundRect(
                            muted,
                            Offset(x + 0.75f, y(bar.value)),
                            Size(w - 1.5f, h),
                            radius,
                            style = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))),
                        )
                    }
                else -> {
                    bar.target?.takeIf { it > bar.value }?.let { t ->
                        drawRoundRect(colors.barNow.copy(alpha = 0.2f), Offset(x, y(t)), Size(w, y(0.0) - y(t)), radius)
                    }
                    val c =
                        when (bar.kind) {
                            BarKind.NOW -> colors.barNow
                            BarKind.DOWN -> hair
                            else -> colors.barPast
                        }
                    drawRoundRect(c, Offset(x, y(bar.value)), Size(w, h), radius)
                }
            }
            if (bar.label != null) {
                val style = if (bar.kind == BarKind.NOW) valueStyle.copy(color = colors.barNow) else valueStyle
                val t = measurer.measure(bar.label, style)
                drawText(t, topLeft = Offset(x + w / 2 - t.size.width / 2, size.height - t.size.height))
            }
        }
        ceiling?.let { c ->
            drawLine(
                muted,
                Offset(left, y(c)),
                Offset(size.width, y(c)),
                strokeWidth = 1f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)),
            )
            ceilingLabel?.let {
                val t = measurer.measure(it, labelStyle)
                drawText(t, topLeft = Offset(size.width - t.size.width, y(c) - t.size.height - 2.dp.toPx()))
            }
        }
    }
}

private fun niceStep(raw: Double): Double {
    val steps = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 25.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0)
    return steps.firstOrNull { it >= raw } ?: raw
}

/** A small line over [values] with a dot on the last value. */
@Composable
fun Sparkline(
    values: List<Double>,
    color: Color,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
) {
    Canvas(modifier.fillMaxWidth().height(height)) {
        if (values.size < 2) return@Canvas
        val mn = values.min()
        val mx = values.max()
        val span = (mx - mn).takeIf { it > 0 } ?: 1.0
        val pad = 6.dp.toPx()

        fun pt(i: Int) =
            Offset(
                pad + i * (size.width - 2 * pad) / (values.size - 1),
                pad + (size.height - 2 * pad) * (1 - ((values[i] - mn) / span)).toFloat(),
            )
        val path = Path().apply { values.indices.forEach { i -> if (i == 0) moveTo(pt(i).x, pt(i).y) else lineTo(pt(i).x, pt(i).y) } }
        drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color, 3.5.dp.toPx(), pt(values.lastIndex))
    }
}

/** A small square in a zone's colour. */
@Composable
fun ZoneDot(
    color: Color,
    size: Dp = 8.dp,
) = Box(Modifier.size(size).clip(RoundedCornerShape(2.dp)).background(color))

/** The colour of [entry]'s chip: race, zone, or neutral for an unknown workout or an unplanned run. */
@Composable
fun entryColor(entry: DayEntry): Color =
    when {
        entry.race -> ext.race
        entry.zone != null -> ext.zone(entry.zone)
        entry.state == EntryState.UNPLANNED -> ext.zone(Zone.E)
        else -> ext.zoneRest
    }

/**
 * A workout chip: done = tinted with a check, planned = zone outline, missed = dashed and struck through,
 * unplanned run = tinted with no plan. [compact] drops the volume line.
 */
@Composable
fun WorkoutChip(
    entry: DayEntry,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    singleLine: Boolean = false,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val units = LocalUnits.current
    val zc = entryColor(entry)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(7.dp)
    val done = entry.state == EntryState.COMPLETED || entry.state == EntryState.UNPLANNED
    val missed = entry.state == EntryState.MISSED
    val dashed = colors.outline
    val volume =
        when {
            entry.activity?.distanceM != null && done -> units.distanceWithUnit(entry.activity.distanceM)
            entry.plannedDistanceM != null -> units.distanceWithUnit(entry.plannedDistanceM)
            entry.plannedTimeSec != null -> "${(entry.plannedTimeSec / 60).toInt()} min"
            else -> null
        }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .then(
                when {
                    missed ->
                        Modifier.drawBehind {
                            drawRoundRect(
                                dashed,
                                cornerRadius = CornerRadius(7.dp.toPx()),
                                style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))),
                            )
                        }
                    done -> Modifier.background(zc.copy(alpha = 0.16f))
                    else -> Modifier.border(1.dp, zc.copy(alpha = 0.6f), shape)
                },
            ).then(if (selected) Modifier.border(2.dp, colors.primary, shape) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 7.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
    ) {
        Box(Modifier.padding(top = if (singleLine) 0.dp else 5.dp)) { ZoneDot(if (missed) zc.copy(alpha = 0.45f) else zc, 7.dp) }
        val titleStyle =
            MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.sp,
                lineHeight = 15.sp,
                textDecoration = if (missed) TextDecoration.LineThrough else null,
            )
        if (singleLine) {
            Text(entry.title, Modifier.weight(1f), style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            volume?.let { Text(it, style = DataStyle.copy(fontSize = 11.sp), color = colors.onSurfaceVariant, maxLines = 1) }
        } else {
            Column(Modifier.weight(1f)) {
                Text(
                    entry.title,
                    style = titleStyle,
                    color = if (missed) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val meta = if (missed) "missed" else volume
                        meta?.let {
                            Text(
                                it,
                                style = DataStyle.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        if (done) Icon(AppIcons.Check, "done", Modifier.size(11.dp), tint = zc)
                    }
                }
            }
        }
    }
}

/** A legend swatch and label. */
@Composable
fun LegendItem(
    label: String,
    color: Color,
    dashed: Boolean = false,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (dashed) {
            Box(
                Modifier.size(11.dp).drawBehind {
                    drawRoundRect(
                        color,
                        cornerRadius = CornerRadius(2.dp.toPx()),
                        style = Stroke(1.3.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))),
                    )
                },
            )
        } else {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(color))
        }
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A thin progress bar. */
@Composable
fun ThinBar(
    fraction: Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(5.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

/** A labelled figure: a caps label above a medium-weight number. */
@Composable
fun MiniFigure(
    label: String,
    value: String,
    unit: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Cap(label)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp))
            unit?.let {
                Text(
                    " $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}
