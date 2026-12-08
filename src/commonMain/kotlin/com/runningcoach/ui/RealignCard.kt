package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.app.RevisionService
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.Rule
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.cardTitle

/**
 * The Realign card [holder] shows (SPEC AC 133–148, 226): the editable race date of a Race plan or the options of a Base
 * or Maintenance plan, the verdict, the weekly chart and the biggest changes ([holder]'s chart), its notes and failing
 * checks, what Apply rewrites in [athleteName]'s intervals.icu ([ApplyRewrites]), then Apply, Reject, and the
 * week-by-week diff and workout text on request; then the last write's receipt on [athleteName]'s calendar, with
 * [onViewCalendar] when set. Close stands in for Reject while there is no proposal.
 */
@Composable
internal fun RealignCard(
    holder: RealignHolder,
    athleteName: String? = null,
    onViewCalendar: (() -> Unit)? = null,
) {
    val state by holder.state.collectAsState()
    val proposal = state.proposal
    val chart = state.chart
    var weeks by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(chart?.title ?: "Realign the plan", style = MaterialTheme.typography.cardTitle)
            Tag("Realign", if (proposal?.acceptable == true) Tone.ATTENTION else Tone.NEUTRAL)
        }
        Muted(realignText(proposal?.raceDate != null))
        state.error?.let { ErrorText(it) }
        if (proposal == null) {
            if (state.loading) Muted("Realigning…")
        } else {
            proposal.raceDate?.let { date ->
                DateField("Race date", date, { holder.setRaceDate(it) }, holder::raceDateSelectable)
            }
            proposal.option?.let { option ->
                Segmented(proposal.options, option, ::realignOptionLabel, { holder.setOption(it) })
            }
            chart?.let {
                RealignVerdict(it)
                RealignWeekChart(it)
            }
            realignCardNotes(proposal).forEach { Muted(it) }
            chart?.let { BiggestChanges(it) }
            if (weeks && proposal.diff.isNotEmpty()) PlanDiff(proposal.diff, "Week of")
            if (text) chart?.let { RealignWorkoutText(it) }
            if (proposal.acceptable) ApplyRewrites(state.replace, athleteName)
        }
        state.result?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            if (proposal != null) {
                AppButton(
                    "Apply",
                    { holder.accept() },
                    kind = ButtonKind.PRIMARY,
                    enabled = proposal.acceptable && state.replace?.prompt != null && !state.writing && !state.loading,
                    busy = state.writing,
                )
                // Reject is secondary: it only sets the card aside.
                AppButton("Reject", { holder.reject() }, kind = ButtonKind.GHOST)
                if (LocalWindowWidth.current >= Breakpoints.Medium) Spacer(Modifier.weight(1f))
                if (proposal.diff.isNotEmpty()) {
                    AppButton(
                        if (weeks) "Hide weeks" else "Show all ${proposal.diff.size} weeks",
                        { weeks = !weeks },
                        kind = ButtonKind.GHOST,
                    )
                }
                if (chart !=
                    null
                ) {
                    AppButton(if (text) "Hide workout text" else "Show workout text", { text = !text }, kind = ButtonKind.GHOST)
                }
            } else {
                AppButton("Close", holder::close, kind = ButtonKind.GHOST)
            }
        }
    }
}

/**
 * The lines under a Realign card's diff: its [RealignProposal.notes], then, when it cannot be accepted, the checks it
 * fails by name, in the one wording a refused Accept uses too ([RevisionService.FAILS_CHECKS]), or that a workout it
 * changes cannot be written (SPEC AC 145, 146). What Apply writes is [applyRewritesText]'s.
 */
internal fun realignCardNotes(proposal: RealignProposal): List<String> =
    proposal.notes +
        when {
            proposal.acceptable -> emptyList()
            proposal.failingChecks.isNotEmpty() ->
                listOf(
                    "Accept is disabled: ${RevisionService.REALIGNED_FAILS} " +
                        "${proposal.failingChecks.joinToString("; ", transform = Rule::problemOf)}.",
                )
            proposal.realigned != null && !proposal.encodable -> listOf(UNWRITABLE)
            else -> emptyList()
        }

/** The Plan header's Realign action, disabled with its desktop tooltip while the applied plan cannot be realigned. */
@Composable
internal fun RealignAction(
    realign: RealignHolder,
    state: RealignState,
) {
    val button = @Composable { AppButton("Realign", { realign.open() }, enabled = state.enabled && !state.loading) }
    if (state.enabled) button() else WithTooltip(RealignHolder.DISABLED_TOOLTIP, button)
}
