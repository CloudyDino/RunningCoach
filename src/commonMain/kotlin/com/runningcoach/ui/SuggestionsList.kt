package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.aiPrompt
import com.runningcoach.app.methodId
import com.runningcoach.app.valueChange
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ChipSpec
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.FilterPill
import com.runningcoach.ui.components.GroupCard
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.LocalTime
import kotlinx.datetime.format

/** The plan [context] analysed, or the one picked since ([selectedFolderId]), by name. */
internal fun analysedPlanName(
    context: AnalysisContext?,
    selectedFolderId: Long?,
): String? = context?.folders?.firstOrNull { it.id == (selectedFolderId ?: context.folderId) }?.name

/** Whether the Suggestions header shows its plan picker: once an analysis lists the owner's plans. */
internal fun planPickerShown(context: AnalysisContext?): Boolean = context != null && context.folders.isNotEmpty()

/**
 * The Suggestions page's header actions (DESIGN "Suggestions"): when the shown analysis finished ([analysedAt]), the plan
 * picker once [context] lists the owner's plans, whose [onFolder] analyses another, [beforeAnalyse] (such as Report
 * injury), and Analyse again ([onAnalyse]).
 */
@Composable
internal fun SuggestionsHeaderActions(
    analysedAt: LocalTime?,
    context: AnalysisContext?,
    selectedFolderId: Long?,
    onFolder: (Long) -> Unit,
    onAnalyse: () -> Unit,
    analyseEnabled: Boolean,
    pickerEnabled: Boolean = true,
    beforeAnalyse: @Composable () -> Unit = {},
) {
    analysedAt?.let { Muted("Analysed ${it.format(Dates.time)}") }
    if (context != null && planPickerShown(context)) {
        val selected = context.folders.firstOrNull { it.id == (selectedFolderId ?: context.folderId) }
        // Only the analysed plan's record is read, so only its label names a method.
        val method = context.record?.methodId
        Dropdown<FolderSnapshot?>(
            context.folders,
            selected,
            { f -> f?.let { pickerLabel(it, if (it.id == context.folderId) method else null) } ?: "Choose a plan" },
            { folder -> folder?.let { onFolder(it.id) } },
            Modifier.widthIn(max = 280.dp),
            prefix = "Plan",
            enabled = pickerEnabled,
        )
    }
    beforeAnalyse()
    AppButton("Analyse again", onAnalyse, icon = AppIcons.Refresh, enabled = analyseEnabled)
}

/**
 * The calendar workouts that are not part of a plan, said once ([calendarNoticeText]): their checks are not a plan's, and
 * which could not be read ([unreadableText]).
 */
@Composable
internal fun CalendarNotice(check: CalendarCheck) {
    Notice(calendarNoticeText(check), icon = AppIcons.Calendar)
    unreadableText(check.unreadable)?.let { Notice(it, tone = Tone.ATTENTION, icon = AppIcons.Warning) }
}

/**
 * Asked while the folder's method is unknown, once: its suggestions cannot be accepted until one is chosen (AC 63);
 * [onChoose] records the method picked.
 */
@Composable
internal fun MethodQuestion(
    planName: String?,
    onChoose: (MethodId) -> Unit,
    enabled: Boolean = true,
) {
    Notice(methodQuestion(planName), tone = Tone.ATTENTION, icon = AppIcons.Warning) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            MethodId.entries.forEach { method ->
                AppButton(method.displayName, { onChoose(method) }, enabled = enabled)
            }
        }
    }
}

/**
 * The filter row and the groups it shows of [suggestions] ([triage]): [realign] the Realign card's slot, first; each
 * kind of actionable suggestion; and the advisory ones collapsed under "For information", its one line saying why
 * ([informationReason], from whether the plan is [fullyLabelled]). [onRealign] opens the Realign card from an Away card,
 * showing To review, where it sits; an Away card shows what its Apply rewrites in [athleteName]'s intervals.icu, as
 * [replace] read it. With no Realign card ([realign] null), a Realign suggestion is a row like any other. [actions] are
 * each card's Accept and Reject. The filter, open rows and keys are [TriageListState]'s.
 */
