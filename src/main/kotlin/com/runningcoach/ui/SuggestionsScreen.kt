package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.ThresholdResult
import com.runningcoach.app.aiPrompt
import com.runningcoach.app.suggestionTitle
import com.runningcoach.app.valueChange
import com.runningcoach.domain.Change
import com.runningcoach.domain.DiffLine
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.formatRaceTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.cardTitle
import com.runningcoach.ui.theme.ext

private val GOAL_FIELD_WIDTH = 160.dp

/** What the threshold confirmation must say about what changes and what does not (SPEC AC 88). */
private const val THRESHOLD_CONFIRM_TEXT =
    "Workouts carry explicit pace ranges and will not change. Zone colouring of past runs will change."

private const val NO_RECORD_GOAL_TEXT =
    "Goals are kept only for plans built in RunningCoach or whose method you chose here, and this plan is neither."

private const val EXTERNAL_PLAN_TEXT =
    "This plan wasn't built by RunningCoach, or intervals.icu could not read some of its workouts (a paced step has no " +
        "zone label, or a workout has no steps), so its zones and volume are uncertain and its suggestions are advisory only."

/** The suggestions page: folder and method choice, injury reports, suggestion cards with Accept/Reject, and the last result. */
@Composable
fun SuggestionsScreen(holder: SuggestionsHolder) {
    val state by holder.state.collectAsState()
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
            if (context != null && context.folders.isNotEmpty()) {
                val selected = context.folders.firstOrNull { it.id == (state.selectedFolderId ?: context.folderId) }
                Dropdown<FolderSnapshot?>(
                    context.folders,
                    selected,
                    { it?.name ?: "Choose a plan" },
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
        InjuryPanel(context?.activeInjury, holder)
        state.result?.let { AcceptResultView(it) }
        state.thresholdResult?.let { ThresholdResultView(it) }
        if (context != null && !state.loading) {
            if (context.suggestions.isEmpty()) {
                Panel(Modifier.fillMaxWidth()) {
                    Text("No suggestions", style = MaterialTheme.typography.titleMedium)
                    Muted("The plan passes every rule for the runs and wellness on record.", small = false)
                }
            }
            context.suggestions.forEach { suggestion ->
                // Rule 0's own card (no target workout) offers setting a goal instead of Accept while none is set (AC 86).
                val goalCard = suggestion.ruleId == RuleIds.rule(0) && suggestion.targetWorkoutId == null
                val noGoal = goalCard && context.record?.goalTimeSec == null
                SuggestionCard(
                    suggestion,
                    canAccept = suggestion.writable && !state.writing,
                    holder,
                    noGoal = noGoal,
                    canSetGoal = context.record != null,
                )
            }
        }
    }
    state.confirming?.threshold?.let { ThresholdConfirm(it, holder) }
}

/** Shown while the folder's method is unknown: its suggestions cannot be accepted until one is chosen (AC 63). */
@Composable
private fun MethodChooser(holder: SuggestionsHolder) {
    Notice("This plan's training method is unknown; choose it to enable Accept.", tone = Tone.ATTENTION) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            MethodId.entries.forEach { method ->
                AppButton(method.displayName, { holder.chooseMethod(method) })
            }
        }
    }
}

/** Reports an injury from a start date, or resolves the active one on a date; dates are `YYYY-MM-DD`. */
@Composable
private fun InjuryPanel(
    active: InjuryReport?,
    holder: SuggestionsHolder,
) {
    var open by remember { mutableStateOf(false) }
    var date by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val parsedDate = parseIsoDateOrNull(date)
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
            Field(if (active == null) "Start date" else "Resolved on", date, { date = it }, Modifier.weight(1f), placeholder = "YYYY-MM-DD")
            if (active == null) Field("Note", note, { note = it }, Modifier.weight(2f), placeholder = "For example: sore left calf")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                if (active == null) "Report" else "Resolve",
                {
                    if (parsedDate != null) {
                        if (active == null) holder.reportInjury(parsedDate, note.trim()) else holder.resolveInjury(parsedDate)
                    }
                    date = ""
                    note = ""
                    open = false
                },
                kind = ButtonKind.PRIMARY,
                enabled = parsedDate != null,
            )
            AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST)
        }
    }
}

/** One suggestion; a goal card with [noGoal] offers "Set goal" when [canSetGoal] and no Accept. */
@Composable
private fun SuggestionCard(
    suggestion: Suggestion,
    canAccept: Boolean,
    holder: SuggestionsHolder,
    noGoal: Boolean,
    canSetGoal: Boolean,
) {
    val clipboard = LocalClipboardManager.current
    Panel(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(suggestionTitle(suggestion), style = MaterialTheme.typography.cardTitle)
            Tag(if (suggestion.writable) "Actionable" else "Advisory", if (suggestion.writable) Tone.PRIMARY else Tone.NEUTRAL)
            val target = suggestion.targetDate?.let { " · $it" }.orEmpty()
            Text("${suggestion.ruleId}$target", style = DataStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(suggestion.reason, Modifier.widthIn(max = 760.dp), style = MaterialTheme.typography.bodyMedium)
        suggestion.threshold?.let { ThresholdBasisView(it) }
        if (suggestion.before != null && suggestion.after != null) {
            DiffView(suggestion)
        } else if (suggestion.currentValue != null || suggestion.proposedValue != null) {
            Text(valueChange(suggestion), style = DataStyles.table)
        }
        Muted(suggestion.citation)
        if (!suggestion.writable) Notice("Advisory only: RunningCoach will not write this change.")
        if (noGoal && !canSetGoal) Muted(NO_RECORD_GOAL_TEXT)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            when {
                !noGoal -> AppButton("Accept", { holder.accept(suggestion) }, kind = ButtonKind.PRIMARY, enabled = canAccept)
                canSetGoal -> SetGoal(holder)
            }
            AppButton("Reject", { holder.reject(suggestion) })
            AppButton(
                "Copy for AI",
                { clipboard.setText(AnnotatedString(aiPrompt(suggestion))) },
                kind = ButtonKind.GHOST,
                icon = AppIcons.Copy,
            )
        }
    }
}

