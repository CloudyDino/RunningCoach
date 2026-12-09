package com.runningcoach.ui.components

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Whether the last pointer pressed was a touch or a pen rather than a mouse, on every platform: after a touch, until a
 * mouse moves again, hover tooltips stay off ([WithTooltip]), so a tap never leaves one over the page (G3).
 */
object PointerKind {
    private val last = mutableStateOf(false)

    val touch: State<Boolean> get() = last

    internal fun report(touch: Boolean) {
        if (last.value != touch) last.value = touch
    }
}

/**
 * Reports each pointer pressed, and each mouse moved, to [PointerKind] before anything under it handles it, consuming
 * nothing. Set on each shell's root and on the sheets that open over it.
 */
fun Modifier.watchPointerKind(): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val type = event.changes.firstOrNull()?.type ?: continue
                when {
                    event.type == PointerEventType.Press -> PointerKind.report(type != PointerType.Mouse)
                    event.type == PointerEventType.Move && type == PointerType.Mouse -> PointerKind.report(false)
                }
            }
        }
    }