@Composable
internal fun TriageList(
    suggestions: List<Suggestion>,
    fullyLabelled: Boolean,
    actions: SuggestionActions,
    onRealign: (() -> Unit)?,
    planShown: Boolean,
    replace: ReplaceRead?,
    athleteName: String?,
    calendar: CalendarCheck?,
    realign: (@Composable (shown: Boolean) -> Unit)?,
) {
    val sorted = remember(suggestions) { triage(suggestions) }
    // The Realign card stands for its suggestion, so no row repeats it.
    val carded = realign != null
    val groups = sorted.groups.filter { !carded || it.kind != REALIGN_KIND }
    val information = sorted.information.filter { !carded || it.action !is SuggestionAction.Realign }
    val realigns =
        if (!carded) {
            0
        } else {
            sorted.groups
                .firstOrNull { it.kind == REALIGN_KIND }
                ?.suggestions
                ?.size ?: 0
        }
    val list = remember { TriageListState() }
    val filter = list.filter
    // Once a filter's last card is rejected, the list goes back to To review and says so.
    val available =
        groups.map { TriageFilter.Kind(it.kind) }.toSet() +
            listOfNotNull(
                TriageFilter.Kind(REALIGN_KIND).takeIf { realigns > 0 },
                TriageFilter.Information.takeIf { information.isNotEmpty() },
            )
    LaunchedEffect(available) { list.follow(available) }
    val rows =
        RowActions(
            actions,
            onRealign?.let { open ->
                {
                    list.showRealign()
                    open()
                }
            },
            list.opened,
            list.focused,
            list::toggle,
            replace,
            athleteName,
        )
    val shown = visibleGroups(sorted.copy(groups = groups), filter)
    val order = triageRowOrder(shown, list.openBatches, information, information.isNotEmpty() && filter == TriageFilter.Information)
    val onKey by rememberUpdatedState { shortcut: Shortcut ->
        list.onKey(shortcut, order) { if (actions.rejectEnabled) actions.reject(it) }
    }
    val shortcuts = LocalShortcuts.current
    DisposableEffect(shortcuts) {
        shortcuts?.screen = { onKey(it) }
        onDispose { shortcuts?.screen = null }
    }
    if (suggestions.isEmpty()) {
        realign?.invoke(true)
        Panel(Modifier.fillMaxWidth()) {
            Text("No suggestions", Modifier.asHeading(), style = MaterialTheme.typography.titleMedium)
            Muted(noSuggestionsText(planShown, calendar), small = false)
        }
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        FilterPill("To review", sorted.toReview, filter == TriageFilter.ToReview) { list.select(TriageFilter.ToReview) }
        if (realigns > 0) {
            val kind = TriageFilter.Kind(REALIGN_KIND)
            FilterPill(REALIGN_KIND, realigns, filter == kind) { list.select(kind) }
        }
        groups.forEach { group ->
            val kind = TriageFilter.Kind(group.kind)
            FilterPill(group.kind, group.suggestions.size, filter == kind) { list.select(kind) }
        }
        if (information.isNotEmpty()) {
            FilterPill("For information", information.size, filter == TriageFilter.Information) { list.select(TriageFilter.Information) }
        }
    }
    list.note?.let { Muted(it, small = false) }
    realign?.invoke(filter == TriageFilter.ToReview || filter == TriageFilter.Kind(REALIGN_KIND))
    if (filter == TriageFilter.ToReview && sorted.toReview == 0) {
        val what = if (planShown) "this plan" else "your calendar workouts"
        Muted("Nothing to accept for $what; what the analysis found is under For information.", small = false)
    }
    shown.forEach { group ->
        GroupCard(group.title, group.suggestions.size) {
            val batch = trimBatch(group)
            batch?.let { TrimBatchRow(it, rows, group.kind in list.openBatches) { list.toggleBatch(group.kind) } }
            val rest = group.suggestions.filterNot { batch != null && it in batch.suggestions }
            rest.forEachIndexed { i, s ->
                if (i > 0 || batch != null) Hairline()
                SuggestionRow(s, rows)
            }
        }
    }
    if (information.isNotEmpty() && filter !is TriageFilter.Kind) {
        InformationGroup(information, fullyLabelled, filter == TriageFilter.Information, rows) {
            list.select(if (filter == TriageFilter.Information) TriageFilter.ToReview else TriageFilter.Information)
        }
    }
}