/** What a threshold card rests on: its anchor, that anchor's T pace, the plan's own T pace and the current setting (SPEC AC 87). */
@Composable
private fun ThresholdBasisView(basis: ThresholdBasis) {
    val units = LocalUnits.current
    val pace = { secPerMi: Double? -> secPerMi?.let(units::pace) ?: MISSING }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        Text(
            "Anchor: ${basis.anchorName}, ${basis.anchorDate.format(Dates.dayMonthYear)}, ${distanceLabel(basis.distanceM)} in " +
                "${formatRaceTime(basis.timeSec.toLong())} (VDOT ${formatOneDecimal(basis.vdot)})",
            style = DataStyles.table,
        )
        Text(
            "T pace ${pace(basis.tPaceSecPerMi)} · plan's T pace ${pace(basis.planTPaceSecPerMi)} · " +
                "current setting ${pace(basis.settingSecPerMi)}",
            style = DataStyles.table,
        )
    }
}

/** Asks before writing the threshold card's T pace to intervals.icu (SPEC AC 88); nothing is sent until confirmed. */
@Composable
private fun ThresholdConfirm(
    basis: ThresholdBasis,
    holder: SuggestionsHolder,
) {
    val units = LocalUnits.current
    val from = basis.settingSecPerMi?.let(units::pace) ?: "not set"
    AlertDialog(
        onDismissRequest = holder::cancelThreshold,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Change the Run threshold pace?", style = MaterialTheme.typography.titleMedium) },
        text = {
            Text(
                "intervals.icu's Run threshold pace, shared by Run, TrailRun and VirtualRun, changes from $from to " +
                    "${units.pace(basis.tPaceSecPerMi)}. $THRESHOLD_CONFIRM_TEXT",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = { AppButton("Change threshold", { holder.confirmThreshold() }, kind = ButtonKind.PRIMARY) },
        dismissButton = { AppButton("Cancel", holder::cancelThreshold, kind = ButtonKind.GHOST) },
    )
}

@Composable
private fun ThresholdResultView(result: ThresholdResult) {
    when (result) {
        is ThresholdResult.Success ->
            Notice("Run threshold pace written to intervals.icu and read back.", tone = Tone.SUCCESS, icon = AppIcons.Check)
        is ThresholdResult.Failure -> Notice(result.message, tone = Tone.DANGER)
        ThresholdResult.Busy -> Notice("Another write for this athlete is still running.", tone = Tone.ATTENTION)
    }
}

/** "Set goal", which opens an inline `h:mm:ss` or `m:ss` field storing the plan's goal. */
@Composable
private fun SetGoal(holder: SuggestionsHolder) {
    var open by remember { mutableStateOf(false) }
    var time by remember { mutableStateOf("") }
    if (!open) {
        AppButton("Set goal", { open = true }, kind = ButtonKind.PRIMARY)
        return
    }
    val seconds = parseFinishTime(time)
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Field(
            "Goal time",
            time,
            { time = it },
            Modifier.width(GOAL_FIELD_WIDTH),
            placeholder = "h:mm:ss",
            error = if (time.isNotBlank() && seconds == null) "Enter h:mm:ss or m:ss" else null,
        )
        AppButton(
            "Save",
            {
                seconds?.let { holder.setGoal(it.toInt()) }
                time = ""
                open = false
            },
            kind = ButtonKind.PRIMARY,
            enabled = seconds != null,
        )
        AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST)
    }
}

/** Now and Proposed side by side (stacked when narrow); removed lines red, added lines green. */
@Composable
private fun DiffView(suggestion: Suggestion) {
    val lines = suggestion.diff()
    val now = lines.filter { it.change != Change.ADDED }
    val proposed = lines.filter { it.change != Change.REMOVED }
    // Below the Medium width Now and Proposed stack.
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    val pane: @Composable (String, List<DiffLine>, Modifier) -> Unit = { title, list, m ->
        Column(
            m
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.background)
                .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
                .padding(horizontal = Spacing.l, vertical = Spacing.ml),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            Muted(title)
            list.forEach { line ->
                val color =
                    when (line.change) {
                        Change.ADDED -> ext.success
                        Change.REMOVED -> MaterialTheme.colorScheme.error
                        Change.SAME -> null
                    }.takeIf { line.text.isNotBlank() }
                Text(
                    line.text.ifEmpty { " " },
                    Modifier
                        .then(
                            if (color !=
                                null
                            ) {
                                Modifier.clip(MaterialTheme.shapes.extraSmall).background(color.copy(alpha = 0.12f))
                            } else {
                                Modifier
                            },
                        ).padding(horizontal = Spacing.xs),
                    style = DataStyles.text,
                    color = color ?: MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
    if (stacked) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            pane("Now", now, Modifier.fillMaxWidth())
            Icon(
                AppIcons.ArrowRight,
                null,
                Modifier.padding(Spacing.xs).size(16.dp).rotate(90f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            pane("Proposed", proposed, Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            pane("Now", now, Modifier.weight(1f).fillMaxHeight())
            Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                Icon(AppIcons.ArrowRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            pane("Proposed", proposed, Modifier.weight(1f).fillMaxHeight())
        }
    }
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
                "Not written: the plan or its settings changed since the analysis; it is being analysed again.",
                tone = Tone.ATTENTION,
            )
    }
}
