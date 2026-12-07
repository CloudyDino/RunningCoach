package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.aiPrompt
import com.runningcoach.app.methodId
import com.runningcoach.app.valueChange
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.Change
import com.runningcoach.domain.DiffLine
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ChipSpec
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.FilterPill
import com.runningcoach.ui.components.GroupCard
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Kbd
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.ext
import java.time.LocalDate

private const val REPORT_INJURY = "Report injury or illness"

private const val EXTERNAL_PLAN_TEXT =
    "This plan wasn't built by RunningCoach, or intervals.icu could not read some of its workouts (a paced step has no " +
        "zone label, or a workout has no steps), so its zones and volume are uncertain and its suggestions are advisory only."

/**
 * The suggestions page as a triage list (DESIGN "Suggestions"): the write rule, stated once for [athleteName], and the
 * one method question; then the suggestions that can be accepted, grouped by kind behind a filter row ([triage]), several
 * volume trims as one row, and the advisory rest collapsed under "For information". Each row opens to its card, with
 * Accept and Reject. The Realign card, automatic or opened from an Away card, is [realign]'s (SPEC AC 77, 133); each
 * receipt offers [onViewCalendar].
 */
@Composable
fun SuggestionsScreen(
    holder: SuggestionsHolder,
    realign: RealignHolder,
    athleteName: String? = null,
    onViewCalendar: (() -> Unit)? = null,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
    // An analysis whose inputs changed on another tab runs again as soon as it is shown.
    LaunchedEffect(state.stale) { holder.analyseIfStale() }
    // Leaving the page drops any confirmation left on it, so nothing out of sight stays ready to write.
    DisposableEffect(holder) { onDispose { holder.cancelThreshold() } }
    val context = state.context
    var reporting by remember { mutableStateOf(false) }
    val planName = context?.folders?.firstOrNull { it.id == (state.selectedFolderId ?: context.folderId) }?.name
    // The plan picker names the plan; the header leaves it out then, so the actions keep their room at 1440 (QA-25).
    val pickerShown = context != null && context.folders.isNotEmpty()
    Page(
        "Suggestions",
        context = athleteName,
        contextDetail = planName.takeUnless { pickerShown },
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
            if (context?.activeInjury == null && !reporting) {
                // Below the Expanded width the header keeps only the icon, with its name as the tooltip.
                if (LocalWindowWidth.current >= Breakpoints.Expanded) {
                    AppButton(REPORT_INJURY, { reporting = true }, kind = ButtonKind.GHOST, icon = AppIcons.Heart)
                } else {
                    IconAction(AppIcons.Heart, REPORT_INJURY, { reporting = true })
                }
            }
            AppButton("Analyse again", { holder.analyse() }, icon = AppIcons.Refresh, enabled = !state.loading)
        },
    ) {
        state.error?.let { ErrorText(it) }
        if (context != null) {
            WriteRule(athleteName)
            if (context.folderId != null && !context.methodKnown) MethodQuestion(planName, holder)
            context.calendar?.let { CalendarNotice(it) }
        }
        InjuryRow(context?.activeInjury, reporting, { reporting = it }, holder)
        context?.record?.let { GoalRow(it, holder) }
        state.result?.let { AcceptResultView(it, athleteName, onViewCalendar) }
        state.revision?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
        val realignShown = realigning.open || realigning.result != null
        if (context != null && !state.loading) {
            // The automatic card is the Realign card, with its race date or options, gate and write; shown again after
            // each analysis, it stays as the user left it for the same layoff.
            context.suggestions.filter { it.action is SuggestionAction.Realign }.forEach { suggestion ->
                LaunchedEffect(suggestion.fingerprint) { realign.show(context, suggestion) }
            }
            val onRealign: () -> Unit = { realign.show(context, null) }
            TriageList(
                context.suggestions,
                context.fullyLabelled,
                state.writing,
                holder,
                onRealign,
                context.folderId != null,
                state.replace,
                athleteName,
                context.calendar,
            ) { showRealign ->
                if (showRealign && realignShown) RealignCard(realign, athleteName, onViewCalendar)
            }
        } else if (realignShown) {
            RealignCard(realign, athleteName, onViewCalendar)
        }
    }
    state.confirming?.let { ThresholdConfirm(it, holder) }
}

/**
 * Why the list is empty: the analysed plan passes every rule, or, with no plan to analyse ([planShown] false), that no
 * plan is applied (QA-9); with calendar workouts read ([calendar]) beside it or in its place, that they pass too.
 */
internal fun noSuggestionsText(
    planShown: Boolean,
    calendar: CalendarCheck? = null,
): String {
    val calendarRead = calendar != null && calendar.upcoming > calendar.unreadable.size
    return when {
        planShown && calendarRead -> "The plan and your calendar workouts pass every rule for the runs and wellness on record."
        planShown -> "The plan passes every rule for the runs and wellness on record."
        calendarRead -> "Your calendar workouts pass every check for the runs and wellness on record."
        else -> "No plan is applied. Create one on the Plan page, and its suggestions show here."
    }
}

