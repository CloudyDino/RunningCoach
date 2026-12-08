package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.PhoneFrameSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.ext

/**
 * A modal sheet rising from the bottom of the window, for phones: a handle, then [content], scrolling when taller than
 * the window allows. A tap outside it, Back or Esc calls [onDismiss]. While it shows, the app's shortcuts are off.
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
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val shape = RoundedCornerShape(topStart = PhoneFrameSize.sheetCorner, topEnd = PhoneFrameSize.sheetCorner)
            // The sheet itself takes taps, so only the scrim around it dismisses.
            Surface(
                modifier
                    .widthIn(max = PhoneFrameSize.sheetWidth)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * PhoneFrameSize.SHEET_HEIGHT_FRACTION),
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
