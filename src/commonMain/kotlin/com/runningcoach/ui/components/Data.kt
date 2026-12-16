package com.runningcoach.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.MISSING
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Hatch
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.SPAN_TINT_ALPHA
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.chipTitle
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.figure
import com.runningcoach.ui.windowClass
import kotlin.math.ceil
import kotlin.math.max

enum class BarKind { PAST, NOW, PLANNED }

/**
 * One bar; [label] is printed under it, [target] (NOW only) draws a soft cap up to the planned value, and [color]
 * overrides the PAST/NOW fill, for example with a plan phase's colour. [outline] draws a dashed outline up to a value
 * the bar is compared with, the filled bar then narrower inside it; a [hatched] bar is striped in the away hatch instead
 * of filled, a short stub when its value is zero. A [stack] of parts, bottom up, is drawn in the chart's stack colours
 * instead of one fill, a PAST bar's a little lighter than this week's.
 */
data class ChartBar(
    val label: String?,
    val value: Double,
    val kind: BarKind,
    val target: Double? = null,
    val color: Color? = null,
    val outline: Double? = null,
    val hatched: Boolean = false,
    val stack: List<Double>? = null,
)

/** How strongly a past week's stacked parts are drawn, so this week's stand out. */
private const val PAST_STACK_ALPHA = 0.85f

/** How far a compared bar sits inside its outline, as a share of the outline's width on each side. */
private const val COMPARED_INSET = 0.2f

/** The chart's left margin, where the axis labels sit; bars share the width right of it. */
private val AxisWidth = 34.dp

/**
 * Vertical bars on a light grid; PLANNED bars are dashed outlines; [ceiling] draws a dashed limit line. [onBarClick]
 * makes bars clickable, and the [selected] bar is outlined in the primary colour. A bar's [ChartBar.stack] parts take
 * [stackColors] in order.
 */
@Composable
fun BarChart(
    bars: List<ChartBar>,
    axisLabel: (Double) -> String,
    modifier: Modifier = Modifier,
    height: Dp = 210.dp,
    ceiling: Double? = null,
    ceilingLabel: String? = null,
    selected: Int? = null,
    onBarClick: ((Int) -> Unit)? = null,
    stackColors: List<Color> = emptyList(),
) {
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val hair = MaterialTheme.colorScheme.outline
    val colors = ext
    val labelStyle = MaterialTheme.typography.caption.copy(color = muted, lineHeight = TextUnit.Unspecified)
    val valueStyle = DataStyles.tiny.copy(color = muted)
    val selectedColor = MaterialTheme.colorScheme.primary
    // On a phone, value labels that would meet are thinned out, counting back from the last bar.
    val thin = windowClass.phone
    val click =
        if (onBarClick == null) {
            Modifier
        } else {
            Modifier.pointerInput(bars.size, onBarClick) {
                detectTapGestures { tap ->
                    val left = AxisWidth.toPx()
                    val i = ((tap.x - left) / ((size.width - left) / bars.size)).toInt()
                    if (tap.x >= left && i in bars.indices) onBarClick(i)
                }
            }
        }
    Canvas(modifier.fillMaxWidth().height(height).then(click)) {
        if (bars.isEmpty()) return@Canvas
        val left = AxisWidth.toPx()
        val bottom = Spacing.wide.toPx()
        val top = Spacing.xl.toPx()
        val plotH = size.height - bottom - top
        val rawMax = max(bars.maxOf { maxOf(it.value, it.target ?: 0.0, it.outline ?: 0.0) }, ceiling ?: 0.0).coerceAtLeast(1.0)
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
        val labelStep =
            if (thin) {
                val widest = bars.maxOf { bar -> bar.label?.let { measurer.measure(it, valueStyle).size.width } ?: 0 }
                ceil((widest + Spacing.xs.toPx()) / bw).toInt().coerceAtLeast(1)
            } else {
                1
            }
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
                            style = Stroke(PlannedStroke.toPx(), pathEffect = PathEffect.dashPathEffect(PlannedDash)),
                        )
                    }
                else -> {
                    bar.target?.takeIf { it > bar.value }?.let { t ->
                        drawRoundRect(colors.barNow.copy(alpha = 0.2f), Offset(x, y(t)), Size(w, y(0.0) - y(t)), radius)
                    }
                    val c = bar.color ?: if (bar.kind == BarKind.NOW) colors.barNow else colors.barPast
                    val outline = bar.outline
                    if (outline != null && outline > 0) {
                        drawRoundRect(
                            muted,
                            Offset(x + PlannedStroke.toPx() / 2, y(outline)),
                            Size(w - PlannedStroke.toPx(), y(0.0) - y(outline)),
                            radius,
                            style = Stroke(PlannedStroke.toPx(), pathEffect = PathEffect.dashPathEffect(PlannedDash)),
                        )
                    }
                    val inset = if (outline != null) w * COMPARED_INSET else 0f
                    val fill = Rect(Offset(x + inset, y(bar.value)), Size(w - 2 * inset, h))
                    val stack = bar.stack
                    if (bar.hatched) {
                        hatchedBar(
                            fill,
                            colors.spanHoliday,
                            colors.spanHatch,
                        )
                    } else if (stack != null) {
                        stackedBar(fill, stack.map { (y(0.0) - y(it)).coerceAtLeast(0f) }, stackColors, radius, bar.kind == BarKind.NOW)
                    } else {
                        drawRoundRect(c, fill.topLeft, fill.size, radius)
                    }
                }
            }
            if (i == selected) {
                drawRoundRect(selectedColor, Offset(x, y(bar.value)), Size(w, h), radius, style = Stroke(SelectedBorder.toPx()))
            }
            if (bar.label != null && (bar.kind == BarKind.NOW || (bars.size - 1 - i) % labelStep == 0)) {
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
                strokeWidth = LimitStroke.toPx(),
                pathEffect = PathEffect.dashPathEffect(LimitDash),
            )
            ceilingLabel?.let {
                val t = measurer.measure(it, labelStyle)
                drawText(t, topLeft = Offset(size.width - t.size.width, y(c) - t.size.height - 2.dp.toPx()))
            }
        }
    }
}

