package com.runningcoach.ui

import androidx.compose.runtime.Composable
import com.runningcoach.ui.components.ConfirmDialog

/** Asks before writing the threshold card's T pace to intervals.icu (SPEC AC 88); nothing is sent until confirmed. */
@Composable
internal fun ThresholdConfirm(
    pending: PendingThreshold,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    enabled: Boolean = true,
) {
    ConfirmDialog(
        "Change the Run threshold pace?",
        thresholdConfirmText(pending.write, LocalUnits.current),
        "Change threshold",
        onConfirm,
        onCancel,
        enabled = enabled,
    )
}
