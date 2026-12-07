package com.runningcoach.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable

/** The browser has no desktop `TooltipArea`; Material's tooltip shows the same bubble by its anchor on hover or long press. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
actual fun WithTooltip(
    text: String,
    content: @Composable () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
        tooltip = { TooltipBubble(text) },
        state = rememberTooltipState(),
        content = content,
    )
}
