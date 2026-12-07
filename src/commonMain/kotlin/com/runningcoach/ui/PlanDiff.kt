package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.runningcoach.app.REMOVED_WORKOUT
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.ui.components.ChipSpec
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext

// Column weights of the diff's label (a date or a week), Now and Proposed columns.
private const val LABEL_WEIGHT = 1.5f
private const val TITLE_WEIGHT = 2f

/**
 * A plan diff, an Away card's by workout or a Realign card's by week (SPEC AC 62, 144): each row's [label] (its column
 * headed [labelHeader]), what it is now and what it becomes, a removal marked in the error colour; in three columns, or
 * below the Medium width each row stacked, Now above Proposed (DESIGN "Window sizes").
 */
@Composable
internal fun PlanDiff(
    lines: List<PlanDiffLine>,
    labelHeader: String,
) {
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    Inset {
        Column(verticalArrangement = Arrangement.spacedBy(if (stacked) Spacing.s else Spacing.xs)) {
            if (stacked) {
                lines.forEach { StackedRow(it) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    Muted(labelHeader, Modifier.weight(LABEL_WEIGHT))
                    Muted("Now", Modifier.weight(TITLE_WEIGHT))
                    Muted("Proposed", Modifier.weight(TITLE_WEIGHT))
                }
                lines.forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                        Text(line.label, Modifier.weight(LABEL_WEIGHT), style = DataStyles.table)
                        Text(line.now, Modifier.weight(TITLE_WEIGHT), style = DataStyles.table)
                        Proposed(line, Modifier.weight(TITLE_WEIGHT))
                    }
                }
            }
        }
    }
}

/**
 * An Away card's diff by date as chips (SPEC AC 62): each workout it changes, under its [labelHeader] column, struck
 * through and then what it becomes, [REMOVED_WORKOUT] for a removal; below the Medium width each date sits above its
 * change.
 */
@Composable
internal fun PlanDiffChips(
    lines: List<PlanDiffLine>,
    labelHeader: String,
) {
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    val neutral = MaterialTheme.colorScheme.outline
    Inset {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            if (!stacked) Muted(labelHeader)
            lines.forEach { line ->
                val change =
                    @Composable { m: Modifier ->
                        WorkoutChange(
                            listOf(ChipSpec(line.now, neutral)),
                            listOfNotNull(line.proposed?.let { ChipSpec(it, neutral) }),
                            m,
                            emptyText = REMOVED_WORKOUT,
                        )
                    }
                if (stacked) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                        Text(line.label, style = DataStyles.table)
                        change(Modifier)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                        Text(
                            line.label,
                            Modifier.weight(LABEL_WEIGHT),
                            style = DataStyles.table,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        change(Modifier.weight(2 * TITLE_WEIGHT))
                    }
                }
            }
        }
    }
}

/** [this] chip as drawn: in its zone's colour, the race colour for a race, else the neutral outline colour. */
@Composable
internal fun ChipWorkout.spec(): ChipSpec =
    ChipSpec(
        title,
        when {
            race -> ext.race
            zone != null -> ext.zone(zone)
            else -> MaterialTheme.colorScheme.outline
        },
    )

/** One diff row at a narrow width: its label, then what it is now above what it becomes. */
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
