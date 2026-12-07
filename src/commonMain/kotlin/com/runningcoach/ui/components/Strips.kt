package com.runningcoach.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.runningcoach.domain.Zone
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.StripSize
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.zone

/** The number of heights a profile block can take. */
private const val PROFILE_LEVELS = 7f

/** How tall [zone]'s block stands in a workout profile, from 1 (recovery) to [PROFILE_LEVELS] (repetition pace and faster). */
fun profileLevel(zone: Zone): Int =
    when (zone) {
        Zone.REST -> 1
        Zone.E -> 2
        Zone.M -> 3
        Zone.SUB_T -> 4
        Zone.T -> 5
        Zone.I -> 6
        Zone.R, Zone.STRIDE, Zone.HILL -> 7
    }

/**
 * A workout's steps as blocks as wide as their time and as tall as their zone is hard ([profileLevel]), each in its
 * zone's colour: [bars] are the steps' zones and seconds, in order. The calendar drawer and Today's card draw it.
 */
@Composable
fun WorkoutProfile(
    bars: List<Pair<Zone, Double>>,
    modifier: Modifier = Modifier,
    height: Dp = StripSize.profile,
) {
    val colors = bars.map { ext.zone(it.first) }
    val total = bars.sumOf { it.second }
    Canvas(modifier.fillMaxWidth().height(height)) {
        if (total <= 0) return@Canvas
        val gap = StripSize.profileGap.toPx()
        val radius = CornerRadius(StripSize.ribbonCorner.toPx())
        var x = 0f
        bars.forEachIndexed { i, (zone, seconds) ->
            val w = (size.width * seconds / total).toFloat()
            val h = size.height * profileLevel(zone) / PROFILE_LEVELS
            drawRoundRect(colors[i], Offset(x, size.height - h), Size((w - gap).coerceAtLeast(gap), h), radius)
            x += w
        }
    }
}

/** A label under a [PhaseRibbon]: its [text] under the [weeks] weeks from [first]. */
data class RibbonLabel(
    val text: String,
    val first: Int,
    val weeks: Int,
)

/**
 * A plan's weeks as a row of small segments, one per [segments] colour; [marker], a week index, gets a line through it
 * and [markerLabel] above it, and [labels] sit under the weeks they name.
 */
@Composable
fun PhaseRibbon(
    segments: List<Color>,
    modifier: Modifier = Modifier,
    marker: Int? = null,
    markerLabel: String? = null,
    labels: List<RibbonLabel> = emptyList(),
) {
    if (segments.isEmpty()) return
    val n = segments.size
    val line = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (marker != null && markerLabel != null) {
            WeekLayout(n, listOf(marker to 1), centred = true) {
                Text(markerLabel, style = DataStyles.tiny, color = line, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(
            Modifier.fillMaxWidth().drawWithContent {
                drawContent()
                if (marker != null) {
                    val gap = StripSize.ribbonGap.toPx()
                    val w = (size.width - gap * (n - 1)) / n
                    val x = marker * (w + gap) + w / 2
                    val reach = Spacing.xs.toPx()
                    drawLine(line, Offset(x, -reach), Offset(x, size.height + reach), StripSize.marker.toPx())
                }
            },
            horizontalArrangement = Arrangement.spacedBy(StripSize.ribbonGap),
        ) {
            segments.forEach { color ->
                Box(
                    Modifier
                        .weight(1f)
                        .height(StripSize.ribbon)
                        .clip(RoundedCornerShape(StripSize.ribbonCorner))
                        .background(color),
                )
            }
        }
        if (labels.isNotEmpty()) {
            WeekLayout(n, labels.map { it.first to it.weeks }, centred = false) {
                labels.forEach {
                    Text(it.text, style = MaterialTheme.typography.caption, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * Places each child over the weeks [spans] gives it (first week, number of weeks) of [n] equal weeks with the ribbon's
 * gap between them: at the first week's left edge and no wider than its weeks, or [centred] on them and kept inside.
 */
@Composable
private fun WeekLayout(
    n: Int,
    spans: List<Pair<Int, Int>>,
    centred: Boolean,
    content: @Composable () -> Unit,
) {
    Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val width = constraints.maxWidth
        val gap = StripSize.ribbonGap.toPx()
        val w = (width - gap * (n - 1)) / n
        val placeables =
            measurables.mapIndexed { i, m ->
                val (_, weeks) = spans[i]
                val max = if (centred) width else (weeks * w + (weeks - 1) * gap).toInt().coerceAtLeast(0)
                m.measure(Constraints(maxWidth = max))
            }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            placeables.forEachIndexed { i, p ->
                val (first, weeks) = spans[i]
                val left = first * (w + gap)
                val x = if (centred) left + (weeks * w + (weeks - 1) * gap) / 2 - p.width / 2f else left
                p.place(x.toInt().coerceIn(0, (width - p.width).coerceAtLeast(0)), 0)
            }
        }
    }
}

/**
 * A thin track with the share [bandStart] to [bandEnd] of it shaded in [bandColor] (a normal range) and a short
 * upright [marker] in [markerColor] at its share of the track, none when null.
 */
@Composable
fun RangeBar(
    bandStart: Float,
    bandEnd: Float,
    marker: Float?,
    bandColor: Color,
    markerColor: Color,
    modifier: Modifier = Modifier,
) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Canvas(modifier.fillMaxWidth().height(StripSize.rangeMarkerHeight)) {
        val h = StripSize.range.toPx()
        val top = (size.height - h) / 2
        val radius = CornerRadius(h / 2)
        drawRoundRect(track, Offset(0f, top), Size(size.width, h), radius)
        val from = bandStart.coerceIn(0f, 1f) * size.width
        val to = bandEnd.coerceIn(0f, 1f) * size.width
        if (to > from) drawRoundRect(bandColor, Offset(from, top), Size(to - from, h), radius)
        marker?.let { m ->
            val mw = StripSize.rangeMarkerWidth.toPx()
            val x = (m.coerceIn(0f, 1f) * size.width - mw / 2).coerceIn(0f, size.width - mw)
            drawRoundRect(markerColor, Offset(x, 0f), Size(mw, size.height), CornerRadius(mw / 2))
        }
    }
}
