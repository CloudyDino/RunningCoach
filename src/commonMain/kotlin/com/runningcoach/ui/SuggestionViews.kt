package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.runningcoach.app.CalendarCheck
import com.runningcoach.domain.Change
import com.runningcoach.domain.DiffLine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Kbd
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext

internal const val REPORT_INJURY = "Report injury or illness"

internal const val EXTERNAL_PLAN_TEXT =
    "This plan wasn't built by RunningCoach, or intervals.icu could not read some of its workouts (a paced step has no " +
        "zone label, or a workout has no steps), so its zones and volume are uncertain and its suggestions are advisory only."

/**
 * Why the list is empty: the analysed plan passes every rule, or, with no plan to analyse ([planShown] false), that no
 * plan is applied (QA-9).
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

/** An Away card's Realign action, [open], when the card offers it (SPEC AC 77): only on a plan that is realigned. */
internal fun awayRealignAction(
    suggestion: Suggestion,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (suggestion.action as? SuggestionAction.ReviseForAway)?.realignOffered == true }

/**
 * The write rule, stated once: Accept writes to [athleteName]'s calendar, after showing what it adds and removes; then the
 * keys, where they work.
 */
@Composable
internal fun WriteRule(athleteName: String?) {
    val text =
        buildAnnotatedString {
            val rule = writeRuleText(athleteName)
            val name = calendarOf(athleteName).removeSuffix(" calendar")
            val at = rule.indexOf(name)
            append(rule)
            if (athleteName != null && at >= 0) addStyle(SpanStyle(fontWeight = FontWeight.Medium), at, at + name.length)
        }
    Notice(text) {
        // The keys work only where the app handles them, so a browser without them shows none.
        if (LocalWindowWidth.current >= Breakpoints.Medium && LocalShortcuts.current != null) KeyHints()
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

/** What a threshold card rests on ([thresholdBasisLines]), in the display unit. */
@Composable
internal fun ThresholdBasisView(basis: ThresholdBasis) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        thresholdBasisLines(basis, LocalUnits.current).forEach { Text(it, style = DataStyles.table) }
    }
}

/** How strongly a changed span is tinted behind its text. */
private const val DIFF_TINT_ALPHA = 0.12f

/**
 * Now and Proposed side by side (stacked when narrow), each in an [Inset]; within a changed line only its changed
 * spans are marked, removed red and added green, and unchanged lines stay plain (SPEC AC 118).
 */
@Composable
internal fun DiffView(suggestion: Suggestion) {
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
