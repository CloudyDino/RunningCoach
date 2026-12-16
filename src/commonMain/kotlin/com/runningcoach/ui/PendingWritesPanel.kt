package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The browser writes in [state] whose outcome isn't known, by athlete, each with Check again and the explicit release
 * after checking intervals.icu, as the calendar lists its moves and deletions; then what the last check said. With
 * [selectedOnly], only [selected]'s writes can be checked here.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingWritesPanel(
    intro: String,
    state: PendingWritesState,
    locked: Boolean,
    athleteName: (String) -> String,
    onCheck: (PendingWrite) -> Unit,
    onRelease: (PendingWrite) -> Unit,
    selected: String? = null,
    selectedOnly: Boolean = false,
) {
    state.message?.let { Muted(it) }
    if (state.pending.isEmpty()) return
    Muted(intro)
    val units = LocalUnits.current
    state.pending.groupBy { it.athleteId }.forEach { (athleteId, pending) ->
        Text(athleteName(athleteId), Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        val enabled = !state.busy && !locked && (!selectedOnly || athleteId == selected)
        pending.forEach { write ->
            Panel(Modifier.fillMaxWidth()) {
                val pace = write.paceSecPerMi?.let { " → ${units.pace(it)}" }.orEmpty()
                Text(write.label + pace, style = MaterialTheme.typography.bodyMedium)
                Muted(COULD_STILL_ARRIVE)
                if (selectedOnly && athleteId != selected) Muted("Switch to this athlete to check it.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton("Check again", { onCheck(write) }, enabled = enabled)
                    AppButton("I've checked intervals.icu — release", { onRelease(write) }, enabled = enabled)
                }
            }
        }
    }
}

/** What the Time off list and the calendar say above their writes still in doubt. */
internal const val PENDING_SPAN_WRITES =
    "These time off changes may not have reached intervals.icu. RunningCoach won't send them or change these entries again until each is checked."

/** What Suggestions says above threshold pace changes still in doubt. */
internal const val PENDING_THRESHOLD_WRITES =
    "These threshold pace changes may not have reached intervals.icu. RunningCoach won't change the threshold pace again until each is checked."

/**
 * Threshold pace changes still in doubt, at the top of Suggestions, with their checks and releases run in [scope], for
 * [selected] only.
 */
@Composable
internal fun ThresholdRecoveryPanel(
    state: PendingWritesState,
    locked: Boolean,
    athleteName: (String) -> String,
    threshold: ThresholdWriteRecovery,
    scope: CoroutineScope,
    selected: String,
    afterCheck: suspend () -> Unit,
) = PendingWritesPanel(
    PENDING_THRESHOLD_WRITES,
    state,
    locked,
    athleteName,
    {
        scope.launch {
            threshold.check(it)
            afterCheck()
        }
    },
    {
        scope.launch {
            threshold.release(it)
            afterCheck()
        }
    },
    selected,
    selectedOnly = true,
)
