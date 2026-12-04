package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.aiPrompt
import com.runningcoach.app.methodId
import com.runningcoach.app.valueChange
import com.runningcoach.domain.Change
import com.runningcoach.domain.DiffLine
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.cardTitle
import com.runningcoach.ui.theme.ext
import java.time.LocalDate

private const val EXTERNAL_PLAN_TEXT =
    "This plan wasn't built by RunningCoach, or intervals.icu could not read some of its workouts (a paced step has no " +
        "zone label, or a workout has no steps), so its zones and volume are uncertain and its suggestions are advisory only."

/**
 * The suggestions page: folder and method choice, injury reports, suggestion cards with Accept/Reject, and the last
 * result. The Realign card, automatic or opened from an Away card, is [realign]'s (SPEC AC 77, 133).
 */
@Composable
fun SuggestionsScreen(
    holder: SuggestionsHolder,
    realign: RealignHolder,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
    // An analysis whose inputs changed on another tab runs again as soon as it is shown.
    LaunchedEffect(state.stale) { holder.analyseIfStale() }
    val context = state.context
    val count = context?.suggestions?.size
    Page(
        "Suggestions",
        context =
            count?.let {
                "$it for ${context.folders
                    .firstOrNull { f ->
                        f.id == state.selectedFolderId ?: context.folderId
                    }?.name ?: "this plan"}"
            },
        loading = state.loading || state.writing,
        actions = {
            state.analysedAt?.let { Muted("Analysed ${it.format(Dates.time)}") }
            if (context != null && context.folders.isNotEmpty()) {
                val selected = context.folders.firstOrNull { it.id == (state.selectedFolderId ?: context.folderId) }
                // Only the analysed plan's record is read, so only its label names a method.
                val method = context.record?.methodId
                Dropdown<FolderSnapshot?>(
                    context.folders,
                    selected,
                    { f -> f?.let { pickerLabel(it, if (it.id == context.folderId) method else null) } ?: "Choose a plan" },
                    { folder -> folder?.let { holder.selectFolder(it.id) } },
                    Modifier.widthIn(max = 280.dp),
                    prefix = "Plan",
                )
            }
            AppButton("Analyse again", { holder.analyse() }, icon = AppIcons.Refresh, enabled = !state.loading)
        },
    ) {
        state.error?.let { ErrorText(it) }
        if (context != null) {
            if (context.folderId != null && !context.methodKnown) MethodChooser(holder)
            if (!context.fullyLabelled) Notice(EXTERNAL_PLAN_TEXT, tone = Tone.ATTENTION)
        }
        context?.record?.let { GoalPanel(it.goalTimeSec, holder) }
        InjuryPanel(context?.activeInjury, holder)
        state.result?.let { AcceptResultView(it) }
        state.revision?.let { CreateResultView(it) }
        if (realigning.open || realigning.result != null) RealignCard(realign)
        if (context != null && !state.loading) {
            if (context.suggestions.isEmpty()) {
                Panel(Modifier.fillMaxWidth()) {
                    Text("No suggestions", style = MaterialTheme.typography.titleMedium)
                    Muted("The plan passes every rule for the runs and wellness on record.", small = false)
                }
            }
            context.suggestions.forEach { suggestion ->
                if (suggestion.action is SuggestionAction.Realign) {
                    // The automatic card is the Realign card, with its race date or options, gate and write; shown again
                    // after each analysis, it stays as the user left it for the same layoff.
                    LaunchedEffect(suggestion.fingerprint) { realign.show(context, suggestion) }
                } else {
                    val onRealign = awayRealignAction(suggestion) { realign.show(context, null) }
                    SuggestionCard(suggestion, canAccept = suggestion.writable && !state.writing, holder, onRealign)
                }
            }
        }
    }
    state.confirming?.let { ThresholdConfirm(it, holder) }
    state.replacePrompt?.let { ReplacePlanDialog(it, REVISION_REPLACES, { holder.confirmReplace() }, holder::declineReplace) }
}

/** An Away card's Realign action, [open], when the card offers it (SPEC AC 77): only on a plan that is realigned. */
internal fun awayRealignAction(
    suggestion: Suggestion,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (suggestion.action as? SuggestionAction.ReviseForAway)?.realignOffered == true }

/** Shown while the folder's method is unknown: its suggestions cannot be accepted until one is chosen (AC 63). */
@Composable
private fun MethodChooser(holder: SuggestionsHolder) {
    Notice("This plan's training method is unknown; choose it to enable the suggestion's \"Accept\" option.", tone = Tone.ATTENTION) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            MethodId.entries.forEach { method ->
                AppButton(method.displayName, { holder.chooseMethod(method) })
            }
        }
    }
}

