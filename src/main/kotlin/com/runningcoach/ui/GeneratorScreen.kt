package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.Spacing

/** The plan generator: form and anchors on the left, the read-only preview on the right, write actions pinned below. */
@Composable
fun GeneratorScreen(
    holder: GeneratorHolder,
    connect: ConnectHolder,
) {
    val state by holder.state.collectAsState()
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
        actions = { IconAction(AppIcons.Refresh, "Reload athlete data", { holder.load() }, enabled = !state.loading) },
        footer = { WriteBar(state, holder, athlete?.let(names::nameOf)) },
    ) {
        state.error?.let { ErrorText(it) }
        Split(stack, 5f, 6f, { FormCard(state, holder) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PreviewCard(state, holder)
                state.result?.let { CreateResultView(it) }
            }
        })
    }
    state.replacePrompt?.let { info ->
        AlertDialog(
            onDismissRequest = holder::declineReplace,
            shape = MaterialTheme.shapes.large,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Replace the applied plan?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "\"${info.currentPlanName}\" is applied, with ${info.futureWorkoutEventCount} of its workouts on the calendar " +
                        "from today. Applying the new plan replaces it.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = { AppButton("Replace", { holder.confirmReplace() }, kind = ButtonKind.DANGER) },
            dismissButton = { AppButton("Cancel", holder::declineReplace, kind = ButtonKind.GHOST) },
        )
    }
}

@Composable
private fun WriteBar(
    state: GeneratorState,
    holder: GeneratorHolder,
    athleteName: String?,
) {
    val canWrite = state.preview != null && !state.writing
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