/**
 * [parts] (heights in px, bottom up) stacked in [fill], each in its [colors] entry, a past week's a little lighter: each
 * part is its slice of the whole rounded bar, so only the bar's own ends are rounded.
 */
private fun DrawScope.stackedBar(
    fill: Rect,
    parts: List<Float>,
    colors: List<Color>,
    radius: CornerRadius,
    now: Boolean,
) {
    val whole = Rect(fill.left, fill.bottom - parts.sum(), fill.right, fill.bottom)
    var bottom = fill.bottom
    parts.forEachIndexed { i, h ->
        if (h <= 0f) return@forEachIndexed
        val c = (colors.getOrNull(i) ?: colors.lastOrNull() ?: return).let { if (now) it else it.copy(alpha = PAST_STACK_ALPHA) }
        clipRect(whole.left, bottom - h, whole.right, bottom) { drawRoundRect(c, whole.topLeft, whole.size, radius) }
        bottom -= h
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

/** How a [WorkoutChip] is drawn: tinted with a check (done), outlined (planned), or dashed and struck through (missed). */
enum class ChipLook { DONE, PLANNED, MISSED }

private val ChipCorner = 7.dp
internal val ChipShape = RoundedCornerShape(ChipCorner)
private val ChipPaddingH = 7.dp
private val ChipPaddingV = 4.dp
private val ChipDot = 7.dp
private val SelectedBorder = 2.dp

/**
 * A chip's frame: clipped to [shape] over [fill], a [SelectedBorder] in [selectedColor] when [selected], clickable when
 * [onClick] is given, and the chip padding. A clickable chip tells assistive technology whether it is [selected] and,
 * when given, reads as [description] in place of its visible text.
 */
private fun Modifier.chipFrame(
    shape: Shape,
    fill: Modifier,
    selected: Boolean,
    selectedColor: Color,
    onClick: (() -> Unit)?,
    description: String? = null,
    enabled: Boolean = true,
): Modifier =
    clip(shape)
        .then(fill)
        .then(if (selected) Modifier.border(SelectedBorder, selectedColor, shape) else Modifier)
        .then(
            if (onClick != null) {
                Modifier.clickable(role = Role.Button, enabled = enabled, onClick = onClick).semantics {
                    description?.let { contentDescription = it }
                    this.selected = selected
                }
            } else {
                Modifier
            },
        ).padding(horizontal = ChipPaddingH, vertical = ChipPaddingV)

/**
 * A workout chip in [color]: [look] sets how it is drawn; [meta] is the line under the title, or beside it when
 * [singleLine]; [compact] drops that line. A done workout that ran [offTarget] (its pace miss in words) shows a warning
 * triangle after that line, so the miss never rests on colour alone. A clickable chip is outlined in [color] under the
 * pointer, and reads as [description] when given, which should say in words what [look] shows. Callers size it with
 * [modifier].
 */
@Composable
fun WorkoutChip(
    title: String,
    meta: String?,
    color: Color,
    look: ChipLook,
    modifier: Modifier = Modifier,
    offTarget: String? = null,
    compact: Boolean = false,
    singleLine: Boolean = false,
    selected: Boolean = false,
    description: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val missed = look == ChipLook.MISSED
    val warning: @Composable () -> Unit = {
        offTarget?.let { Icon(AppIcons.Warning, "Off target: $it", Modifier.size(IconSize.small), tint = ext.attentionText) }
    }
    val dashed = colors.outline
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hover = if (hovered && onClick != null && enabled) Modifier.border(1.dp, color, ChipShape) else Modifier
    val fill =
        when (look) {
            ChipLook.MISSED ->
                Modifier.drawBehind {
                    drawRoundRect(
                        dashed,
                        cornerRadius = CornerRadius(ChipCorner.toPx()),
                        style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))),
                    )
                }
            ChipLook.DONE -> Modifier.background(color.copy(alpha = 0.16f))
            ChipLook.PLANNED -> Modifier.border(1.dp, color.copy(alpha = 0.6f), ChipShape)
        }
    Row(
        modifier.hoverable(interaction).chipFrame(ChipShape, fill.then(hover), selected, colors.primary, onClick, description, enabled),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
    ) {
        Box(Modifier.padding(top = if (singleLine) 0.dp else 5.dp)) { ZoneDot(if (missed) color.copy(alpha = 0.45f) else color, ChipDot) }
        val titleStyle = MaterialTheme.typography.chipTitle.copy(textDecoration = if (missed) TextDecoration.LineThrough else null)
        if (singleLine) {
            Text(
                title,
                if (meta != null) Modifier.weight(1f) else Modifier,
                style = titleStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            meta?.let {
                Text(
                    it,
                    style = DataStyles.small,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            warning()
        } else {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = titleStyle,
                    color = if (missed) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        // The figure shortens first, so a narrow chip keeps its check and any off-target triangle.
                        meta?.let {
                            Text(
                                it,
                                Modifier.weight(1f, fill = false),
                                style = DataStyles.tiny,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (look == ChipLook.DONE) Icon(AppIcons.Check, "done", Modifier.size(11.dp), tint = color)
                        warning()
                    }
                }
            }
        }
    }
}

/**
 * One day's piece of a multi-day span bar tinted in [color]: its corners are rounded only where the span [starts] or
 * [ends], so the pieces of one span read as one bar; [label] names it on the pieces that carry it. A [light] bar takes
 * the lighter tint and a [hatched] one is striped, both theme roles. A clickable piece reads as [description], so the
 * pieces without a label are named too.
 */
@Composable
fun SpanBar(
    label: String?,
    color: Color,
    starts: Boolean,
    ends: Boolean,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    light: Boolean = false,
    hatched: Boolean = false,
    description: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val start = if (starts) ChipCorner else 0.dp
    val end = if (ends) ChipCorner else 0.dp
    val shape = RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end)
    val tint = color.copy(alpha = if (light) ext.spanLightAlpha else SPAN_TINT_ALPHA)
    val hatch = ext.spanHatch
    Text(
        label.orEmpty(),
        modifier.chipFrame(
            shape,
            Modifier.background(tint).then(if (hatched) Modifier.drawBehind { stripes(hatch) } else Modifier),
            selected,
            MaterialTheme.colorScheme.primary,
            onClick,
            description,
            enabled,
        ),
        style = MaterialTheme.typography.chipTitle,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * A hatched bar over [area]: the away tint of [tint] striped in [hatch], as an away period's span bar is; a bar with no
 * height stands [Hatch.stub] tall, so an away week with nothing planned still shows.
 */
private fun DrawScope.hatchedBar(
    area: Rect,
    tint: Color,
    hatch: Color,
) {
    val stub = Hatch.stub.toPx()
    val bar = if (area.height >= stub) area else Rect(Offset(area.left, area.bottom - stub), Size(area.width, stub))
    drawRect(tint.copy(alpha = SPAN_TINT_ALPHA), bar.topLeft, bar.size)
    clipRect(bar.left, bar.top, bar.right, bar.bottom) {
        translate(bar.left, bar.top) { stripes(hatch, bar.size) }
    }
}

/** Diagonal [color] stripes across the whole area, [Hatch.spacing] apart. */
private fun DrawScope.stripes(
    color: Color,
    area: Size = size,
) {
    val step = Hatch.spacing.toPx()
    var x = -area.height
    while (x < area.width) {
        drawLine(color, Offset(x, area.height), Offset(x + area.height, 0f), Hatch.stroke.toPx())
        x += step
    }
}

/** How a [DataTable] cell is drawn. */
enum class CellKind {
    /** Body text. */
    TEXT,

    /** Muted body text, such as a date. */
    LABEL,

    /** Muted small text. */
    CAPTION,

    /** A right-aligned monospaced figure. */
    NUMERIC,

    /** A tag, or nothing when the cell is empty. */
    TAG,
}

/** A [DataTable] column: its head, how its cells are drawn, and either a [weight], a fixed [width] or neither (wrap). */
data class TableColumn(
    val title: String,
    val kind: CellKind = CellKind.TEXT,
    val weight: Float? = null,
    val width: Dp? = null,
)

/** How strongly a hovered table row takes the variant surface. */
private const val ROW_HOVER_ALPHA = 0.45f

/**
 * Rows of cells under [columns]' heads (when [header]); hairlines under the head and every row when [hairlines].
 * [leading] draws before each row's cells; [onRowClick] makes rows clickable. A row under the pointer is tinted. As a
 * [list], for a phone, each row is two lines instead ([TableList]).
 */
@Composable
fun DataTable(
    columns: List<TableColumn>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier,
    header: Boolean = true,
    hairlines: Boolean = true,
    columnGap: Dp = Spacing.m,
    headerGap: Dp = Spacing.m,
    rowPadding: Dp = Spacing.m,
    leading: (@Composable (row: Int) -> Unit)? = null,
    onRowClick: ((row: Int) -> Unit)? = null,
    list: Boolean = false,
) {
    if (list) {
        TableList(columns, rows, modifier, hairlines, leading, onRowClick)
        return
    }
    val colors = MaterialTheme.colorScheme

    @Composable
    fun RowScope.cells(
        texts: List<String>,
        head: Boolean,
    ) {
        columns.forEachIndexed { i, column ->
            val size =
                when {
                    column.weight != null -> Modifier.weight(column.weight)
                    column.width != null -> Modifier.width(column.width)
                    else -> Modifier
                }
            val text = texts.getOrElse(i) { "" }
            Box(size, contentAlignment = if (column.kind == CellKind.NUMERIC) Alignment.CenterEnd else Alignment.CenterStart) {
                when {
                    head -> if (text.isNotEmpty()) Cap(text)
                    column.kind == CellKind.TAG -> if (text.isNotEmpty()) Tag(text, Tone.PRIMARY)
                    else ->
                        Text(
                            text,
                            style =
                                when (column.kind) {
                                    CellKind.NUMERIC -> DataStyles.table
                                    CellKind.CAPTION -> MaterialTheme.typography.bodySmall
                                    else -> MaterialTheme.typography.bodyMedium
                                },
                            color =
                                if (column.kind == CellKind.LABEL ||
                                    column.kind == CellKind.CAPTION
                                ) {
                                    colors.onSurfaceVariant
                                } else {
                                    colors.onSurface
                                },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                }
            }
        }
    }
    Column(modifier) {
        if (header) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(columnGap)) {
                cells(columns.map { it.title }, head = true)
            }
            if (hairlines) Hairline(Modifier.padding(top = headerGap))
        }
        rows.forEachIndexed { r, texts ->
            val hover = remember { MutableInteractionSource() }
            val hovered by hover.collectIsHoveredAsState()
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (hovered) colors.surfaceVariant.copy(alpha = ROW_HOVER_ALPHA) else Color.Transparent)
                    .hoverable(hover)
                    .then(if (onRowClick != null) Modifier.clickable(role = Role.Button) { onRowClick(r) } else Modifier)
                    .padding(vertical = if (leading != null) 0.dp else rowPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(columnGap),
            ) {
                leading?.invoke(r)
                cells(texts, head = false)
            }
            if (hairlines) Hairline()
        }
    }
}

