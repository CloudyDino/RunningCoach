package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.LocalDate

/** Two fields side by side, or stacked below the Compact width so nothing overflows. */
@Composable
internal fun FieldRow(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) = Split(
    LocalWindowWidth.current < Breakpoints.Compact,
    1f,
    1f,
    first,
    second,
    gap = Spacing.l,
    stackedGap = Spacing.xl,
    equalHeight = false,
)

/**
 * A first and a last day under one [label], as two [DateField]s taking any date in a [FieldRow], with one shared [error]
 * under both.
 */
@Composable
fun DateRangeField(
    label: String,
    first: LocalDate?,
    last: LocalDate?,
    onFirst: (LocalDate) -> Unit,
    onLast: (LocalDate) -> Unit,
    error: String? = null,
) {
    Labelled(label, error = error) {
        FieldRow(
            { DateField("First day", first, onFirst, { true }) },
            { DateField("Last day", last, onLast, { true }) },
        )
    }
}
