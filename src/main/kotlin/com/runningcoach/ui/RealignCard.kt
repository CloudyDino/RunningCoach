package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.cardTitle

/** What the Realign card does, under its title (SPEC §4). */
private const val REALIGN_TEXT =
    "Rebuilds the plan from tomorrow to fit your current fitness: a Race plan keeps its race and taper, returning first " +
        "from time off; a Base or Maintenance plan moves its workouts later or starts again from this week."

/**
 * The Realign card [holder] shows (SPEC AC 133–148, 226): the editable race date of a Race plan or the options of a Base
 * or Maintenance plan, the week-by-week diff, its notes and failing checks, Accept, Reject and Close, then the last
 * write's result; and the replace prompt Accept raises.
 */
@Composable
internal fun RealignCard(holder: RealignHolder) {
    val state by holder.state.collectAsState()
    val proposal = state.proposal
    Panel(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Realign the plan", style = MaterialTheme.typography.cardTitle)
            Tag("Realign", if (proposal?.acceptable == true) Tone.ATTENTION else Tone.NEUTRAL)
        }
        Muted(REALIGN_TEXT, small = false)
        state.error?.let { ErrorText(it) }
        if (proposal == null) {
            if (state.loading) Muted("Realigning…")
        } else {
            proposal.raceDate?.let { date -> DateField("Race date", date, { holder.setRaceDate(it) }, holder::raceDateSelectable) }
            proposal.option?.let { option ->
                Segmented(proposal.options, option, ::realignOptionLabel, { holder.setOption(it) })
            }
            if (proposal.diff.isNotEmpty()) PlanDiff(proposal.diff, "Week of")
            realignCardNotes(proposal).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        state.result?.let { CreateResultView(it) }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            if (proposal != null) {
                AppButton(
                    "Accept",
                    { holder.accept() },
                    kind = ButtonKind.PRIMARY,
                    enabled = proposal.acceptable && !state.writing && !state.loading,
                    busy = state.writing,
                )
                AppButton("Reject", { holder.reject() })
            }
            AppButton("Close", holder::close, kind = ButtonKind.GHOST)
        }
    }
    state.replacePrompt?.let { ReplacePlanDialog(it, REALIGN_REPLACES, { holder.confirmReplace() }, holder::declineReplace) }
}