/**
 * What a card's buttons do, on the desktop or the web: [accept] and [reject] it, whether each can be pressed now
 * ([acceptEnabled], false while a write is in flight; [rejectEnabled]), and why a writable card can't be accepted here,
 * if so ([acceptUnavailable]), said in place of its Accept.
 */
internal class SuggestionActions(
    val accept: (Suggestion) -> Unit,
    val reject: (Suggestion) -> Unit,
    val acceptEnabled: Boolean,
    val rejectEnabled: Boolean = true,
    val acceptUnavailable: (Suggestion) -> String? = { null },
)

/**
 * What every row of the list shares: its card's [actions], the Away card's [onRealign], which rows are [opened], which
 * one J and K have [focused], how one is opened or closed ([toggle]), and what an Away card's Apply replaces ([replace])
 * in [athleteName]'s intervals.icu.
 */
private class RowActions(
    val actions: SuggestionActions,
    val onRealign: (() -> Unit)?,
    val opened: Set<String>,
    val focused: String?,
    val toggle: (Suggestion) -> Unit,
    val replace: ReplaceRead?,
    val athleteName: String?,
)

/**
 * The analysed plan's goal as one compact row, which it can be given or changed at any time (SPEC AC 83); none for a plan
 * with no race to set a goal for.
 */
@Composable
internal fun GoalRow(
    record: PlanRecord,
    onSave: (Int) -> Unit,
    enabled: Boolean = true,
) {
    if (PlanType.entries.firstOrNull { it.name == record.planType }?.hasRace != true) return
    val goalSec = record.goalTimeSec
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        Panel(Modifier.fillMaxWidth()) {
            Text(if (goalSec == null) "Set goal" else "Edit goal", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
            GoalEditor(goalSec, onSave, enabled) { editing = false }
        }
        return
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (goalSec != null) {
            Text("Race goal", style = MaterialTheme.typography.bodyMedium)
            Text(formatDuration(goalSec.toLong()), style = DataStyles.table)
            // Said only once a layoff has moved the goal (QA-23).
            if (record.goalBeforeLayoff != null) Muted("A layoff moves the goal, never the pace bands.")
        } else {
            Muted("No race goal is set for this plan.", small = false)
        }
        AppButton(if (goalSec == null) "Set goal" else "Edit goal", { editing = true }, kind = ButtonKind.GHOST, enabled = enabled)
    }
}

/** [GoalRow] saving with [holder]. */
@Composable
internal fun GoalRow(
    record: PlanRecord,
    holder: SuggestionsHolder,
) = GoalRow(record, { holder.setGoal(it) })

/** An `h:mm:ss` or `m:ss` field storing the plan's goal with [onSave], starting from [goalSec]; [onDone] closes it. */
@Composable
private fun GoalEditor(
    goalSec: Int?,
    onSave: (Int) -> Unit,
    enabled: Boolean,
    onDone: () -> Unit,
) {
    var time by remember { mutableStateOf(goalSec?.let { formatDuration(it.toLong()) }.orEmpty()) }
    val seconds = parseGoalTime(time)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Field("Goal time", time, { time = it }, Modifier.weight(1f), placeholder = RACE_TIME_PLACEHOLDER, error = goalTimeError(time))
        AppButton(
            "Save",
            {
                seconds?.let(onSave)
                onDone()
            },
            kind = ButtonKind.PRIMARY,
            enabled = enabled && seconds != null,
        )
        AppButton("Cancel", onDone, kind = ButtonKind.GHOST)
    }
}

/**
 * The advisory suggestions, collapsed under one line saying why RunningCoach writes none of them ([informationReason]);
 * [expanded] lists them, and [onToggle] shows or hides them.
 */