/** Reports an injury from a start date, or resolves the active one on a date; neither date can be after today. */
@Composable
private fun InjuryPanel(
    active: InjuryReport?,
    holder: SuggestionsHolder,
) {
    var open by remember { mutableStateOf(false) }
    val date = remember { mutableStateOf<LocalDate?>(null) }
    var note by remember { mutableStateOf("") }
    if (!open) {
        if (active == null) {
            Notice(
                "No injury or illness reported. Reporting one pauses quality sessions and adds return-to-run suggestions.",
                icon = AppIcons.Heart,
            ) {
                AppButton("Report injury or illness", { open = true })
            }
        } else {
            Notice("Injury or illness since ${active.startDate}: ${active.note}", tone = Tone.ATTENTION, icon = AppIcons.Heart) {
                AppButton("Mark resolved", { open = true })
            }
        }
        return
    }
    Panel(Modifier.fillMaxWidth()) {
        Text(if (active == null) "Report injury or illness" else "Mark resolved", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            DateField(
                if (active == null) "Start date" else "Resolved on",
                date.value,
                { date.value = it },
                holder::injuryDateSelectable,
                Modifier.weight(1f),
            )
            if (active == null) Field("Note", note, { note = it }, Modifier.weight(2f), placeholder = "For example: sore left calf")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                if (active == null) "Report" else "Resolve",
                {
                    withCurrentDate(date) { day ->
                        if (active == null) holder.reportInjury(day, note.trim()) else holder.resolveInjury(day)
                    }
                    date.value = null
                    note = ""
                    open = false
                },
                kind = ButtonKind.PRIMARY,
                enabled = date.value != null,
            )
            AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST)
        }
    }
}

/** The analysed plan's goal, which it can be given or changed at any time (SPEC AC 83); shown when its record keeps one. */
@Composable
private fun GoalPanel(
    goalSec: Int?,
    holder: SuggestionsHolder,
) {
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        Panel(Modifier.fillMaxWidth()) {
            Text(if (goalSec == null) "Set goal" else "Edit goal", style = MaterialTheme.typography.titleSmall)
            GoalEditor(goalSec, holder) { editing = false }
        }
        return
    }
    val text =
        goalSec?.let { "Race goal ${formatDuration(it.toLong())}. A layoff moves the goal, never the pace bands." }
            ?: "No race goal is set for this plan."
    Notice(text) { AppButton(if (goalSec == null) "Set goal" else "Edit goal", { editing = true }) }
}

/** An `h:mm:ss` or `m:ss` field storing the plan's goal, starting from [goalSec]; [onDone] closes it. */
@Composable
private fun GoalEditor(
    goalSec: Int?,
    holder: SuggestionsHolder,
    onDone: () -> Unit,
) {
    var time by remember { mutableStateOf(goalSec?.let { formatDuration(it.toLong()) }.orEmpty()) }
    val seconds = parseGoalTime(time)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Field("Goal time", time, { time = it }, Modifier.weight(1f), placeholder = RACE_TIME_PLACEHOLDER, error = goalTimeError(time))
        AppButton(
            "Save",
            {
                seconds?.let(holder::setGoal)
                onDone()
            },
            kind = ButtonKind.PRIMARY,
            enabled = seconds != null,
        )
        AppButton("Cancel", onDone, kind = ButtonKind.GHOST)
    }
}

/** One suggestion, with the button its action asks for ([cardButton]). */
@Composable
private fun SuggestionCard(
    suggestion: Suggestion,
    canAccept: Boolean,
    holder: SuggestionsHolder,
    onRealign: (() -> Unit)?,
) {
    val clipboard = LocalClipboardManager.current
    Panel(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(cardTitle(suggestion, LocalUnits.current), style = MaterialTheme.typography.cardTitle)
            // Amber only where the user can act on it.
            Tag(categoryTag(suggestion), if (suggestion.writable) Tone.ATTENTION else Tone.NEUTRAL)
            Text(suggestionMeta(suggestion, onCard = true), style = DataStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(suggestion.reason, Modifier.widthIn(max = 760.dp), style = MaterialTheme.typography.bodyMedium)
        val threshold = suggestion.threshold
        if (threshold != null) {
            // The title already shows the setting and the anchor's T pace, in the display unit.
            ThresholdBasisView(threshold)
        } else if (suggestion.planDiff.isNotEmpty()) {
            AwayCardBody(suggestion, onRealign)
        } else if (suggestion.before != null && suggestion.after != null) {
            DiffView(suggestion)
        } else if (suggestion.currentValue != null || suggestion.proposedValue != null) {
            Text(valueChange(suggestion), style = DataStyles.table)
        }
        Muted(suggestion.citation)
        if (!suggestion.writable) Notice(advisoryNotice(suggestion), transparent = true)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            when (cardButton(suggestion)) {
                CardButton.ACCEPT -> AppButton("Accept", { holder.accept(suggestion) }, kind = ButtonKind.PRIMARY, enabled = canAccept)
                CardButton.NONE -> Unit
            }
            // An advisory card is only set aside; it was never going to be written.
            AppButton(if (suggestion.writable) "Reject" else "Dismiss", { holder.reject(suggestion) })
            // From the Medium width the AI action sits apart, at the row's end.
            if (LocalWindowWidth.current >= Breakpoints.Medium) Spacer(Modifier.weight(1f))
            AppButton(
                "Copy for AI",
                { clipboard.setText(AnnotatedString(aiPrompt(suggestion))) },
                kind = ButtonKind.GHOST,
                icon = AppIcons.Copy,
            )
        }
    }
}

