package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.theme.Spacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebPlanRecoveryPanel(
    state: WebPlanRecoveryState,
    athleteId: String,
    nameOf: (String) -> String,
    onCheck: (String, String, Boolean) -> Unit,
    onAbandon: (String, String) -> Unit,
) {
    if (state.athleteId != athleteId) return
    state.message?.let { ErrorText(it) }
    state.result?.let { CreateResultView(it) }
    state.pending.forEach { pending ->
        var confirming by remember(pending.id) { mutableStateOf<String?>(null) }
        Panel(Modifier.fillMaxWidth()) {
            val name = nameOf(pending.athleteId)
            Muted(
                "Unfinished plan for $name: ${pending.folderName}, folder week ${pending.folderStart}, " +
                    "starting ${pending.startDate}. Check intervals.icu before continuing.",
            )
            if (pending.athleteId != athleteId) {
                Muted("Another athlete's unfinished plan may block creating a plan here.")
            }
            Muted("Check again reads the previous result and may continue the remaining plan write.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton("Check again", { onCheck(pending.id, pending.athleteId, false) }, enabled = !state.busy)
                AppButton("Send again", { confirming = "retry" }, enabled = !state.busy)
                AppButton("Abandon", { confirming = "abandon" }, enabled = !state.busy)
            }
            if (confirming != null) {
                Muted(
                    if (confirming == "retry") {
                        "The earlier request could still arrive. Sending again may create duplicates. Check intervals.icu first."
                    } else {
                        "The earlier request could still arrive after abandoning. Check intervals.icu first; created items remain."
                    },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton(
                        if (confirming == "retry") "I've checked — send again" else "I've checked — abandon",
                        {
                            if (confirming ==
                                "retry"
                            ) {
                                onCheck(pending.id, pending.athleteId, true)
                            } else {
                                onAbandon(pending.id, pending.athleteId)
                            }
                            confirming = null
                        },
                        enabled = !state.busy,
                    )
                    AppButton("Cancel", { confirming = null }, enabled = !state.busy)
                }
            }
        }
    }
}