/**
 * The calendar workouts that are not part of a plan, said once ([calendarNoticeText]): their checks are not a plan's, and
 * which could not be read ([unreadableText]).
 */
@Composable
private fun CalendarNotice(check: CalendarCheck) {
    Notice(calendarNoticeText(check), icon = AppIcons.Calendar)
    unreadableText(check.unreadable)?.let { Notice(it, tone = Tone.ATTENTION, icon = AppIcons.Warning) }
}

/** An Away card's Realign action, [open], when the card offers it (SPEC AC 77): only on a plan that is realigned. */
internal fun awayRealignAction(
    suggestion: Suggestion,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (suggestion.action as? SuggestionAction.ReviseForAway)?.realignOffered == true }

/** The write rule, stated once: Accept writes to [athleteName]'s calendar, after showing what it adds and removes; then the keys. */
@Composable
private fun WriteRule(athleteName: String?) {
    val text =
        buildAnnotatedString {
            val rule = writeRuleText(athleteName)
            val name = calendarOf(athleteName).removeSuffix(" calendar")
            val at = rule.indexOf(name)
            append(rule)
            if (athleteName != null && at >= 0) addStyle(SpanStyle(fontWeight = FontWeight.Medium), at, at + name.length)
        }
    Notice(text) {
        if (LocalWindowWidth.current >= Breakpoints.Medium) KeyHints()
    }
}

/** The list's keys, as hints: J and K move, A opens the card to review, R rejects. */
@Composable
private fun KeyHints() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        listOf(listOf("J", "K") to "move", listOf("A") to "review", listOf("R") to "reject").forEachIndexed { i, (keys, what) ->
            if (i > 0) Muted("·")
            keys.forEach { Kbd(it) }
            Muted(what)
        }
    }
}

/** Asked while the folder's method is unknown, once: its suggestions cannot be accepted until one is chosen (AC 63). */
@Composable
private fun MethodQuestion(
    planName: String?,
    holder: SuggestionsHolder,
) {
    Notice(methodQuestion(planName), tone = Tone.ATTENTION, icon = AppIcons.Warning) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            MethodId.entries.forEach { method ->
                AppButton(method.displayName, { holder.chooseMethod(method) })
            }
        }
    }
}

/**
 * The filter row and the groups it shows of [suggestions] ([triage]): [realign] the Realign card's slot, first; each
 * kind of actionable suggestion; and the advisory ones collapsed under "For information", its one line saying why
 * ([informationReason], from whether the plan is [fullyLabelled]). [onRealign] opens the Realign card from an Away card,
 * showing To review, where it sits; an Away card shows what its Apply rewrites in [athleteName]'s intervals.icu, as
 * [replace] read it. The filter, open rows and keys are [TriageListState]'s.
 */
