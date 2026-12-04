package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.runningcoach.app.REMOVED_WORKOUT
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.Suggestion
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing

// Column weights of the diff's date, Now and Proposed columns.
private const val DATE_WEIGHT = 1.5f
private const val TITLE_WEIGHT = 2f

/**
 * An Away card's plan diff (SPEC AC 62): each workout it changes with its date, its title now and what it becomes, a
 * removal marked in the error colour; in three columns, or below the Medium width each row stacked, Now above Proposed
 * (DESIGN "Window sizes"); then its notes ([awayCardNotes]), such as its goal line (AC 214).
 */
@Composable
internal fun AwayCardBody(suggestion: Suggestion) {
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    Inset {
        Column(verticalArrangement = Arrangement.spacedBy(if (stacked) Spacing.s else Spacing.xs)) {
            if (stacked) {
                suggestion.planDiff.forEach { StackedRow(it) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    Muted("Date", Modifier.weight(DATE_WEIGHT))
                    Muted("Now", Modifier.weight(TITLE_WEIGHT))
                    Muted("Proposed", Modifier.weight(TITLE_WEIGHT))
                }
                suggestion.planDiff.forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                        Text(line.label, Modifier.weight(DATE_WEIGHT), style = DataStyles.table)
                        Text(line.now, Modifier.weight(TITLE_WEIGHT), style = DataStyles.table)
                        Proposed(line, Modifier.weight(TITLE_WEIGHT))
                    }
                }
            }
        }
    }
    awayCardNotes(suggestion).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

/** One diff row at a narrow width: its date, then its title now above what it becomes. */
@Composable
private fun StackedRow(line: PlanDiffLine) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        Text(line.label, style = DataStyles.table)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Muted("Now")
            Text(line.now, style = DataStyles.table)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Muted("Proposed")
            Proposed(line)
        }
    }
}

/** What a diff row's workout becomes: its new title, or [REMOVED_WORKOUT] in the error colour for a removal. */
@Composable
private fun Proposed(
    line: PlanDiffLine,
    modifier: Modifier = Modifier,
) {
    val color = if (line.proposed == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Text(line.proposed ?: REMOVED_WORKOUT, modifier, style = DataStyles.table, color = color)
}
