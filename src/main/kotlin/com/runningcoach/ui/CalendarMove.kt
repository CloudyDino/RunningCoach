package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.Rule
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatMinutes
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** The drawer's action that opens the move's date picker (move SPEC AC 1). */
internal const val MOVE_TO = "Move to…"

/** The date picker's label. */
internal const val MOVE_DATE_LABEL = "Move to"

/** A preview's line when the move breaks no rule (move SPEC AC 26). */
internal const val NO_RULE_CONFLICTS = "No rule conflicts"

/** The control that accepts a preview's violations (move SPEC AC 65). */
internal const val ACCEPT_DEVIATION = "Accept deviation"

/** The deviation's reason field. */
internal const val DEVIATION_REASON = "Reason"

/** The reason field's hint when an edit, a paste among them, would take it past its length, so it was not taken (AC 66). */
internal const val REASON_TOO_LONG = "That would make the reason longer than ${PlanDeviations.MAX_REASON_LENGTH} characters."

/** What the drawer says once a move was written and read back as written (move SPEC AC 115). */
internal const val MOVED_AND_VERIFIED = "Moved and verified."

/** [change] as a preview lists it: the session's title and its dates, `Easy 5 mi: Thu 10 Dec → Sat 12 Dec` (move SPEC AC 22, 23). */
internal fun moveLine(change: MoveChange): String =
    "${change.title}: ${change.from.toJavaLocalDate().format(
        Dates.weekdayDayMonth,
    )} → ${change.to.toJavaLocalDate().format(Dates.weekdayDayMonth)}"

/** [week]'s planned volume before and after the move, in [unit], distances in [units] (move SPEC AC 24). */
internal fun weekVolumeLine(
    week: MoveWeekVolume,
    unit: VolumeUnit,
    units: Units,
): String {
    val volume = { v: Double -> if (unit == VolumeUnit.DISTANCE_M) units.distanceWithUnit(v) else formatMinutes(v) }
    return "Week of ${week.monday.toJavaLocalDate().format(Dates.weekdayDayMonth)}: ${volume(week.before)} → ${volume(week.after)}"
}

/** The drawer's line for a deviation stored for its workout (move SPEC AC 114). */
internal fun deviationLine(deviation: AcceptedDeviation): String =
    "Deviation accepted: ${Rule.problemOf(deviation.label)} — ${deviation.reason}"

/** The day whose grid cell, by its bounds in [cells], holds [point]; null outside the grid (move SPEC AC 18, 20). */
internal fun dropTarget(
    cells: Map<LocalDate, Rect>,
    point: Offset,
): LocalDate? = cells.entries.firstOrNull { point in it.value }?.key

/**
 * A chip dragged to move its workout (move SPEC AC 18): [entry]'s, at [bounds] as the drag began, grabbed at [grab]
 * inside it, the pointer now at [point]; all in root coordinates.
 */
internal data class ChipDrag(
    val entry: DayEntry,
    val bounds: Rect,
    val grab: Offset,
    val point: Offset,
) {
    /** Where the dragged copy's top-left is: under the pointer, held where the chip was grabbed. */
    val topLeft: Offset get() = point - grab

    /** This drag once the pointer moved [by]. */
    fun movedBy(by: Offset): ChipDrag = copy(point = point + by)

    companion object {
        /** A drag of [entry]'s chip at [bounds], grabbed at [at] inside it. */
        fun start(
            entry: DayEntry,
            bounds: Rect,
            at: Offset,
        ): ChipDrag = ChipDrag(entry, bounds, at, bounds.topLeft + at)
    }
}

/** A chip on the grid, by its date and its workout's id: the key of its lifted copy. */
internal typealias ChipKey = Pair<LocalDate, Long?>

/** The key of [entry]'s chip. */
internal fun chipKey(entry: DayEntry): ChipKey = entry.date to entry.workout?.id

/**
 * A moved session's chip on its way: a copy of [entry]'s, lifted from its bounds [from] to [to], those of the chip whose
 * slot it takes in a swap, else of the place a chip moved into the day would take.
 */
internal data class SwapFlight(
    val entry: DayEntry,
    val from: Rect,
    val to: Rect,
) {
    /** The key of the chip it is a copy of. */
    val key: ChipKey get() = chipKey(entry)

    /** This copy flying back to its own chip, as it does once a drag leaves its day. */
    fun home(): SwapFlight = copy(to = from)
}

/**
 * The sessions the grid shows on their new dates for [move] (move SPEC AC 22; user feedback 2026-12-05), a move of one
 * session's as a swap's: while a date is checked, those a move there would move ([guessedMove], by [movable]); then the
 * preview's while it is open or saving; then a saved move's ([MoveState.landing]) until the grid is read again; none
 * once [MoveState.overlaid] ended.
 */
