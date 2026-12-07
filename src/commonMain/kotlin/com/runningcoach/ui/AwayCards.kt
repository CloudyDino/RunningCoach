package com.runningcoach.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.runningcoach.domain.Suggestion
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Tone

/**
 * An Away card's plan diff (SPEC AC 62): each workout it changes with its date, struck through and then what it becomes
 * ([PlanDiffChips]); then its notes
 * ([awayCardNotes]), such as its goal line (AC 214) and the later-race note, and, when [onRealign] is set, the Realign
 * action that opens the Realign card instead (AC 77).
 */
@Composable
internal fun AwayCardBody(
    suggestion: Suggestion,
    onRealign: (() -> Unit)? = null,
) {
    PlanDiffChips(suggestion.planDiff, "Date")
    awayCardNotes(suggestion).forEach {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    onRealign?.let { AppButton("Realign", it) }
}

/**
 * What an Away or Realign card's Apply rewrites in [athleteName]'s intervals.icu, as [read] (SPEC AC 69, 146): after
 * [CALENDAR_CHANGED] once a write found the calendar changed since; [REPLACE_UNREAD] when it couldn't be read, so Apply
 * is off; nothing before it is read.
 */
@Composable
internal fun ApplyRewrites(
    read: ReplaceRead?,
    athleteName: String?,
) {
    val prompt =
        read?.prompt ?: run {
            if (read != null) ErrorText(REPLACE_UNREAD)
            return
        }
    if (read.changed) Notice(CALENDAR_CHANGED, tone = Tone.ATTENTION)
    Text(applyRewritesText(prompt.info, athleteName), style = MaterialTheme.typography.bodyMedium)
}
