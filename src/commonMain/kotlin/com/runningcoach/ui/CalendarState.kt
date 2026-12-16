package com.runningcoach.ui

import com.runningcoach.app.DeletePreview
import com.runningcoach.app.LoosePreview
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatShortDate
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth

/**
 * The owner's plan folders and the selected one on the calendar. [appliedPlanId] is the selected athlete's applied
 * plan; [calendar] is Misaligned for a folder that does not start on a Monday (AC 80). [month] is the month the grid
 * shows and [weeks] its rows, built from the athlete's events and runs around the grid, with the selected folder's
 * workouts supplying zones and volumes. [selection] is the chip or span whose detail is open (AC 30); [dismissed] is set
 * when the user closed the detail, until they choose a chip or span or change the month or plan. [methods] is the
 * training method each folder's stored record names, which the plan picker shows (CA-6). [awayUnreadable] is set while
 * the preferences could not be read, so the grid shows without the athlete's away periods; [planSettingsUnknown] is set
 * while the selected folder's plan record is not known on this device, so its plan settings show as unknown.
 * [move] is the move of the
 * drawer's workout, and [deviations] the deviations the selected plan's record stores as accepted that apply, their
 * workout on their date, by workout (move SPEC AC 114, 126). [delete] is the deletion of the drawer's workout, and
 * [unfinishedDeletes] the selected plan's deletions its folder still holds or whose outcome is not known, which
 * [retrying] removes or checks again or [retryError] says why it could not (availability SPEC AC 78–105, SPEC-5, COR-1).
 * [range] is a drag across empty day space in progress, [spanReceipt] what the drawer says of the span just saved, and
 * [spanNotice] the page's line once the span edited or deleted was no longer there, or its deletion was not read back
 * (availability SPEC AC 2–5, 27, 41; COR-8).
 */
data class CalendarState(
    val loading: Boolean = false,
    val error: String? = null,
    val folders: List<FolderSnapshot> = emptyList(),
    val methods: Map<Long, MethodId> = emptyMap(),
    val appliedPlanId: Long? = null,
    val selectedFolderId: Long? = null,
    val calendar: FolderCalendar? = null,
    val today: LocalDate? = null,
    val month: YearMonth? = null,
    val weeks: List<CalendarWeek> = emptyList(),
    val selection: CalendarSelection? = null,
    val dismissed: Boolean = false,
    val awayUnreadable: Boolean = false,
    val planSettingsUnknown: Boolean = false,
    val move: MoveState? = null,
    val deviations: Map<Long, List<AcceptedDeviation>> = emptyMap(),
    val delete: DeleteState? = null,
    val unfinishedDeletes: List<UnfinishedDelete> = emptyList(),
    val retrying: Boolean = false,
    val retryError: String? = null,
    val range: RangeDrag? = null,
    val spanReceipt: String? = null,
    val spanNotice: String? = null,
    val loose: LooseState? = null,
) {
    /** The chip whose detail is open, if the selection is a chip. */
    val selected: DayEntry? get() = (selection as? CalendarSelection.Entry)?.entry

    /**
     * Whether a move's save is running: the plan picker and the athlete switcher then change nothing, so its outcome,
     * a failed restore included, stays in view (move-B RR-2).
     */
    val savingMove: Boolean get() = move?.saving == true || loose?.savingMove == true

    /** Whether a workout's deletion is being sent, which locks the picker and the switcher as a move's save does (COR-4). */
    val deleting: Boolean get() = delete?.deleting == true || loose?.deleting == true

    /**
     * What the plan picker and the athlete switcher say while a move's save or a deletion runs, when neither may change
     * (move-B RR-2, COR-4); null while both may.
     */
    val lockHint: String?
        get() =
            when {
                savingMove -> CalendarLocks.SAVING_MOVE
                deleting -> CalendarLocks.DELETING
                else -> null
            }

    /**
     * What the detail shows: the chosen [selection], else, [docked] and not [dismissed], today's or the next workout
     * ([defaultEntry], CA-12); null shows none.
     */
    fun shownSelection(docked: Boolean): CalendarSelection? =
        selection
            ?: today
                ?.takeIf { docked && !dismissed }
                ?.let { defaultEntry(weeks, it) }
                ?.let(CalendarSelection::Entry)
}

