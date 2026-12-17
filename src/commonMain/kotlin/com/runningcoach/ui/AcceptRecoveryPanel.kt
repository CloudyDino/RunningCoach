package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Spacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AcceptRecoveryPanel(
    state: AcceptPendingRecoveryState,
    locked: Boolean,
    athleteName: (String) -> String,
    onCheck: () -> Unit,
    onConfirmChecked: (String) -> Unit,
) {
    state.message?.let { ErrorText(it) }
    if (state.pending.isEmpty()) return
    Muted(PENDING_CALENDAR_EDIT)
    state.pending.groupBy { it.athleteId }.forEach { (athleteId, pending) ->
        Text(athleteName(athleteId), Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        pending.forEach { edit ->
            Panel(Modifier.fillMaxWidth()) {
                Text(edit.workout, style = MaterialTheme.typography.bodyMedium)
                Muted("Check this workout in intervals.icu. The earlier request could still arrive after release.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton("Check again", onCheck, enabled = !state.busy && !locked)
                    AppButton(
                        "I've checked intervals.icu — release",
                        { onConfirmChecked(edit.id) },
                        enabled = !state.busy && !locked,
                    )
                }
            }
        }
    }
}
