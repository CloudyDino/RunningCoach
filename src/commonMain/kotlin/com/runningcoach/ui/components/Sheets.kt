package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.PhoneFrameSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.windowClass

/**
 * A modal sheet rising from the bottom of the window, for phones: a handle, then [content], scrolling when taller than
 * the window allows. A tap on the scrim outside it, Back or Esc calls [onDismiss]; a tap anywhere on the sheet, on text
 * or between its fields, never does. A [CLOSE_BOTTOM_SHEET] control over its handle serves the keyboard and assistive
 * technology, and [title], when given, names the sheet ([modalContent]). While it shows, the app's shortcuts are off.
 */
@Composable
fun BottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    DialogShown()
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val insets = LocalScreenInsets.current
        BoxWithConstraints(Modifier.fillMaxSize().watchPointerKind(), contentAlignment = Alignment.BottomCenter) {
            // The scrim is the sheet's sibling behind it, never its ancestor, so a tap that lands on the sheet stays
            // there. It takes taps but is no button: Back and Esc dismiss for assistive technology, and a node covering
            // the window would be read out, unnamed, before the sheet's own controls.
            Box(Modifier.matchParentSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
            val shape = RoundedCornerShape(topStart = PhoneFrameSize.sheetCorner, topEnd = PhoneFrameSize.sheetCorner)
            Surface(
                modifier
                    .widthIn(max = PhoneFrameSize.sheetWidth)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * PhoneFrameSize.SHEET_HEIGHT_FRACTION)
                    // Taps on the sheet's own space go nowhere, rather than through to the scrim.
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } }
                    .modalContent(title, onDismiss),
                shape = shape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(Strokes.hairline, MaterialTheme.colorScheme.outline),
                shadowElevation = Elevation.overlay,
            ) {
                // The close control lies over the handle, so the sheet lays out exactly as without it.
                Box(propagateMinConstraints = true) {
                    SheetClose(onDismiss, Modifier.wrapContentSize(Alignment.TopCenter))
                    SheetColumn(insets.bottom, content)
                }
            }
        }
    }
}

/** A [BottomSheet]'s scrolling column: its handle, then [content], clear of the screen's [bottomInset]. */
@Composable
private fun SheetColumn(
    bottomInset: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(start = PhoneSpacing.page, end = PhoneSpacing.page, bottom = PhoneSpacing.page + bottomInset),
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

/**
 * A [BottomSheet]'s [CLOSE_BOTTOM_SHEET] control for the keyboard and assistive technology, a whole touch target over
 * the sheet's handle: Enter, Space or the accessibility click calls [onDismiss]. It takes no pointer input, so a tap there
 * still lands on the sheet, and it draws nothing until it has focus.
 */
@Composable
private fun SheetClose(
    onDismiss: () -> Unit,
    modifier: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val dismiss by rememberUpdatedState(onDismiss)
    val ring = MaterialTheme.colorScheme.primary
    Box(
        modifier
            .size(TouchTarget.floor)
            .semantics {
                role = Role.Button
                contentDescription = CLOSE_BOTTOM_SHEET
                onClick {
                    dismiss()
                    true
                }
            }.onKeyEvent { event -> activates(event).also { if (it) dismiss() } }
            .focusable(interactionSource = interaction)
            .then(if (focused) Modifier.border(Strokes.focus, ring, MaterialTheme.shapes.small) else Modifier),
    )
}

/**
 * A modal's content: it takes focus as it opens (itself, drawing nothing), so the keyboard and assistive technology start
 * inside it rather than on the page behind; Esc calls [onDismiss] unless a control inside took the key; [title], when
 * given, names the pane. Tab stays inside, as each modal is its own window layer, and the control that had focus behind
 * it has it again once it closes.
 */
@Composable
fun Modifier.modalContent(
    title: String?,
    onDismiss: () -> Unit,
): Modifier {
    val focus = remember { FocusRequester() }
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(Unit) {
        // A frame first, so a dialog opened from a key press has its own window layer to take focus into.
        withFrameNanos {}
        focus.requestFocus()
    }
    return semantics { title?.let { paneTitle = it } }
        .focusRequester(focus)
        .onKeyEvent { event ->
            if (event.key != Key.Escape) return@onKeyEvent false
            // Both halves are taken, so a platform that also closes a dialog on Esc cannot close a second layer.
            if (event.type == KeyEventType.KeyDown) dismiss()
            true
        }.focusable()
}

/**
 * A modal that adapts to the window (PLAN §3): at desktop widths [dialog] in a dialog, as before; in a phone frame
 * ([WindowClass.compact]) a full-screen sheet with ✕ and [title] at its top, [content] scrolling under them and
 * [actions] stacked full width in a bar pinned at its foot, so each stays in view. Every way out but an action, ✕, Back
 * or Esc, calls [onDismiss], which declines; nothing is written until an action says so. Either way it takes focus as it
 * opens and is named by [title] ([modalContent]). While it shows, the app's shortcuts are off.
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
        Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.modalContent(title, onDismiss)) { dialog() }
        }
        return
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val insets = LocalScreenInsets.current
        Surface(
            Modifier.fillMaxSize().watchPointerKind().modalContent(title, onDismiss),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().padding(start = insets.start, top = insets.top, end = insets.end)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    IconAction(AppIcons.Close, CLOSE_SHEET, onDismiss, bordered = false)
                    Text(
                        title,
                        Modifier.weight(1f).asHeading(),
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

/** The accessible name of a bottom sheet's close control, apart from any "Close" its own content has. */
const val CLOSE_BOTTOM_SHEET = "Close sheet"