/** What the calendar's detail shows: a chip's workout or run, or a span's dates and note. */
sealed interface CalendarSelection {
    data class Entry(
        val entry: DayEntry,
    ) : CalendarSelection

    data class Span(
        val entry: SpanEntry,
    ) : CalendarSelection
}

/**
 * The move of the selected plan's workout [workoutId], dated [date], in folder [folderId] (move SPEC AC 1–29, 65–74,
 * 115–117): whether "Move to…" is offered ([status], null while it is checked); the open date picker ([picking]) offering
 * [first] through [last]; the [preview] of the date chosen, [to], while it is read ([checking]); the accepted deviation
 * and its [reason], with [reasonTooLong] set when an edit would have taken it past its length; a [saving] write; and what
 * the last preview or save said: the [notice] of a stale preview, an [error],
 * [verified], or the [report] whose checks failed. [landing] are the sessions the last save moved, which the grid shows
 * on their new dates until it is read again after the save, or that read fails ([shownMove]). [overlaid] is whether the
 * grid shows the sessions on their new dates at all: a month change or a save stopped by an exception ends it, a new
 * date or Save shows them again.
 */
data class MoveState(
    val folderId: Long,
    val workoutId: Long,
    val date: LocalDate,
    val first: LocalDate,
    val last: LocalDate,
    val status: MoveEntryStatus? = null,
    val picking: Boolean = false,
    val checking: Boolean = false,
    val preview: MovePreview? = null,
    val accepted: Boolean = false,
    val reason: String = "",
    val reasonTooLong: Boolean = false,
    val saving: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val verified: Boolean = false,
    val report: VerificationReport? = null,
    val landing: List<MoveChange> = emptyList(),
    val to: LocalDate? = null,
    val overlaid: Boolean = true,
) {
    /** Whether the picker offers [date] (AC 13). */
    fun selectable(date: LocalDate): Boolean = date in first..last

    /** Whether the move is open, its picker, preview or save, which hides "Delete workout" (availability SPEC AC 86). */
    val open: Boolean get() = picking || checking || preview != null || saving

    /**
     * Why a typed [date] the picker does not offer is refused (QA-21): a day before [today] is past, as a drag onto one
     * says ([MoveCheck.PAST]); any other is outside the plan's dates, which it names.
     */
    fun refusal(
        date: LocalDate,
        today: LocalDate?,
    ): String =
        if (today != null && date < today) {
            MoveCheck.PAST
        } else {
            "Choose a date from ${formatShortDate(first)} to ${formatShortDate(last)}."
        }

    /**
     * Whether Save is enabled (AC 25, 28, 65, 72): a preview with no hard block, and no violation or an accepted one
     * with a reason, while no save runs.
     */
    val canSave: Boolean
        get() {
            val check = preview?.check ?: return false
            return !saving && check.hardBlocks.isEmpty() && (check.violations.isEmpty() || (accepted && reason.isNotBlank()))
        }
}

/**
 * The deletion of the selected plan's workout [workoutId], titled [title] and dated [date], in folder [folderId]
 * (availability SPEC AC 78–105): whether "Delete workout" is offered ([status], null while it is checked); the check
 * while it is read ([checking]) and once shown ([preview]); a [deleting] confirmation; and what the last check or
 * confirmation said: the [notice] of a stale check, an [error] when nothing is known to be removed, or the [outcome]
 * once something was, [verified] when both read back gone.
 */
