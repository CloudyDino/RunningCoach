package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.theme.Spacing

/**
 * The plan generator: form and anchors on the left, the read-only preview on the right with the write actions in it. Its
 * Realign action opens [realign]'s card above them, while the applied plan can be realigned (SPEC AC 226, 227). Each
 * receipt offers [onViewCalendar]; leaving the page drops any replace prompt left on it.
 */
@Composable
fun GeneratorScreen(
    holder: GeneratorHolder,
    connect: ConnectHolder,
    realign: RealignHolder,
    onViewCalendar: (() -> Unit)? = null,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
    DisposableEffect(holder, realign) {
        onDispose {
            holder.declineReplace()
            realign.declineReplace()
        }
    }
    // A plan this screen applies may be the one to realign.
    LaunchedEffect(realign, state.result) { realign.refresh() }
    val names by connect.state.collectAsState()
    val athlete =
        names.session
            ?.selectedAthleteId
            ?.collectAsState()
            ?.value
    // Below the Expanded width the form and the preview stack.
    val stack = LocalWindowWidth.current < Breakpoints.Expanded
    Page(
        "New plan",
        context = athlete?.let { "for ${names.nameOf(it)}" },
        loading = state.loading,
        actions = {
            Muted("Uses $LOOKBACK_WEEKS weeks of history")
            RealignAction(realign, realigning)
            IconAction(AppIcons.Refresh, "Reload athlete data", { holder.load() }, enabled = !state.loading)
        },
    ) {
        state.error?.let { ErrorText(it) }
        if (realigning.open || realigning.result != null) RealignCard(realign, athlete?.let(names::nameOf), onViewCalendar)
        Split(stack, 5f, 6f, { FormCard(state, holder) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PreviewCard(state, holder, athlete?.let(names::nameOf))
                state.result?.let { CreateResultView(it, athlete?.let(names::nameOf), state.replaced, onViewCalendar) }
            }
        })
    }
    state.replacePrompt?.let { info ->
        val review = newPlanReview(state.preview, athlete?.let(names::nameOf))
        ReplacePlanDialog(info, NEW_PLAN_REPLACES, { holder.confirmReplace() }, holder::declineReplace, review)
    }
}

/** The Realign action, disabled with its tooltip while the applied plan cannot be realigned (SPEC AC 226, 227). */
@Composable
internal fun RealignAction(
    realign: RealignHolder,
    state: RealignState,
) {
    val button = @Composable { AppButton("Realign", { realign.open() }, enabled = state.enabled && !state.loading) }
    if (state.enabled) button() else WithTooltip(RealignHolder.DISABLED_TOOLTIP, button)
}