internal fun shownMove(
    move: MoveState?,
    weeks: List<CalendarWeek>,
    movable: (DayEntry) -> Boolean,
): List<MoveChange> {
    if (move == null || !move.overlaid) return emptyList()
    move.preview?.let { return it.check.changes }
    val to = move.to
    if (move.checking && to != null) return guessedMove(weeks, move.date, move.workoutId, to, movable)
    return move.landing
}

/**
 * [weeks] with each week's planned distance as it would be after [changes], the sessions the grid shows on their new
 * dates ([shownMove]; QA-20): each moved session's planned distance, read from its chip on its old date, leaves that
 * week and joins the one it moves into, so the week column follows the preview's "37.5 → 48.2 mi". Done and missed
 * counts, and the chips themselves, stay as read.
 */
internal fun previewWeeks(
    weeks: List<CalendarWeek>,
    changes: List<MoveChange>,
): List<CalendarWeek> {
    if (changes.isEmpty()) return weeks
    val delta = mutableMapOf<LocalDate, Double>()
    changes.forEach { change ->
        val distance = chipOf(weeks, change.from.toJavaLocalDate(), change.workoutId)?.plannedDistanceM ?: return@forEach
        delta.merge(mondayOnOrBefore(change.from.toJavaLocalDate()), -distance, Double::plus)
        delta.merge(mondayOnOrBefore(change.to.toJavaLocalDate()), distance, Double::plus)
    }
    return weeks.map { week ->
        delta[week.monday]?.let { week.copy(plannedDistanceM = (week.plannedDistanceM + it).coerceAtLeast(0.0)) } ?: week
    }
}

/**
 * What the move of workout [workoutId] from [from] to [to] on [weeks] would move, before its check says: a swap with the
 * chip there that a move swaps with ([swapPartner]), else the one session; none when its chip is not on the grid.
 */
internal fun guessedMove(
    weeks: List<CalendarWeek>,
    from: LocalDate,
    workoutId: Long,
    to: LocalDate,
    movable: (DayEntry) -> Boolean,
): List<MoveChange> {
    val entry = chipOf(weeks, from, workoutId) ?: return emptyList()
    val partner = swapPartner(weeks, to, entry, movable)
    val partnerId =
        partner?.workout?.id
            ?: return listOf(MoveChange(workoutId, workoutId, entry.title, from.toKotlinLocalDate(), to.toKotlinLocalDate()))
    return listOf(
        MoveChange(workoutId, partnerId, entry.title, from.toKotlinLocalDate(), to.toKotlinLocalDate()),
        MoveChange(partnerId, workoutId, partner.title, to.toKotlinLocalDate(), from.toKotlinLocalDate()),
    )
}

/**
 * The chip on [day] that a move of [moved]'s chip there swaps with (move SPEC AC 22): the day's one workout, when it
 * may move ([movable]); none on [moved]'s own day or a day holding no workout, or more than one, which the move check
 * blocks.
 */
internal fun swapPartner(
    weeks: List<CalendarWeek>,
    day: LocalDate,
    moved: DayEntry,
    movable: (DayEntry) -> Boolean,
): DayEntry? {
    if (day == moved.date) return null
    val workouts =
        weeks
            .asSequence()
            .flatMap { it.days }
            .filter { it.date == day }
            .flatMap { it.entries }
            .filter { it.workout != null }
            .toList()
    return workouts.singleOrNull()?.takeIf(movable)
}

/**
 * The flight of the chip [drag] hovers to swap with, its pointer over [day] (user feedback 2026-12-05): that chip, by
 * its bounds in [chips], flies to the dragged chip's place at once, during the drag; none over a day with no chip to
 * swap with ([swapPartner]) or while that chip is not laid out.
 */
internal fun hoverFlight(
    drag: ChipDrag,
    day: LocalDate?,
    weeks: List<CalendarWeek>,
    chips: Map<Pair<LocalDate, Long>, Rect>,
    movable: (DayEntry) -> Boolean,
): SwapFlight? {
    val partner = day?.let { swapPartner(weeks, it, drag.entry, movable) } ?: return null
    val from = partner.workout?.let { chips[partner.date to it.id] } ?: return null
    return SwapFlight(partner, from, drag.bounds)
}

/** The chip of workout [workoutId] on [date] in [weeks]. */
private fun chipOf(
    weeks: List<CalendarWeek>,
    date: LocalDate,
    workoutId: Long,
): DayEntry? =
    weeks
        .asSequence()
        .flatMap { it.days }
        .filter { it.date == date }
        .flatMap { it.entries }
        .firstOrNull { it.workout?.id == workoutId }

/**
 * The flights of [changes] on [weeks], by the chips' bounds in [chips], keyed by date and workout, which a grid rebuilt
 * for the same month keeps: each session's chip, on its old date, flies to that of the slot it moves into in a swap; a
 * move of one session's, to where a chip moved into its new day would sit, by [slots]. None while a chip or place is
 * not laid out on the grid.
 */
