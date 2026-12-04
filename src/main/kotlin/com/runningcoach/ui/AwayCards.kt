package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.REMOVED_WORKOUT
import com.runningcoach.domain.Suggestion
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing

// Column weights of the diff's date, Now and Proposed columns.
private const val DATE_WEIGHT = 1.5f
private const val TITLE_WEIGHT = 2f

/**
 * An Away card's plan diff (SPEC AC 62): each workout it changes with its date, its title now and what it becomes, a
 * removal marked in the error colour; then its notes ([awayCardNotes]), such as its goal line (AC 214).
 */
@Composable
internal fun AwayCardBody(suggestion: Suggestion) {
    Inset {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Muted("Date", Modifier.weight(DATE_WEIGHT))
                Muted("Now", Modifier.weight(TITLE_WEIGHT))
                Muted("Proposed", Modifier.weight(TITLE_WEIGHT))
            }
            suggestion.planDiff.forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    Text(line.label, Modifier.weight(DATE_WEIGHT), style = DataStyles.table)
                    Text(line.now, Modifier.weight(TITLE_WEIGHT), style = DataStyles.table)
                    val color =
                        if (line.proposed ==
                            REMOVED_WORKOUT
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    Text(line.proposed, Modifier.weight(TITLE_WEIGHT), style = DataStyles.table, color = color)
                }
            }
        }
    }
    awayCardNotes(suggestion).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

/** Asks before a revised plan replaces the applied one [info] names (SPEC AC 69); nothing is written until confirmed. */
@Composable
internal fun RevisionReplaceDialog(
    info: ReplaceInfo,
    holder: SuggestionsHolder,
) {
    ConfirmDialog(
        "Replace the applied plan?",
        revisionReplaceText(info),
        "Replace",
        { holder.confirmReplace() },
        holder::declineReplace,
        confirmKind = ButtonKind.DANGER_FILLED,
    )
}
