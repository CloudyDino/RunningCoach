package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.FormSize
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.DayOfWeek

internal val METHOD_DETAILS =
    mapOf(
        MethodId.DANIELS to "Phased build, E/M/T/I/R paces, distance-based",
        MethodId.SINGLES to "Sub-threshold most days, time-based",
    )

/**
 * The fitness anchor section's line while paces are [estimate]d from the easy runs (QA-1): the typical [easyPace] it
 * reads and the VDOT it gives, and how to set them from a real effort instead.
 */
internal fun estimatedAnchorText(
    estimate: AnchorCandidate,
    easyPace: Double?,
    units: Units,
): String {
    val from = easyPace?.let { " (typical ${units.pace(it)})" }.orEmpty()
    return "No race or hard effort yet, so paces are estimated from your easy runs$from: VDOT " +
        "${formatOneDecimal(AnchorSelector.anchorVdot(estimate))}. Enter a race result or tick a hard effort to set them " +
        "from a real effort."
}

@Composable
internal fun Stepper(
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .height(if (windowClass.compact) TouchTarget.field else 38.dp)
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, colors.outline, MaterialTheme.shapes.small)
            .background(colors.background),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StepperButton("−", "Fewer runs per week", value > min) { onChange(value - 1) }
        Text("$value", Modifier.width(28.dp), style = DataStyles.control, textAlign = TextAlign.Center)
        StepperButton("+", "More runs per week", value < max) { onChange(value + 1) }
    }
}

@Composable
private fun StepperButton(
    text: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    // In a phone frame each button is a whole touch target.
    val phone = windowClass.compact
    Box(
        Modifier
            .size(if (phone) TouchTarget.min else FormSize.stepperButton, if (phone) TouchTarget.field else FormSize.control)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (!enabled) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = if (enabled) MaterialTheme.colorScheme.onSurface else ext.faint)
    }
}

/**
 * A weekday's available toggle; a limited one, with its [limitedLabel] as the tooltip, is marked by a quieter fill (SPEC
 * AC 60).
 */
@Composable
internal fun DayToggle(
    day: DayOfWeek,
    available: Boolean,
    limitedLabel: String?,
    onClick: () -> Unit,
) {
    if (limitedLabel != null) {
        WithTooltip(limitedLabel) { DayToggleBox(day, available, limited = true, onClick) }
    } else {
        DayToggleBox(day, available, limited = false, onClick)
    }
}

@Composable
private fun DayToggleBox(
    day: DayOfWeek,
    available: Boolean,
    limited: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fill =
        when {
            !available -> colors.background
            limited -> colors.surfaceVariant
            else -> colors.primaryContainer
        }
    Box(
        Modifier
            .size(44.dp, if (windowClass.compact) TouchTarget.floor else 34.dp)
            .clip(MaterialTheme.shapes.small)
            .background(fill)
            .border(1.dp, if (available) colors.primary else colors.outline, MaterialTheme.shapes.small)
            .toggleable(available, role = Role.Checkbox, onValueChange = { onClick() })
            .semantics { contentDescription = "${dayName(day)} available" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            dayLabel(day),
            style =
                MaterialTheme.typography.bodySmall.copy(
                    fontWeight = if (available) FontWeight.Medium else FontWeight.Normal,
                    textDecoration = if (available) null else TextDecoration.LineThrough,
                ),
            color = if (available) colors.onSurface else colors.onSurfaceVariant,
        )
    }
}

/**
 * The lookback's likely races and workouts with a tick box each, the rest behind "Show all" (SPEC AC 113); ticked
 * runs count as hard efforts for the anchor.
 */
@Composable
internal fun HardEfforts(
    state: GeneratorState,
    onToggleHardEffort: (String) -> Unit,
) {
    val units = LocalUnits.current
    val touch = windowClass.compact
    val rows = state.hardEffortRows
    // With no real effort to anchor on, an estimate from the easy runs included (QA-1), every run is offered to tick.
    val noEffort = state.selectedAnchor == null || state.anchorEstimated
    var expanded by remember(rows.shown.isEmpty(), noEffort) {
        mutableStateOf(rows.shown.isEmpty() && noEffort)
    }
    val runs = if (expanded) state.recentRuns else rows.shown
    if (state.recentRuns.isEmpty()) {
        Muted("No recent runs.")
        return
    }
    if (rows.shown.isEmpty() && !expanded) {
        Muted("No races or workouts found — Show all ${state.recentRuns.size} runs to pick one")
    }
    DataTable(
        listOf(
            TableColumn("Date", CellKind.CAPTION, width = 52.dp),
            TableColumn("Run", CellKind.TEXT, weight = 1f),
            TableColumn("", CellKind.TAG),
            TableColumn("Distance", CellKind.NUMERIC),
            TableColumn("Time", CellKind.NUMERIC, width = 64.dp),
        ),
        runs.map { run ->
            val c = runCells(run, units)
            listOf(c.date, c.name, if (run.race) "Race" else "", c.distance, c.time)
        },
        header = false,
        hairlines = false,
        leading = { i ->
            val checked = runs[i].id in state.hardEffortIds
            val colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary)
            if (touch) {
                // Material's box reports its 24 dp; in a phone frame the whole [TouchTarget.min] square is the tick box.
                Box(
                    Modifier
                        .size(TouchTarget.min)
                        .toggleable(checked, role = Role.Checkbox) { onToggleHardEffort(runs[i].id) },
                    contentAlignment = Alignment.Center,
                ) { Checkbox(checked = checked, onCheckedChange = null, colors = colors) }
            } else {
                Checkbox(checked = checked, onCheckedChange = { onToggleHardEffort(runs[i].id) }, colors = colors)
            }
        },
        onRowClick = { onToggleHardEffort(runs[it].id) },
        // On a phone each run is a two-line row, its name whole (P2).
        list = windowClass.phone,
    )
    // Collapsing hides runs only when some are not likely races or workouts.
    if (rows.hidden > 0) {
        AppButton(
            if (expanded) "Show likely races and workouts" else "Show all ${state.recentRuns.size} runs",
            { expanded = !expanded },
            kind = ButtonKind.GHOST,
        )
    }
}

internal fun dayLabel(day: DayOfWeek): String =
    day.name
        .take(3)
        .lowercase()
        .replaceFirstChar { it.uppercase() }

internal fun dayName(day: DayOfWeek): String = day.name.lowercase().replaceFirstChar { it.uppercase() }

/** The placeholder of every race and goal time field (`parseRaceTime`). */
internal const val RACE_TIME_PLACEHOLDER = "h:mm:ss"