internal fun swapFlights(
    changes: List<MoveChange>,
    weeks: List<CalendarWeek>,
    chips: Map<Pair<LocalDate, Long>, Rect>,
    slots: Map<LocalDate, Offset> = emptyMap(),
): List<SwapFlight> =
    changes.map { change ->
        val entry = chipOf(weeks, change.from.toJavaLocalDate(), change.workoutId)
        val from = chips[change.from.toJavaLocalDate() to change.workoutId]
        val to =
            if (changes.size > 1) {
                chips[change.to.toJavaLocalDate() to change.receivingWorkoutId]
            } else {
                slots[change.to.toJavaLocalDate()]?.let { at -> from?.let { Rect(at, it.size) } }
            }
        if (entry == null || from == null || to == null) return emptyList()
        SwapFlight(entry, from, to)
    }

/**
 * The drawer's move of its workout (move SPEC AC 1–29, 65–74, 115–117), as [holder] keeps it in [move]: "Move to…",
 * enabled or with why not; its date picker; the preview; then what the last preview or save said.
 */
@Composable
internal fun MoveSection(
    move: MoveState,
    holder: CalendarHolder,
) {
    Hairline()
    val preview = move.preview
    when {
        preview != null -> MovePreviewView(move, preview, holder)
        move.checking -> Muted("Checking the move…")
        move.picking ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                DateField(
                    MOVE_DATE_LABEL,
                    null,
                    { holder.chooseMoveDate(it) },
                    move::selectable,
                    help = "${move.first.format(Dates.weekdayDayMonth)} to ${move.last.format(Dates.weekdayDayMonth)}",
                    refusal = { move.refusal(it, holder.state.value.today) },
                )
                AppButton("Cancel", holder::cancelMove, kind = ButtonKind.GHOST)
            }
        else -> {
            val status = move.status
            AppButton(MOVE_TO, holder::openMovePicker, enabled = status == MoveEntryStatus.Enabled, icon = AppIcons.Calendar)
            when (status) {
                is MoveEntryStatus.Disabled -> Muted(status.reason)
                is MoveEntryStatus.Failure -> ErrorText(status.message)
                MoveEntryStatus.Enabled, null -> Unit
            }
        }
    }
    move.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    move.error?.let { Notice(it, tone = Tone.DANGER) }
    if (move.verified) Receipt(MOVED_AND_VERIFIED, null)
    move.report?.let { VerificationReportView(it) }
}

/** A [violation] as a move preview or a delete check lists it: its problem's tag, then its line (move SPEC AC 26–27). */
@Composable
internal fun ViolationRow(violation: MoveViolation) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Tag(violation.problem, icon = AppIcons.Warning, iconTone = Tone.ATTENTION, wrap = true)
        Muted(violation.reason)
    }
}

/**
 * A move's [preview] (move SPEC AC 22–29, 65–67): each session with its dates, each week's volume before and after, the
 * hard blocks, the violations, each with its reason, and with no hard block "Accept deviation" and its reason; Save and
 * Cancel.
 */
@Composable
private fun MovePreviewView(
    move: MoveState,
    preview: MovePreview,
    holder: CalendarHolder,
) {
    val check = preview.check
    val units = LocalUnits.current
    Cap(if (check.changes.size > 1) "Swap" else "Move")
    check.changes.forEach { Text(moveLine(it), style = MaterialTheme.typography.bodyMedium) }
    preview.lapsing.forEach { Notice(PlanDeviations.lapsedNote(it), tone = Tone.ATTENTION) }
    check.resultingPlan
        ?.method
        ?.volumeUnit
        ?.let { unit -> check.weekVolumes.forEach { Muted(weekVolumeLine(it, unit, units)) } }
    check.hardBlocks.forEach { Notice(it, tone = Tone.DANGER, icon = AppIcons.Warning) }
    check.violations.forEach { ViolationRow(it) }
    if (check.hardBlocks.isEmpty() && check.violations.isEmpty()) Text(NO_RULE_CONFLICTS, style = MaterialTheme.typography.bodyMedium)
    if (check.hardBlocks.isEmpty() && check.violations.isNotEmpty()) {
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(move.accepted, enabled = !move.saving, role = Role.Checkbox, onValueChange = holder::setDeviationAccepted),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Checkbox(
                checked = move.accepted,
                onCheckedChange = null,
                enabled = !move.saving,
                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
            )
            Text(ACCEPT_DEVIATION, style = MaterialTheme.typography.bodyMedium)
        }
        Field(
            DEVIATION_REASON,
            move.reason,
            holder::setDeviationReason,
            help = "Why this move is right for you (${move.reason.length} of ${PlanDeviations.MAX_REASON_LENGTH})",
            error = REASON_TOO_LONG.takeIf { move.reasonTooLong },
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        AppButton("Save", { holder.saveMove() }, kind = ButtonKind.PRIMARY, enabled = move.canSave, busy = move.saving)
        AppButton("Cancel", holder::cancelMove, kind = ButtonKind.GHOST, enabled = !move.saving)
    }
}