data class DeleteState(
    val folderId: Long,
    val workoutId: Long,
    val title: String,
    val date: LocalDate,
    val status: MoveEntryStatus? = null,
    val checking: Boolean = false,
    val preview: DeletePreview? = null,
    val deleting: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val outcome: String? = null,
    val verified: Boolean = false,
) {
    /** Whether the check or its confirmation is open, which hides "Move to…". */
    val open: Boolean get() = checking || preview != null || deleting
}

/**
 * A drag across empty day space pressed on [from], the pointer now over [to], or outside every day when null
 * (availability SPEC AC 2–4).
 */
data class RangeDrag(
    val from: LocalDate,
    val to: LocalDate?,
) {
    /** The days marked: from the earlier to the later of [from] and [to]; none while the pointer is outside every day (AC 3). */
    val days: ClosedRange<LocalDate>? get() = to?.let { minOf(from, it)..maxOf(from, it) }
}

/**
 * A deleted workout [workoutId], titled [title] and dated [date], whose calendar event is gone while its folder still
 * holds it; or, [pending], one whose deletion was sent with no way to tell whether its event went, which the plan still
 * shows until a check finds out (COR-1).
 */
data class UnfinishedDelete(
    val workoutId: Long,
    val title: String,
    val date: LocalDate,
    val pending: Boolean = false,
    val past: Boolean = false,
)

/** What the plan picker and the athlete switcher say while a calendar write holds them. */
object CalendarLocks {
    /** While a move is saving, which neither may change (move-B RR-2). */
    const val SAVING_MOVE = "Saving move…"

    /** While a workout's deletion is sent, which neither may change (COR-4). */
    const val DELETING = "Deleting…"
}

/**
 * The move or deletion of the athlete's calendar workout [eventId], titled [title] and dated [date], that is not part of
 * a plan (DOMAIN "Moving and deleting calendar workouts"): whether "Move to…" and "Delete workout" are offered
 * ([status], null while it is checked); the open date picker ([picking]) offering [first] through [last]; the preview of
 * a move or deletion while it is read ([checking]) and once shown ([preview]); a [saving] write; and what the last
 * preview or save said: the [notice] of a stale preview, an [error], or the [outcome], [verified] when it read back as
 * written, and [deleted] once the workout was read back gone, which then offers nothing more.
 */
data class LooseState(
    val eventId: Long,
    val title: String,
    val date: LocalDate,
    val first: LocalDate,
    val last: LocalDate,
    val status: MoveEntryStatus? = null,
    val picking: Boolean = false,
    val checking: Boolean = false,
    val preview: LoosePreview? = null,
    val saving: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val outcome: String? = null,
    val verified: Boolean = false,
    val deleted: Boolean = false,
    val to: LocalDate? = null,
    val landing: List<MoveChange> = emptyList(),
    val overlaid: Boolean = true,
) {
    /** Whether the picker offers [date]. */
    fun selectable(date: LocalDate): Boolean = date in first..last

    /** Why a typed [date] the picker does not offer is refused, as a plan move's picker says ([MoveState.refusal]). */
    fun refusal(
        date: LocalDate,
        today: LocalDate?,
    ): String =
        if (today != null && date < today) {
            MoveCheck.PAST
        } else {
            // A year apart, so both carry the year.
            "Choose a date from ${formatDisplayDate(first)} to ${formatDisplayDate(last)}."
        }

    /** Whether the picker, a preview or a save is open. */
    val open: Boolean get() = picking || checking || preview != null || saving

    /** Whether a move or swap is being saved, which locks the plan picker and the athlete switcher. */
    val savingMove: Boolean get() = saving && preview?.delete == false

    /** Whether a deletion is being sent, which locks them too. */
    val deleting: Boolean get() = saving && preview?.delete == true

    /** Whether Save (or Delete) is enabled: a preview with no hard block, while none is saving. Warnings never disable it. */
    val canSave: Boolean get() = !saving && preview?.check?.hardBlocks?.isEmpty() == true
}
