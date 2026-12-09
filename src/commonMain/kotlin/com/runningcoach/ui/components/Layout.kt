package com.runningcoach.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.runningcoach.ui.theme.Spacing

/**
 * Panes side by side, one per [weights] entry, or stacked full width when [stack]. [pane] draws pane `index` in the
 * modifier it is given. With [equalHeight] side-by-side panes share the tallest one's height; [firstWidth] fixes the
 * first pane's width instead of weighting it.
 */
@Composable
fun Panes(
    stack: Boolean,
    weights: List<Float>,
    modifier: Modifier = Modifier,
    gap: Dp = Spacing.section,
    stackedGap: Dp = gap,
    equalHeight: Boolean = false,
    firstWidth: Dp? = null,
    pane: @Composable (index: Int, modifier: Modifier) -> Unit,
) {
    if (stack) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(stackedGap)) {
            weights.indices.forEach { pane(it, Modifier.fillMaxWidth()) }
        }
    } else {
        Row(
            modifier.fillMaxWidth().then(if (equalHeight) Modifier.height(IntrinsicSize.Min) else Modifier),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            weights.forEachIndexed { i, w ->
                val width = if (i == 0 && firstWidth != null) Modifier.width(firstWidth) else Modifier.weight(w)
                pane(i, width.then(if (equalHeight) Modifier.fillMaxHeight() else Modifier))
            }
        }
    }
}

/** Two panes weighted [a]:[b], or stacked when [stack]; see [Panes]. */
@Composable
fun Split(
    stack: Boolean,
    a: Float,
    b: Float,
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
    gap: Dp = Spacing.section,
    stackedGap: Dp = gap,
    equalHeight: Boolean = true,
    firstWidth: Dp? = null,
) = Panes(stack, listOf(a, b), gap = gap, stackedGap = stackedGap, equalHeight = equalHeight, firstWidth = firstWidth) { i, m ->
    Box(m) { if (i == 0) first() else second() }
}

/**
 * What a text [Input] inside [Labelled] is announced as: its [label], after any enclosing one's (as "Away, First day"),
 * and the [error] shown under it, or else its [help].
 */
internal class FieldLabel(
    val label: String,
    val error: String?,
    val help: String?,
) {
    /** The input's accessible name: the label, then the error or help it would otherwise only show. */
    val spoken: String get() = listOfNotNull(label.takeIf { it.isNotEmpty() }, error ?: help).joinToString(", ")
}

/** The [FieldLabel] of the innermost [Labelled] around an input. */
internal val LocalFieldLabel = compositionLocalOf<FieldLabel?> { null }

/**
 * [content] under a small label, with [error], or else [help], below it. A text [Input] in [content] takes the label as
 * its accessible name and the error or help as part of it, so they are read with the field and not only near it.
 */
@Composable
fun Labelled(
    label: String,
    modifier: Modifier = Modifier,
    error: String? = null,
    help: String? = null,
    content: @Composable () -> Unit,
) {
    val outer = LocalFieldLabel.current
    val field =
        FieldLabel(
            listOfNotNull(outer?.label?.takeIf { it.isNotEmpty() }, label.takeIf { it.isNotEmpty() }).joinToString(", "),
            error ?: outer?.error,
            help ?: outer?.help,
        )
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        if (label.isNotEmpty()) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CompositionLocalProvider(LocalFieldLabel provides field) { content() }
        when {
            error != null -> ErrorText(error)
            help != null -> Muted(help)
        }
    }
}
