package com.runningcoach.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinutes
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.format
import kotlin.math.abs
import kotlin.math.roundToInt

/** How [this] chip is drawn: a done or unplanned run is tinted, a missed workout dashed, anything else outlined. */
val DayEntry.look: ChipLook
    get() =
        when (state) {
            EntryState.COMPLETED, EntryState.UNPLANNED -> ChipLook.DONE
            EntryState.MISSED -> ChipLook.MISSED
            EntryState.PLANNED, EntryState.EXCUSED, EntryState.NOTE, EntryState.UNSHARED -> ChipLook.PLANNED
        }

/**
 * The figure on [this] chip in [units]: the run's distance once done, else the planned distance or time; a non-run
 * workout uses its planned duration. A missed workout says `missed` instead under its title, but keeps its figure on a
 * [singleLine] chip; a workout of a plan that is not applied says so after it (move SPEC AC 11). Null when there is none.
 */
fun DayEntry.chipMeta(
    units: Units,
    singleLine: Boolean = false,
): String? {
    val figure =
        when {
            state == EntryState.MISSED && !singleLine -> "missed"
            state == EntryState.EXCUSED && !singleLine -> EXCUSED
            isNonRunWorkout -> plannedTimeSec?.let(::formatMinutes)
            look == ChipLook.DONE && activity?.distanceM != null -> units.distanceWithUnit(activity.distanceM)
            plannedDistanceM != null -> units.distanceWithUnit(plannedDistanceM)
            plannedTimeSec != null -> formatMinutes(plannedTimeSec)
            else -> null
        }
    return if (notApplied) listOfNotNull(figure, NOT_APPLIED).joinToString(" · ") else figure
}

/** An explicitly non-running WORKOUT event; an unknown event type keeps the existing display behaviour. */
internal val CalendarEvent.isNonRunWorkout: Boolean
    get() = category == CalendarEvent.WORKOUT && type != null && type !in RUN_TYPES

/** Whether [this] entry is a WORKOUT event with an explicit non-running type. */
internal val DayEntry.isNonRunWorkout: Boolean get() = event?.isNonRunWorkout == true

/** How a chip marks a replaced plan's workout not run while ill ([EntryState.EXCUSED], QA-19). */
const val EXCUSED = "excused"

/** How a chip says, to assistive technology, that it is a planned workout on a day a sick or injured span restricts. */
const val RESTRICTED_DAY = "on a restricted day"

/** How a chip says, to assistive technology, that it is being dragged or shown moved elsewhere. */
const val MOVING = "moving"

/**
 * How a chip, span bar or agenda row says it is the one whose detail shows. Their semantics carry the selected state too,
 * but the browser's mirror writes that as aria-selected, which ARIA does not allow on a button, so screen readers there
 * never announce it (axe's aria-allowed-attr, a known gap); the label says it instead.
 */
const val SELECTED = "selected"

/** [this] entry's status in words, which its chip otherwise shows only by its look (tinted, outlined or dashed). */
val DayEntry.statusLabel: String
    get() =
        when (state) {
            EntryState.COMPLETED -> "done"
            EntryState.MISSED -> "missed"
            EntryState.EXCUSED -> EXCUSED
            EntryState.PLANNED -> "planned"
            EntryState.UNPLANNED -> "done, not in the plan"
            EntryState.NOTE -> "calendar note"
            EntryState.UNSHARED -> "not a run"
        }

/**
 * [this] entry's chip or agenda card as assistive technology reads it: its title, date, kind, figure and status in
 * words, then whether its plan is not applied, how far off target it ran, whether its day restricts training, whether
 * it is [moving] and whether it is [selected], as in "Easy 8 km, Wed 9 Dec, Easy, 13 km, planned, selected".
 */
fun DayEntry.spokenLabel(
    units: Units,
    moving: Boolean = false,
    selected: Boolean = false,
): String =
    listOfNotNull(
        title,
        date.format(Dates.weekdayDayMonth),
        kindLabel.takeIf { it != title },
        copy(notApplied = false).chipMeta(units, singleLine = true),
        statusLabel,
        NOT_APPLIED.lowercase().takeIf { notApplied },
        offTargetLabel(units)?.let { "off target, $it" },
        RESTRICTED_DAY.takeIf { deEmphasised },
        MOVING.takeIf { moving },
        SELECTED.takeIf { selected },
    ).joinToString(", ")

/** What the drawer says of an [EntryState.EXCUSED] workout. */
const val EXCUSED_DETAIL = "Not run on a day you were sick or injured, from a plan since replaced; not counted as missed."

/** The title of an activity the intervals.icu API shares without its type: a Strava import. */
const val UNSHARED_TITLE = "Strava activity"

/** What the drawer says of an [EntryState.UNSHARED] activity. */
const val UNSHARED_DETAIL = "Details aren't shared through the intervals.icu API."

/** How a chip and the drawer mark a workout of a plan that is not applied (move SPEC AC 11). */
const val NOT_APPLIED = "Not applied"

/** How the drawer marks a run of the applied plan's workout while another plan is shown (move SPEC AC 12). */
const val FROM_APPLIED_PLAN = "From your applied plan"

/** What kind of entry [this] is in words: Race, its zone, Run, Note, Activity or Workout. */
val DayEntry.kindLabel: String
    get() =
        when {
            race -> "Race"
            zone != null -> zone.displayName
            state == EntryState.UNPLANNED -> "Run"
            state == EntryState.NOTE -> "Note"
            state == EntryState.UNSHARED -> "Activity"
            else -> "Workout"
        }

/** [this] done workout's [paceMissSecPerMi] in words and [units], as in `12 s/mi fast`; null when it ran on target. */
fun DayEntry.offTargetLabel(units: Units): String? =
    paceMissSecPerMi?.let { miss ->
        val seconds = (abs(miss) * units.metres / METERS_PER_MILE).roundToInt()
        "$seconds s/${units.distanceLabel} ${if (miss < 0) "fast" else "slow"}"
    }

/**
 * The colour of [entry]'s chip: race, zone, easy for an unplanned run, the theme outline for an activity that is not a
 * run, neutral for an unknown workout or a note.
 */
@Composable
fun entryColor(entry: DayEntry): Color =
    when {
        entry.race -> ext.race
        entry.zone != null -> ext.zone(entry.zone)
        entry.state == EntryState.UNPLANNED -> ext.zone(Zone.E)
        entry.state == EntryState.UNSHARED -> MaterialTheme.colorScheme.outline
        else -> ext.zoneRest
    }

/** [entry] as a [WorkoutChip] in the current units; a clickable one reads as [spokenLabel], [moving] and [selected] or not. */
@Composable
fun EntryChip(
    entry: DayEntry,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    singleLine: Boolean = false,
    selected: Boolean = false,
    moving: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) = WorkoutChip(
    entry.title,
    entry.chipMeta(LocalUnits.current, singleLine),
    entryColor(entry),
    entry.look,
    modifier,
    offTarget = entry.offTargetLabel(LocalUnits.current),
    compact = compact,
    singleLine = singleLine,
    selected = selected,
    description = onClick?.let { entry.spokenLabel(LocalUnits.current, moving, selected) },
    onClick = onClick,
    enabled = enabled,
)
