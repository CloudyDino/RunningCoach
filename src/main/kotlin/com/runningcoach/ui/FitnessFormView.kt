package com.runningcoach.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.theme.FitnessSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.formFigure

/** How strongly a zone tints its pill, and how strongly the zone scale draws the zones today's form is not in. */
private const val ZONE_PILL_ALPHA = 0.16f
private const val SCALE_OTHER_ALPHA = 0.38f

/** A form zone's bright colour, for the zone scale and its pill. */
@Composable
private fun formZoneFill(zone: FormZone): Color =
    when (zone) {
        FormZone.TRANSITION -> ext.attention
        FormZone.FRESH -> ext.data1
        FormZone.GREY -> MaterialTheme.colorScheme.onSurfaceVariant
        FormZone.OPTIMAL -> ext.success
        FormZone.HIGH_RISK -> MaterialTheme.colorScheme.error
    }

/** A form zone's colour as words, which stays legible on the light surfaces. */
@Composable
private fun formZoneText(zone: FormZone): Color =
    when (zone) {
        FormZone.TRANSITION -> ext.attentionText
        FormZone.FRESH -> ext.figure
        FormZone.GREY -> MaterialTheme.colorScheme.onSurfaceVariant
        FormZone.OPTIMAL -> ext.successText
        FormZone.HIGH_RISK -> MaterialTheme.colorScheme.error
    }

/**
 * [current]'s form as the headline with its zone's pill, its fitness and fatigue in their lines' colours, then the zone
 * scale with today's form and the last projected day of [view]'s.
 */
@Composable
internal fun FormBlock(
    view: FitnessView,
    current: FitnessDay,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Cap("Form")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                Text(formFigure(current.form), style = MaterialTheme.typography.formFigure, maxLines = 1)
                ZonePill(FormZone.of(current.form))
            }
            FitnessFatigueLine(current)
        }
        FormScale(current.form, view.projected.lastOrNull())
    }
}

/** [zone]'s name on a pill tinted by it. */
@Composable
private fun ZonePill(zone: FormZone) {
    val fill = if (zone == FormZone.GREY) MaterialTheme.colorScheme.surfaceVariant else formZoneFill(zone).copy(alpha = ZONE_PILL_ALPHA)
    Text(
        zone.label,
        Modifier.clip(CircleShape).background(fill).padding(horizontal = Spacing.m, vertical = Spacing.xxs),
        style = MaterialTheme.typography.caption,
        color = formZoneText(zone),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** [day]'s fitness and fatigue ([fitnessFatigueText]), each figure in its line's colour, under the form they make. */
@Composable
private fun FitnessFatigueLine(day: FitnessDay) {
    val colors = FitnessSeries.entries.associateWith { fitnessTextColor(it) }
    val text =
        buildAnnotatedString {
            FitnessSeries.entries.forEachIndexed { i, series ->
                if (i > 0) append(" · ")
                append("${series.label} ")
                withStyle(SpanStyle(color = colors.getValue(series))) { append(fitnessFigure(series.value(day))) }
            }
        }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * intervals.icu's form zones as one bar across [FORM_SCALE], each as wide as its share and named under it, the zone
 * [form] is in drawn fully; a solid marker at [form] and a hollow one at the [projected] day's, with its date and form.
 */
@Composable
private fun FormScale(
    form: Double,
    projected: FitnessDay?,
) {
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val ink = MaterialTheme.colorScheme.onSurface
    val ground = MaterialTheme.colorScheme.surface
    val style = MaterialTheme.typography.caption.copy(color = muted, lineHeight = TextUnit.Unspecified)
    val fills = FormZone.entries.associateWith { formZoneFill(it) }
    val words = FormZone.entries.associateWith { formZoneText(it) }
    val zone = FormZone.of(form)
    Canvas(Modifier.fillMaxWidth().height(FitnessSize.scale)) {
        val width = size.width
        val bar = FitnessSize.scaleBar.toPx()
        val radius = FitnessSize.scaleMarker.toPx() / 2
        val gap = FitnessSize.scaleGap.toPx()
        val caption = projected?.let { measurer.measure("${it.date.format(Dates.dayMonth)} · Form ${formFigure(it.form)}", style) }
        val barTop = (caption?.size?.height ?: 0) + Spacing.s.toPx()
        val barY = barTop + bar / 2

        fun x(value: Double) = (width * formScalePosition(value)).coerceIn(radius, width - radius)
        var labelEnd = 0f
        formScaleZones.forEachIndexed { i, (each, range) ->
            val x0 = width * formScalePosition(range.start) + if (i == 0) 0f else gap / 2
            val x1 = width * formScalePosition(range.endInclusive) - if (i == formScaleZones.lastIndex) 0f else gap / 2
            val fill = fills.getValue(each)
            drawRoundRect(
                if (each == zone) fill else fill.copy(alpha = SCALE_OTHER_ALPHA),
                Offset(x0, barTop),
                Size(x1 - x0, bar),
                CornerRadius(gap),
            )
            val name = measurer.measure(each.label, if (each == zone) style.copy(color = words.getValue(each)) else style)
            val nameX = ((x0 + x1 - name.size.width) / 2).coerceIn(0f, width - name.size.width)
            if (nameX >= labelEnd) {
                drawText(name, topLeft = Offset(nameX, barTop + bar + Spacing.s.toPx()))
                labelEnd = nameX + name.size.width + Spacing.xs.toPx()
            }
        }
        if (projected != null && caption != null) {
            val px = x(projected.form)
            drawCircle(ground, radius, Offset(px, barY))
            drawCircle(ink, radius - SeriesStroke.toPx() / 2, Offset(px, barY), style = Stroke(SeriesStroke.toPx()))
            drawText(caption, topLeft = Offset((px - caption.size.width / 2).coerceIn(0f, width - caption.size.width), 0f))
        }
        val tx = x(form)
        drawCircle(ground, radius + SeriesStroke.toPx(), Offset(tx, barY))
        drawCircle(ink, radius, Offset(tx, barY))
    }
}
