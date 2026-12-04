package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.theme.Spacing

/**
 * The plan generator: form and anchors on the left, the read-only preview on the right, write actions pinned below. Its
 * Realign action opens [realign]'s card above them, while the applied plan can be realigned (SPEC AC 226, 227).
 */
@Composable
fun GeneratorScreen(
    holder: GeneratorHolder,
    connect: ConnectHolder,
    realign: RealignHolder,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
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
        footer = { WriteBar(state, holder, athlete?.let(names::nameOf)) },
    ) {
        state.error?.let { ErrorText(it) }
        if (realigning.open || realigning.result != null) RealignCard(realign, athlete?.let(names::nameOf))
        Split(stack, 5f, 6f, { FormCard(state, holder) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PreviewCard(state, holder)
                state.result?.let { CreateResultView(it, athlete?.let(names::nameOf)) }
            }
        })
    }
    state.replacePrompt?.let { info ->
        val review = ReplaceReview(athleteName = athlete?.let(names::nameOf))
        ReplacePlanDialog(info, NEW_PLAN_REPLACES, { holder.confirmReplace() }, holder::declineReplace, review)
    }
}

@Composable
private fun WriteBar(
    state: GeneratorState,
    holder: GeneratorHolder,
    athleteName: String?,
) {
    val canWrite = state.canWrite
    Column {
        Hairline()
        FlowRow(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = pagePadding(), vertical = Spacing.l),
            horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Muted(
                "Writes a plan folder to intervals.icu. \"Create and apply\" also puts it on ${athleteName ?: "the athlete"}'s calendar.",
                Modifier.weight(1f),
            )
            AppButton("Create only", { holder.createOnly() }, enabled = canWrite)
            AppButton("Create and apply", { holder.createAndApply() }, kind = ButtonKind.PRIMARY, enabled = canWrite, busy = state.writing)
        }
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