@Composable
private fun InformationGroup(
    advisory: List<Suggestion>,
    fullyLabelled: Boolean,
    expanded: Boolean,
    rows: RowActions,
    onToggle: () -> Unit,
) {
    val reason = informationReason(advisory, fullyLabelled)
    val content: (@Composable ColumnScope.() -> Unit)? =
        if (!expanded) {
            null
        } else {
            {
                if (!fullyLabelled) Muted(EXTERNAL_PLAN_TEXT, Modifier.padding(horizontal = Spacing.section, vertical = Spacing.l))
                advisory.forEachIndexed { i, s ->
                    if (i > 0 || !fullyLabelled) Hairline()
                    SuggestionRow(s, rows, groupReason = reason)
                }
            }
        }
    GroupCard("For information", advisory.size, note = reason, trailing = {
        AppButton(if (expanded) "Hide" else "Show", onToggle, kind = ButtonKind.GHOST)
    }, content = content)
}

/**
 * Several week cards as one row ([trimBatchTitle]): the first change's chips, how many more, and Review, which lists
 * each week to accept on its own ([TRIM_BATCH_NOTE]) while [open]; [onToggle] opens or closes it.
 */
@Composable
private fun TrimBatchRow(
    batch: TrimBatch,
    rows: RowActions,
    open: Boolean,
    onToggle: () -> Unit,
) {
    val neutral = ext.zoneE
    Column {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.section, vertical = Spacing.l),
            horizontalArrangement = Arrangement.spacedBy(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).widthIn(min = Spacing.section * ROW_TITLE_MIN)) {
                Text(
                    trimBatchTitle(batch, LocalUnits.current),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Muted(if (open) TRIM_BATCH_NOTE else trimBatchProblem(batch.suggestions))
            }
            val (before, after) = batch.first ?: (null to null)
            if (before != null && after != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    WorkoutChange(listOf(ChipSpec(before, neutral)), listOf(ChipSpec(after, neutral)))
                    Muted("+${batch.runs - 1} more")
                }
            }
            AppButton(if (open) "Hide" else "Review", onToggle)
        }
        if (open) {
            batch.suggestions.forEach { s ->
                Hairline()
                SuggestionRow(s, rows)
            }
        }
    }
}

/** How strongly the row J and K focused is tinted with the primary colour. */
private const val FOCUSED_TINT_ALPHA = 0.08f

/** A row's title column is at least this many section gaps wide before the row wraps. */
private const val ROW_TITLE_MIN = 14

/**
 * One suggestion's row: its date, its plain title and short reason, and Review, which opens its card; an advisory card
 * opened in the "For information" group says why only when its group's line, [groupReason], does not.
 */
@Composable
private fun SuggestionRow(
    s: Suggestion,
    rows: RowActions,
    groupReason: String? = null,
) {
    val open = s.fingerprint in rows.opened
    val focused = s.fingerprint == rows.focused
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(focused) { if (focused) view.bringIntoView() }
    Column(
        Modifier
            .bringIntoViewRequester(view)
            .then(if (focused) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = FOCUSED_TINT_ALPHA)) else Modifier)
            // One group, its title, reason and Review read together, selected while J and K have it.
            .semantics {
                isTraversalGroup = true
                selected = focused
            },
    ) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.section, vertical = Spacing.l),
            horizontalArrangement = Arrangement.spacedBy(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            // A fixed slot, so the titles of a group line up.
            Box(Modifier.width(TriageSize.dayLabel)) { rowTag(s)?.let { Tag(it) } }
            Column(Modifier.weight(1f).widthIn(min = Spacing.section * ROW_TITLE_MIN)) {
                Text(
                    rowTitle(s, LocalUnits.current),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Muted(rowDetail(s), maxLines = 1)
            }
            AppButton(if (open) "Hide" else "Review", { rows.toggle(s) })
        }
        if (open) {
            Column(
                Modifier.fillMaxWidth().padding(start = Spacing.section, end = Spacing.section, bottom = Spacing.xxl),
                verticalArrangement = Arrangement.spacedBy(Spacing.l),
            ) {
                SuggestionDetail(s, rows, showWhy = groupReason == null || cardSaysWhy(s, groupReason))
            }
        }
    }
}