/** What a threshold card rests on ([thresholdBasisLines]), in the display unit. */
@Composable
private fun ThresholdBasisView(basis: ThresholdBasis) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        thresholdBasisLines(basis, LocalUnits.current).forEach { Text(it, style = DataStyles.table) }
    }
}

/** Asks before writing the threshold card's T pace to intervals.icu (SPEC AC 88); nothing is sent until confirmed. */
@Composable
private fun ThresholdConfirm(
    pending: PendingThreshold,
    holder: SuggestionsHolder,
) {
    ConfirmDialog(
        "Change the Run threshold pace?",
        thresholdConfirmText(pending.write, LocalUnits.current),
        "Change threshold",
        { holder.confirmThreshold() },
        holder::cancelThreshold,
    )
}

/** How strongly a changed span is tinted behind its text. */
private const val DIFF_TINT_ALPHA = 0.12f

/**
 * Now and Proposed side by side (stacked when narrow), each in an [Inset]; within a changed line only its changed
 * spans are marked, removed red and added green, and unchanged lines stay plain (SPEC AC 118).
 */
@Composable
private fun DiffView(suggestion: Suggestion) {
    val lines = suggestion.diff()
    val now = lines.filter { it.change != Change.ADDED }
    val proposed = lines.filter { it.change != Change.REMOVED }
    // Below the Medium width Now and Proposed stack.
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    val pane: @Composable (String, List<DiffLine>, Modifier) -> Unit = { title, list, m ->
        Inset(m) {
            Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Muted(title)
                list.forEach { DiffText(it) }
            }
        }
    }
    if (stacked) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            pane("Now", now, Modifier.fillMaxWidth())
            Icon(
                AppIcons.ArrowRight,
                null,
                Modifier.padding(Spacing.xs).size(IconSize.inline).rotate(90f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            pane("Proposed", proposed, Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            pane("Now", now, Modifier.weight(1f).fillMaxHeight())
            Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                Icon(AppIcons.ArrowRight, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            pane("Proposed", proposed, Modifier.weight(1f).fillMaxHeight())
        }
    }
}

/** One diff line, its changed spans in the change's colour on a tint of it. */
@Composable
private fun DiffText(line: DiffLine) {
    val color =
        when (line.change) {
            Change.ADDED -> ext.success
            Change.REMOVED -> MaterialTheme.colorScheme.error
            Change.SAME -> null
        }
    val text =
        buildAnnotatedString {
            append(line.text.ifEmpty { " " })
            if (color != null) {
                val mark = SpanStyle(color = color, background = color.copy(alpha = DIFF_TINT_ALPHA))
                line.spans.forEach { addStyle(mark, it.first, it.last + 1) }
            }
        }
    Text(text, style = DataStyles.text, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun AcceptResultView(result: AcceptResult) {
    when (result) {
        is AcceptResult.Success ->
            Panel(Modifier.fillMaxWidth()) {
                Notice("Accepted and written to intervals.icu.", tone = Tone.SUCCESS, icon = AppIcons.Check)
                result.written.forEach { Muted("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        is AcceptResult.VerificationFailed ->
            Panel(Modifier.fillMaxWidth()) {
                Notice("Written, but verification failed: ${result.failingChecks.joinToString(", ")}", tone = Tone.DANGER)
                result.written.forEach { Muted("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        is AcceptResult.Failure ->
            Panel(Modifier.fillMaxWidth()) {
                Notice(result.message, tone = Tone.DANGER)
                if (result.written.isNotEmpty()) {
                    Muted("Already written to intervals.icu before it stopped:")
                    result.written.forEach { Muted("${it.type} ${it.id}") }
                }
                if (result.uncertain.isNotEmpty()) {
                    Muted("May have been changed in intervals.icu; check the workout and the applied plan:")
                    result.uncertain.forEach { Muted("${it.type} ${it.id}") }
                }
            }
        is AcceptResult.NotWritable -> Notice("Not written: ${result.reason}.", tone = Tone.ATTENTION)
        AcceptResult.Busy -> Notice("Another write for this athlete is still running.", tone = Tone.ATTENTION)
        AcceptResult.Stale ->
            Notice(
                "Not written: this suggestion is out of date (the plan, its settings, the fitness anchor or the threshold " +
                    "setting changed since the analysis); it is being analysed again.",
                tone = Tone.ATTENTION,
            )
    }
}
