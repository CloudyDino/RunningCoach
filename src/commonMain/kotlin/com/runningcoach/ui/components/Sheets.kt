package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.PhoneFrameSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.windowClass

/**
 * A modal sheet rising from the bottom of the window, for phones: a handle, then [content], scrolling when taller than
 * the window allows. A tap on the scrim outside it, Back or Esc calls [onDismiss]; a tap anywhere on the sheet, on text
 * or between its fields, never does. While it shows, the app's shortcuts are off.
 */
@Composable
fun BottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DialogShown()
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val insets = LocalScreenInsets.current
        BoxWithConstraints(Modifier.fillMaxSize().watchPointerKind(), contentAlignment = Alignment.BottomCenter) {
            // The scrim is the sheet's sibling behind it, never its ancestor, so a tap that lands on the sheet stays
            // there. Back and Esc dismiss for assistive technology, so the scrim adds nothing to the semantics.
            Box(
                Modifier
                    .matchParentSize()
                    .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss)
                    .clearAndSetSemantics {},
            )
            val shape = RoundedCornerShape(topStart = PhoneFrameSize.sheetCorner, topEnd = PhoneFrameSize.sheetCorner)
            Surface(
                modifier
                    .widthIn(max = PhoneFrameSize.sheetWidth)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * PhoneFrameSize.SHEET_HEIGHT_FRACTION)
                    // Taps on the sheet's own space go nowhere, rather than through to the scrim.
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } },
                shape = shape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(Strokes.hairline, MaterialTheme.colorScheme.outline),
                shadowElevation = Elevation.overlay,
            ) {
                Column(
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(start = PhoneSpacing.page, end = PhoneSpacing.page, bottom = PhoneSpacing.page + insets.bottom),
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(top = Spacing.m, bottom = Spacing.l)
                            .size(PhoneFrameSize.handleWidth, PhoneFrameSize.handleHeight)
                            .clip(CircleShape)
                            .background(ext.faint)
                            .clearAndSetSemantics {},
                    )
                    content()
                }
            }
        }
    }
}

/**
 * A modal that adapts to the window (PLAN §3): at desktop widths [dialog] in a dialog, as before; in a phone frame
 * ([WindowClass.compact]) a full-screen sheet with ✕ and [title] at its top, [content] scrolling under them and
 * [actions] stacked full width in a bar pinned at its foot, so each stays in view. Every way out but an action, ✕, Back
 * or Esc, calls [onDismiss], which declines; nothing is written until an action says so. While it shows, the app's
 * shortcuts are off.
 */
@Composable
fun AdaptiveSheet(
    onDismiss: () -> Unit,
    title: String,
    actions: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
    dialog: @Composable () -> Unit,
) {
    DialogShown()
    if (!windowClass.compact) {
        Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) { dialog() }
        return
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val insets = LocalScreenInsets.current
        Surface(Modifier.fillMaxSize().watchPointerKind(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(start = insets.start, top = insets.top, end = insets.end)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    IconAction(AppIcons.Close, CLOSE_SHEET, onDismiss, bordered = false)
                    Text(
                        title,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Hairline(color = MaterialTheme.colorScheme.outline)
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = PhoneSpacing.page, vertical = PhoneSpacing.section),
                    verticalArrangement = Arrangement.spacedBy(Spacing.l),
                    content = content,
                )
                Hairline(color = MaterialTheme.colorScheme.outline)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = PhoneSpacing.page, end = PhoneSpacing.page, top = Spacing.l, bottom = Spacing.l + insets.bottom),
                    verticalArrangement = Arrangement.spacedBy(Spacing.m),
                    content = actions,
                )
            }
        }
    }
}

/** The accessible name of a full-screen sheet's ✕, which declines as Cancel does. */
const val CLOSE_SHEET = "Close"