/**
 * An opened suggestion: its reason, its change ([ThresholdBasisView], [AwayCardBody], [DiffView] with its notes, or its value change), its
 * citation in small muted text, why it is advisory when [showWhy], what an Away card's Apply rewrites ([ApplyRewrites]),
 * and the button its action asks for ([cardButton]), Reject, and Copy for AI.
 */
@Composable
private fun SuggestionDetail(
    suggestion: Suggestion,
    rows: RowActions,
    showWhy: Boolean,
) {
    val clipboard = LocalClipboardManager.current
    val actions = rows.actions
    Text(suggestion.reason, Modifier.widthIn(max = 760.dp), style = MaterialTheme.typography.bodyMedium)
    val threshold = suggestion.threshold
    if (threshold != null) {
        // The title already shows the setting and the anchor's T pace, in the display unit.
        ThresholdBasisView(threshold)
    } else if (suggestion.planDiff.isNotEmpty()) {
        AwayCardBody(suggestion, rows.onRealign?.let { awayRealignAction(suggestion, it) })
    } else if (suggestion.before != null && suggestion.after != null) {
        DiffView(suggestion)
        // Such as the deviations accepted for the workout, which the edit drops (move SPEC AC 152).
        suggestion.notes.forEach { Muted(it) }
    } else if (suggestion.currentValue != null || suggestion.proposedValue != null) {
        Text(valueChange(suggestion), style = DataStyles.table)
    }
    if (suggestion.calendarWorkout) Muted(if (suggestion.weekEdits.isEmpty()) CALENDAR_CARD_NOTE else CALENDAR_WEEK_CARD_NOTE)
    Muted(suggestion.citation)
    if (!suggestion.writable && showWhy) Notice(advisoryNotice(suggestion), transparent = true)
    val revising = suggestion.writable && suggestion.action is SuggestionAction.ReviseForAway
    if (revising) ApplyRewrites(rows.replace, rows.athleteName)
    val unavailable = actions.acceptUnavailable(suggestion).takeIf { suggestion.writable && cardButton(suggestion) == CardButton.ACCEPT }
    // An Away card applies only what its card shows it replaces, once that is read.
    val accept: (@Composable (Modifier) -> Unit)? =
        if (suggestion.writable && cardButton(suggestion) == CardButton.ACCEPT && unavailable == null) {
            { m ->
                AppButton(
                    if (revising) "Apply" else "Accept",
                    { actions.accept(suggestion) },
                    m,
                    kind = ButtonKind.PRIMARY,
                    enabled = actions.acceptEnabled && (!revising || rows.replace?.prompt != null),
                )
            }
        } else {
            null
        }
    // Reject is secondary; an advisory card is only set aside, as it was never going to be written.
    val reject: @Composable (Modifier) -> Unit = { m ->
        AppButton(
            if (suggestion.writable) "Reject" else "Dismiss",
            { actions.reject(suggestion) },
            m,
            kind = ButtonKind.GHOST,
            enabled = actions.rejectEnabled,
        )
    }
    val copy: @Composable () -> Unit = {
        AppButton(
            "Copy for AI",
            { clipboard.setText(AnnotatedString(aiPrompt(suggestion))) },
            kind = ButtonKind.GHOST,
            icon = AppIcons.Copy,
        )
    }
    if (windowClass.compact) {
        // On a phone the card's foot is one row of Reject and Accept, each half the width and well apart, so the wrong
        // one is hard to tap; Copy for AI sits under them.
        unavailable?.let { Muted(it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            reject(Modifier.weight(1f))
            accept?.invoke(Modifier.weight(1f))
        }
        copy()
        return
    }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
        itemVerticalAlignment = Alignment.Bottom,
    ) {
        unavailable?.let { Muted(it) }
        accept?.invoke(Modifier)
        reject(Modifier)
        // From the Medium width the AI action sits apart, at the row's end.
        if (LocalWindowWidth.current >= Breakpoints.Medium) Spacer(Modifier.weight(1f))
        copy()
    }
}