/**
 * A [DataTable] as a list (PLAN §3, D1, P2): each row's first text cell on its first line, with its tags, and the other
 * cells but missing ones joined by " · " in a muted second line, so no cell is cut to fit a column; no heads. A clickable row is at least
 * [TouchTarget.min] tall.
 */
@Composable
private fun TableList(
    columns: List<TableColumn>,
    rows: List<List<String>>,
    modifier: Modifier,
    hairlines: Boolean,
    leading: (@Composable (row: Int) -> Unit)?,
    onRowClick: ((row: Int) -> Unit)?,
) {
    val title = columns.indexOfFirst { it.kind == CellKind.TEXT }.takeIf { it >= 0 } ?: 0
    Column(modifier) {
        rows.forEachIndexed { r, texts ->
            val cell = { i: Int -> texts.getOrElse(i) { "" } }
            val tags = columns.indices.filter { columns[it].kind == CellKind.TAG && cell(it).isNotEmpty() }
            // A missing figure ("–") has no column head to explain it here, so it is left out.
            val details =
                columns.indices
                    .filter { it != title && columns[it].kind != CellKind.TAG }
                    .map(cell)
                    .filter { it.isNotEmpty() && it != MISSING }
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (onRowClick != null) {
                            Modifier.heightIn(min = TouchTarget.min).clickable(role = Role.Button) { onRowClick(r) }
                        } else {
                            Modifier
                        },
                    ).padding(vertical = Spacing.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                leading?.invoke(r)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                        Text(
                            cell(title),
                            Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        tags.forEach { Tag(cell(it), Tone.PRIMARY) }
                    }
                    if (details.isNotEmpty()) {
                        Text(
                            details.joinToString(" · "),
                            style = DataStyles.table,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (hairlines) Hairline()
        }
    }
}

/**
 * How a legend item marks its series: a filled swatch, a dashed box (planned bars), a dashed line (a limit) or a hatched
 * swatch (away weeks).
 */
enum class LegendMark { SWATCH, DASHED_BOX, DASHED_LINE, HATCHED }

/** A hatched legend swatch's size. */
private val LegendSwatch = Spacing.ml

/** A limit line's dash intervals (px) and stroke: the weekly chart's ceiling and its legend mark. */
private val LimitDash = floatArrayOf(8f, 8f)
private val LimitStroke = 1.dp

/** A planned bar's outline dash intervals (px) and stroke, and its legend mark's. */
private val PlannedDash = floatArrayOf(8f, 6f)
private val PlannedStroke = 1.2.dp

/** A legend [mark] in [color] and its label. */
@Composable
fun LegendItem(
    label: String,
    color: Color,
    mark: LegendMark = LegendMark.SWATCH,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        when (mark) {
            LegendMark.SWATCH -> Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(color))
            LegendMark.DASHED_BOX ->
                Box(
                    Modifier.size(11.dp).drawBehind {
                        drawRoundRect(
                            color,
                            cornerRadius = CornerRadius(2.dp.toPx()),
                            style = Stroke(PlannedStroke.toPx(), pathEffect = PathEffect.dashPathEffect(PlannedDash)),
                        )
                    },
                )
            LegendMark.DASHED_LINE ->
                Box(
                    // Wide enough to show the line's dash and gap.
                    Modifier.size(width = 20.dp, height = 11.dp).drawBehind {
                        drawLine(
                            color,
                            Offset(0f, center.y),
                            Offset(size.width, center.y),
                            LimitStroke.toPx(),
                            pathEffect = PathEffect.dashPathEffect(LimitDash),
                        )
                    },
                )
            LegendMark.HATCHED -> {
                val hatch = ext.spanHatch
                Box(
                    Modifier
                        .size(LegendSwatch)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(color.copy(alpha = SPAN_TINT_ALPHA))
                        .drawBehind { stripes(hatch) },
                )
            }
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
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Cap(label)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, style = MaterialTheme.typography.figure)
            unit?.let {
                Text(
                    " $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Spacing.xxs),
                )
            }
        }
    }
}

/** A workout chip's [title] and the zone [color] it is drawn in. */
data class ChipSpec(
    val title: String,
    val color: Color,
)

/**
 * A change of workouts as chips: [removed] struck through, an arrow, then [added]; [emptyText] in their place when the
 * change adds nothing, as for a day the athlete is away. At most [limit] chips a side, the rest counted.
 */
@Composable
fun WorkoutChange(
    removed: List<ChipSpec>,
    added: List<ChipSpec>,
    modifier: Modifier = Modifier,
    emptyText: String = "nothing",
    limit: Int = Int.MAX_VALUE,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val chips = @Composable { list: List<ChipSpec>, look: ChipLook ->
            list.take(limit).forEach { WorkoutChip(it.title, null, it.color, look, singleLine = true) }
            if (list.size > limit) Text("+${list.size - limit} more", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        chips(removed, ChipLook.MISSED)
        Text("→", style = MaterialTheme.typography.bodyMedium, color = muted)
        if (added.isEmpty()) Text(emptyText, style = MaterialTheme.typography.bodySmall, color = muted) else chips(added, ChipLook.PLANNED)
    }
}
