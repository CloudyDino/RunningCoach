package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Disclosure
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.Spacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebGenerator(
    holder: SharedGeneratorHolder,
    setup: WebGeneratorSetupState,
    recovery: WebPlanRecoveryState,
    athleteId: String,
    athleteName: String?,
    nameOf: (String) -> String,
    locked: Boolean,
    onCheck: (String, String, Boolean) -> Unit,
    onAbandon: (String, String) -> Unit,
    onConfirmHistory: (MethodId?) -> Unit,
    onReloadSetup: () -> Unit,
    onViewCalendar: () -> Unit,
    realign: RealignHolder? = null,
    realignEnabled: Boolean = false,
) {
    val state by holder.state.collectAsState()
    val realigning by realign?.state?.collectAsState() ?: remember { mutableStateOf(RealignState()) }
    var method by remember(athleteId, setup.folderId) { mutableStateOf<MethodId?>(null) }
    DisposableEffect(holder) { onDispose { holder.declineReplace() } }
    LaunchedEffect(holder, athleteId, setup.ready, setup.busy) {
        if (setup.athleteId == athleteId && setup.ready && !setup.busy) holder.load()
    }
    Page(
        "New plan",
        context = athleteName?.let { "for $it" },
        loading = setup.busy || state.loading,
        actions = {
            // The note takes what the reload button leaves, so a narrow header shortens it rather than squeezing the button (G5).
            Muted("Uses $LOOKBACK_WEEKS weeks of history", Modifier.weight(1f, fill = false), maxLines = 1)
            if (realign != null) RealignAction(realign, realigning.copy(enabled = realignEnabled && realigning.enabled))
            IconAction(
                AppIcons.Refresh,
                "Reload athlete data",
                { if (setup.ready) holder.load() else onReloadSetup() },
                enabled = !locked && !setup.busy && !state.loading && !state.writing,
            )
        },
        footer =
            planActionBar(state.copy(writing = state.writing || locked), holder)
                .takeIf { setup.athleteId == athleteId && setup.ready && !setup.busy },
    ) {
        WebPlanRecoveryPanel(recovery.copy(busy = recovery.busy || locked), athleteId, nameOf, onCheck, onAbandon)
        if (realign != null && (realigning.open || realigning.result != null)) RealignCard(realign, athleteName, onViewCalendar)
        setup.error?.let { ErrorText(it) }
        if (setup.athleteId == athleteId && setup.needsHistory) {
            Muted(
                "RunningCoach on the web keeps its own record of changes in this browser. Changes made in the desktop app, or before this browser's data was cleared, aren't known here.",
            )
            Muted("Edit a plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.")
            if (setup.needsMethod) {
                Muted(methodQuestion(null))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    MethodId.entries.forEach { choice ->
                        AppButton(choice.displayName, { method = choice }, enabled = !locked && !setup.busy)
                    }
                }
                method?.let { Muted("Selected: ${it.displayName}") }
                Muted(DESKTOP_SETTINGS_UNKNOWN)
            }
            AppButton("Continue", { onConfirmHistory(method) }, enabled = !locked && !setup.busy && (!setup.needsMethod || method != null))
        }
        if (setup.athleteId == athleteId && setup.ready && !setup.busy) {
            // On a phone what the web can't know folds into one line (G9).
            if (windowClass.compact) {
                Disclosure(ABOUT_WEB_CHANGES, "$ONE_PLACE_AT_A_TIME $DESKTOP_SETTINGS_UNKNOWN")
            } else {
                Muted("Edit a plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.")
                Muted(DESKTOP_SETTINGS_UNKNOWN)
            }
            state.error?.let { ErrorText(it) }
            val stack = LocalWindowWidth.current < Breakpoints.Expanded
            val displayState = state.copy(writing = state.writing || locked)
            Split(stack, 5f, 6f, { FormCard(displayState, holder) }, {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                    PreviewCard(displayState, holder, athleteName, onViewCalendar)
                }
            })
        }
    }
    if (setup.athleteId == athleteId && setup.ready) {
        state.replacePrompt?.let { info ->
            val review = newPlanReview(state.preview, athleteName)
            ReplacePlanDialog(info, NEW_PLAN_REPLACES, { if (!locked) holder.confirmReplace() }, holder::declineReplace, review)
        }
    }
}
