package com.runningcoach.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

/**
 * The browser has no desktop `TooltipArea`; Material's tooltip shows the same bubble by its anchor on hover. After a
 * touch, until a mouse moves again, tooltips stay off and any one showing closes, so a tap never leaves one over the
 * page (G3); what a tooltip says is also its control's accessible name.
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

/** Whether the last pointer the page saw was a touch or a pen rather than a mouse. */
private object PointerKind {
    private val last = mutableStateOf(false)
    private var watching = false

    val touch: State<Boolean>
        get() {
            if (!watching) {
                watching = true
                watchPointers { last.value = it }
            }
            return last
        }
}

/** Calls [onTouch] with whether each pointer pressed, or a mouse moved, is a touch, before the page handles it. */
private fun watchPointers(onTouch: (Boolean) -> Unit): Unit =
    js(
        """
        {
            window.addEventListener('pointerdown', (e) => onTouch(e.pointerType !== 'mouse'), true);
            window.addEventListener('pointermove', (e) => { if (e.pointerType === 'mouse') onTouch(false); }, true);
        }
        """,
    )
