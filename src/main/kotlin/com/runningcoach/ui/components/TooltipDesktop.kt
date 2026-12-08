package com.runningcoach.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

private const val TOOLTIP_DELAY_MS = 400
private val TooltipCursorOffset = DpOffset(8.dp, 16.dp)

/**
 * Desktop shows the tooltip beside the resting pointer after a short delay; after a touch ([PointerKind]), until a mouse
 * moves again, it shows nothing, as in the browser.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
actual fun WithTooltip(
    text: String,
    content: @Composable () -> Unit,
) {
    TooltipArea(
        tooltip = { if (!PointerKind.touch.value) TooltipBubble(text) },
        delayMillis = TOOLTIP_DELAY_MS,
        tooltipPlacement = TooltipPlacement.CursorPoint(offset = TooltipCursorOffset),
        content = content,
    )
}
