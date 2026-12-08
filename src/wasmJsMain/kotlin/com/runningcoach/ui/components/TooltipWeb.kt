package com.runningcoach.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * The browser has no desktop `TooltipArea`; Material's tooltip shows the same bubble by its anchor on hover. After a
 * touch ([PointerKind], shared), until a mouse moves again, tooltips stay off and any one showing closes, so a tap never
 * leaves one over the page (G3); what a tooltip says is also its control's accessible name.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
actual fun WithTooltip(
    text: String,
    content: @Composable () -> Unit,
) {
    val state = rememberTooltipState()
    val touch = PointerKind.touch.value
    LaunchedEffect(touch) { if (touch) state.dismiss() }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
        tooltip = { TooltipBubble(text) },
        state = state,
        enableUserInput = !touch,
        content = content,
    )
}