@Composable
private fun TriageList(
    suggestions: List<Suggestion>,
    fullyLabelled: Boolean,
    writing: Boolean,
    holder: SuggestionsHolder,
    onRealign: () -> Unit,
    planShown: Boolean,
    replace: ReplaceRead?,
    athleteName: String?,
    calendar: CalendarCheck?,
    realign: @Composable (shown: Boolean) -> Unit,
) {
    val sorted = remember(suggestions) { triage(suggestions) }
    // The Realign card stands for its suggestion, so no row repeats it.
    val groups = sorted.groups.filter { it.kind != REALIGN_KIND }
    val information = sorted.information.filter { it.action !is SuggestionAction.Realign }
    val realigns =
        sorted.groups
            .firstOrNull { it.kind == REALIGN_KIND }
            ?.suggestions
            ?.size ?: 0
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
        RowActions(writing, holder, {
            list.showRealign()
            onRealign()
        }, list.opened, list.focused, list::toggle, replace, athleteName)
    val shown = visibleGroups(sorted.copy(groups = groups), filter)
    val order = triageRowOrder(shown, list.openBatches, information, information.isNotEmpty() && filter == TriageFilter.Information)
    val onKey by rememberUpdatedState { shortcut: Shortcut -> list.onKey(shortcut, order) { holder.reject(it) } }
    val shortcuts = LocalShortcuts.current
    DisposableEffect(shortcuts) {
        shortcuts?.screen = { onKey(it) }
        onDispose { shortcuts?.screen = null }
    }
    if (suggestions.isEmpty()) {
        realign(true)
        Panel(Modifier.fillMaxWidth()) {
            Text("No suggestions", style = MaterialTheme.typography.titleMedium)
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
    realign(filter == TriageFilter.ToReview || filter == TriageFilter.Kind(REALIGN_KIND))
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
 * What every row of the list shares: whether a write is in flight ([writing]), the [holder] its Accept and Reject call,
 * the Away card's [onRealign], which rows are [opened], which one J and K have [focused], how one is opened or closed
 * ([toggle]), and what an Away card's Apply replaces ([replace]) in [athleteName]'s intervals.icu.
 */
private class RowActions(
    val writing: Boolean,
    val holder: SuggestionsHolder,
    val onRealign: () -> Unit,
    val opened: Set<String>,
    val focused: String?,
    val toggle: (Suggestion) -> Unit,
    val replace: ReplaceRead?,
    val athleteName: String?,
)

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
            .semantics { selected = focused },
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
    val holder = rows.holder
    Text(suggestion.reason, Modifier.widthIn(max = 760.dp), style = MaterialTheme.typography.bodyMedium)
    val threshold = suggestion.threshold
    if (threshold != null) {
        // The title already shows the setting and the anchor's T pace, in the display unit.
        ThresholdBasisView(threshold)
    } else if (suggestion.planDiff.isNotEmpty()) {
        AwayCardBody(suggestion, awayRealignAction(suggestion, rows.onRealign))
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
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
        itemVerticalAlignment = Alignment.Bottom,
    ) {
        when (cardButton(suggestion)) {
            CardButton.ACCEPT ->
                if (suggestion.writable) {
                    // An Away card applies only what its card shows it replaces, once that is read.
                    val enabled = !rows.writing && (!revising || rows.replace?.prompt != null)
                    AppButton(
                        if (revising) "Apply" else "Accept",
                        { holder.accept(suggestion) },
                        kind = ButtonKind.PRIMARY,
                        enabled = enabled,
                    )
                }
            CardButton.NONE -> Unit
        }
        // Reject is secondary; an advisory card is only set aside, as it was never going to be written.
        AppButton(if (suggestion.writable) "Reject" else "Dismiss", { holder.reject(suggestion) }, kind = ButtonKind.GHOST)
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

/**
 * The athlete's injury or illness, compact: an active one with Mark resolved; while [reporting], the form that reports
 * one from a start date or resolves the active one on a date, neither after today. Report sits in the page header.
 */
@Composable
private fun InjuryRow(
    active: InjuryReport?,
    reporting: Boolean,
    setReporting: (Boolean) -> Unit,
    holder: SuggestionsHolder,
) {
    val date = remember { mutableStateOf<LocalDate?>(null) }
    var note by remember { mutableStateOf("") }
    if (!reporting) {
        if (active != null) {
            Notice(
                "Injury or illness since ${formatDisplayDate(active.startDate)}: ${active.note}",
                tone = Tone.ATTENTION,
                icon = AppIcons.Heart,
            ) {
                AppButton("Mark resolved", { setReporting(true) })
            }
        }
        return
    }
    Panel(Modifier.fillMaxWidth()) {
        Text(if (active == null) REPORT_INJURY else "Mark resolved", style = MaterialTheme.typography.titleSmall)
        Muted("Reporting one pauses quality sessions and adds return-to-run suggestions.")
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
                    setReporting(false)
                },
                kind = ButtonKind.PRIMARY,
                enabled = date.value != null,
            )
            AppButton("Cancel", { setReporting(false) }, kind = ButtonKind.GHOST)
        }
    }
}

/**
 * The analysed plan's goal as one compact row, which it can be given or changed at any time (SPEC AC 83); none for a plan
 * with no race to set a goal for.
 */
@Composable
internal fun GoalRow(
    record: PlanRecord,
    holder: SuggestionsHolder,
) {
    if (!PlanType.valueOf(record.planType).hasRace) return
    val goalSec = record.goalTimeSec
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        Panel(Modifier.fillMaxWidth()) {
            Text(if (goalSec == null) "Set goal" else "Edit goal", style = MaterialTheme.typography.titleSmall)
            GoalEditor(goalSec, holder) { editing = false }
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
        AppButton(if (goalSec == null) "Set goal" else "Edit goal", { editing = true }, kind = ButtonKind.GHOST)
    }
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
    // The changed words take the text variant; their tint keeps the bright colour.
    val colors =
        when (line.change) {
            Change.ADDED -> ext.successText to ext.success
            Change.REMOVED -> MaterialTheme.colorScheme.error to MaterialTheme.colorScheme.error
            Change.SAME -> null
        }
    val text =
        buildAnnotatedString {
            append(line.text.ifEmpty { " " })
            if (colors != null) {
                val mark = SpanStyle(color = colors.first, background = colors.second.copy(alpha = DIFF_TINT_ALPHA))
                line.spans.forEach { addStyle(mark, it.first, it.last + 1) }
            }
        }
    Text(text, style = DataStyles.text, color = MaterialTheme.colorScheme.onSurface)
}
