package com.runningcoach.ui

import com.runningcoach.app.ANALYSIS_EVENTS_AHEAD_DAYS
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CalendarWorkoutEditService
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.LoosePreview
import com.runningcoach.app.LoosePreviewResult
import com.runningcoach.app.LooseSaveResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.MoveService
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.app.methodId
import com.runningcoach.app.prefsIo
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatShortDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

/**
 * The owner's plan folders and the selected one on the calendar. [appliedPlanId] is the selected athlete's applied
 * plan; [calendar] is Misaligned for a folder that does not start on a Monday (AC 80). [month] is the month the grid
 * shows and [weeks] its rows, built from the athlete's events and runs around the grid, with the selected folder's
 * workouts supplying zones and volumes. [selection] is the chip or span whose detail is open (AC 30); [dismissed] is set
 * when the user closed the detail, until they choose a chip or span or change the month or plan. [methods] is the
 * training method each folder's stored record names, which the plan picker shows (CA-6). [awayUnreadable] is set while
 * the preferences could not be read, so the grid shows without the athlete's away periods. [move] is the move of the
 * drawer's workout, and [deviations] the deviations the selected plan's record stores as accepted that apply, their
 * workout on their date, by workout (move SPEC AC 114, 126). [delete] is the deletion of the drawer's workout, and
 * [unfinishedDeletes] the selected plan's deletions its folder still holds or whose outcome is not known, which
 * [retrying] removes or checks again or [retryError] says why it could not (availability SPEC AC 78–105, SPEC-5, COR-1).
 * [range] is a drag across empty day space in progress, [spanReceipt] what the drawer says of the span just saved, and
 * [spanNotice] the page's line once the span edited or deleted was no longer there, or its deletion was not read back
 * (availability SPEC AC 2–5, 27, 41; COR-8). [loose] is the move or deletion of the drawer's calendar workout that is
 * not part of a plan (DOMAIN "Moving and deleting calendar workouts").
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
                savingMove -> CalendarHolder.SAVING_MOVE
                deleting -> CalendarHolder.DELETING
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

/**
 * Loads the calendar for the selected athlete, and again, back on the applied plan, whenever another athlete is
 * selected, or after any write for the session finishes. Folder and plan reloads, folder choice and month navigation run
 * independently, so none cancels another; every one that builds the grid first makes sure today is known. The move of a
 * workout is checked and written by [moves] (move SPEC C21); [onMoved] runs after a save that may have written, one
 * stopped by an exception or cancelled included. A workout's deletion is checked and sent by [deletes], which settles the
 * athlete's unfinished deletions as the calendar first loads for them and on Check again (SPEC-5, COR-1); [onDeleted]
 * runs after a confirmation or retry that may have removed anything, and after a settling that changed a deletion
 * (COR-6). A click or drag on empty day space opens [spans]' editor, which adds, edits and deletes sick, injured and
 * holiday events; [onSpansChanged] runs after any of its writes that may have changed one.
 */
class CalendarHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val moves: MoveService = MoveService(session),
    private val deletes: WorkoutDeleteService = WorkoutDeleteService(session),
    private val onDeleted: () -> Unit = {},
    private val onSpansChanged: () -> Unit = {},
    private val looseEdits: CalendarWorkoutEditService = CalendarWorkoutEditService(session),
    private val onMoved: () -> Unit = {},
) {
    private val mutableState = MutableStateFlow(CalendarState())
    val state: StateFlow<CalendarState> = mutableState.asStateFlow()

    private enum class Kind { REFRESH, FOLDER, MONTH, AWAY }

    private val statuses = mutableMapOf<Kind, Pair<Boolean, String?>>()
    private val refreshes = runner(Kind.REFRESH)
    private val folderLoads = runner(Kind.FOLDER)
    private val monthLoads = runner(Kind.MONTH)
    private val awayLoads = runner(Kind.AWAY)
    private var monthEvents: List<CalendarEvent> = emptyList()
    private var monthActivities: List<RunActivity> = emptyList()
    private var awaySpans: List<CalendarSpan> = emptyList()
    private var folderWorkouts: Map<Long, PlanWorkout> = emptyMap()
    private var records: Map<Long, PlanRecord> = emptyMap()

    // The selected plan's events on the grid that its record maps to its workouts, event id to workout id.
    private var movedEvents: Map<Long, Long> = emptyMap()

    // How many writes had finished as the latest finished or failed reread of the grid began, and how many a reread must
    // have seen begin to show the last saved move ([MoveState.landing]): one that began after the save's writes.
    @Volatile
    private var rereadSeen = -1L

    @Volatile
    private var landingAfter = Long.MAX_VALUE
    private var statusJob: Job? = null
    private var previewJob: Job? = null
    private var deleteStatusJob: Job? = null
    private var deleteCheckJob: Job? = null
    private var looseStatusJob: Job? = null
    private var looseCheckJob: Job? = null

    // The applied plan's events on the grid that its record maps to its workouts: never a loose calendar workout.
    private var appliedMovedEvents: Set<Long> = emptySet()

    // The leftover folder workouts, by athlete, plan and workout, that Retry refused as dated before today (RR-3).
    private val pastLeftovers = mutableSetOf<Triple<String, Long, Long>>()

    /**
     * The editor of the athlete's sick, injured and holiday events, which names the spans it overlaps: those on the grid
     * at once, then those read over its own days, which may run past the grid (COR-5).
     */
    val spans =
        SpanEditorHolder(
            session,
            scope,
            known = { EventSpans.spans(monthEvents) + awaySpans },
            onResult = ::spanWritten,
            readKnown = { athleteId, first, last -> EventSpans.spans(session.eventsOverlapping(first, last, athleteId)) },
        )

    init {
        refresh()
        scope.launch { settleDeletes() }
        session.onAthleteChange(scope) {
            // The owner's folders and their methods stay; nothing of the previous athlete is shown under the new selection.
            listOf(refreshes, folderLoads, monthLoads, awayLoads).forEach(LoadRunner::cancel)
            // An open picker, preview or delete check closes with nothing sent (move SPEC AC 73).
            listOfNotNull(statusJob, previewJob, deleteStatusJob, deleteCheckJob, looseStatusJob, looseCheckJob).forEach(Job::cancel)
            statuses.clear()
            mutableState.update { CalendarState(folders = it.folders, methods = it.methods, month = it.month) }
            monthEvents = emptyList()
            monthActivities = emptyList()
            awaySpans = emptyList()
            folderWorkouts = emptyMap()
            refresh()
            scope.launch { settleDeletes() }
        }
        // A finished write (a plan created or applied, a suggestion accepted) may change the folders, the applied plan
        // and the workouts on the grid.
        scope.launch {
            session.writes.finishedWrites
                .drop(1)
                .collect { refresh() }
        }
    }

    /**
     * Reloads folders and the applied plan, the plan records and the athlete's away periods, the selected folder's
     * workouts and the month on the grid, which is built once from all of them; follows the applied plan when it was the
     * one selected, so a plan a write applied shows at once, else keeps the selected folder while it exists, else selects
     * the applied plan. Once it ends, or fails, a saved move whose writes finished before it began
     * stops showing its sessions over the grid ([MoveState.landing]): the grid shows them as read, or the error.
     */
    fun refresh(): Job {
        val writes = session.writes.finishedWrites.value
        return refreshes.launch { rereading(writes) { reload(writes) } }
    }

    /** Settles the athlete's unfinished deletions; one that changed makes the analysis out of date (COR-6). */
    private suspend fun settleDeletes(athleteId: String = session.selectedAthleteId.value): Boolean =
        deletes.reconcile(athleteId).also { changed -> if (changed) onDeleted() }

    /** [refresh]'s reads, the grid rebuilt from them as a reread begun once [writes] writes had finished. */
    private suspend fun reload(writes: Long) {
        val plan = session.trainingPlan()
        val folders = session.ownerFolders()
        val athleteId = session.selectedAthleteId.value
        val prefs = readPrefs()
        val records = prefs?.plans?.values.orEmpty()
        this@CalendarHolder.records = records.associateBy { it.folderId }
        applyAway(prefs?.settings(athleteId)?.awayPeriods)
        val appliedPlanId = plan.trainingPlanId
        val today = session.today(plan)
        var selected: Long? = null
        var switched = false
        mutableState.update {
            // The applied plan stays selected when a write applies another; a plan the user picked that was not applied
            // stays theirs while it exists.
            val onApplied = it.selectedFolderId == null || it.selectedFolderId == it.appliedPlanId
            val kept = it.selectedFolderId?.takeIf { id -> folders.any { f -> f.id == id } }
            selected = appliedPlanId.takeIf { onApplied } ?: kept ?: appliedPlanId
            // Another plan closes the previous one's move, as choosing it in the picker does (move SPEC AC 73).
            switched = it.selectedFolderId != null && selected != it.selectedFolderId && it.lockHint == null
            it.copy(
                folders = folders,
                methods = records.mapNotNull { r -> r.methodId?.let { r.folderId to it } }.toMap(),
                appliedPlanId = appliedPlanId,
                selectedFolderId = selected,
                today = today,
                month = it.month ?: YearMonth.from(today),
                move = it.move.takeUnless { switched },
                delete = it.delete.takeUnless { switched },
                loose = it.loose.takeUnless { switched },
            )
        }
        if (switched) {
            listOfNotNull(
                statusJob,
                previewJob,
                deleteStatusJob,
                deleteCheckJob,
                looseStatusJob,
                looseCheckJob,
            ).forEach(Job::cancel)
        }
        loadCalendar(selected, rebuild = false)
        monthLoads.launch { rereading(writes) { loadMonth(writes) } }.join()
    }

    /**
     * Runs [read], a reread of the grid begun once [writes] writes had finished; when it fails, the saved move it was to
     * show is shown as read, without its sessions over the grid, while the error says why (COR-2).
     */
    private suspend fun rereading(
        writes: Long,
        read: suspend () -> Unit,
    ) {
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            rereadSeen = maxOf(rereadSeen, writes)
            mutableState.update { it.reread(writes) }
            throw e
        }
    }

    /** This state once a reread begun after [writes] finished writes ended: a saved move it covers has landed. */
    private fun CalendarState.reread(writes: Long): CalendarState =
        if (writes >= landingAfter) copy(move = move?.copy(landing = emptyList())) else this

    /**
     * Reads the selected athlete's away periods again and rebuilds the grid with them, after a change in Settings; the
     * month's events and runs are kept.
     */
    fun reloadAwayPeriods(): Job =
        awayLoads.launch {
            val athleteId = session.selectedAthleteId.value
            val prefs = readPrefs()
            if (athleteId != session.selectedAthleteId.value) return@launch
            applyAway(prefs?.settings(athleteId)?.awayPeriods)
            rebuildGrid()
        }

    /** The stored preferences, null when they cannot be read: the calendar then shows without records or away periods. */
    private suspend fun readPrefs(): AppPreferences? =
        try {
            session.services.prefsIo("read") { it.load() }
        } catch (e: PreferencesException) {
            session.services.logger("Calendar preferences unreadable: ${e.message}")
            null
        }

    /** Keeps [periods] as the grid's away spans; null, the preferences unread, shows none and says so ([CalendarState.awayUnreadable]). */
    private fun applyAway(periods: List<AwayPeriodRecord>?) {
        awaySpans = DtoMapping.awaySpans(periods.orEmpty())
        mutableState.update { it.copy(awayUnreadable = periods == null) }
    }

    /**
     * Shows [month] on the grid, reading its events and runs. Another month stops showing a move's sessions on their new
     * dates, a saved move's for good ([MoveState.overlaid], COR-4).
     */
    fun showMonth(month: YearMonth): Job {
        mutableState.update { st ->
            val move = st.move?.takeIf { month != st.month }?.copy(landing = emptyList(), overlaid = false) ?: st.move
            st.copy(month = month, dismissed = false, move = move)
        }
        return monthLoads.launch { loadMonth() }
    }

    /** Shows the month after or before the current one. */
    fun stepMonth(by: Long): Job = showMonth((state.value.month ?: YearMonth.now(session.services.clock)).plusMonths(by))

    /** Shows the month holding today. */
    fun showToday(): Job =
        state.value.today?.let { showMonth(YearMonth.from(it)) }
            ?: monthLoads.launch {
                val today = today()
                mutableState.update { it.copy(month = YearMonth.from(today)) }
                loadMonth()
            }

    /**
     * Shows folder [id] on the calendar. Another plan closes the previous one's date picker and preview, and its Save
     * goes with them (move SPEC AC 73). While a move is saving or a deletion is sent it does nothing, and the write goes on
     * with its outcome in view ([CalendarState.lockHint], COR-4).
     */
    fun selectFolder(id: Long): Job {
        if (state.value.lockHint != null) return Job().apply { complete() }
        if (id != state.value.selectedFolderId) {
            listOfNotNull(statusJob, previewJob, deleteStatusJob, deleteCheckJob, looseStatusJob, looseCheckJob).forEach(Job::cancel)
            mutableState.update { it.copy(move = null, delete = null, loose = null, unfinishedDeletes = emptyList(), retryError = null) }
        }
        mutableState.update { it.copy(selectedFolderId = id, dismissed = false) }
        return folderLoads.launch { loadCalendar(id) }
    }

    /** Opens [selection]'s detail, with the move of a movable workout (move SPEC AC 1–10), in place of an open editor. */
    fun select(selection: CalendarSelection) {
        spans.cancel()
        mutableState.update { it.copy(selection = selection, dismissed = false, spanReceipt = null, spanNotice = null) }
        startMove((selection as? CalendarSelection.Entry)?.entry)
        startDelete((selection as? CalendarSelection.Entry)?.entry)
        startLoose((selection as? CalendarSelection.Entry)?.entry)
    }

    /** Opens [entry]'s detail. */
    fun select(entry: DayEntry) = select(CalendarSelection.Entry(entry))

    /**
     * The drawer shows [shown], the docked default entry while none is chosen (CA-12): its move then follows it as a
     * chosen chip's does (move SPEC AC 1–10).
     */
    fun showDefault(shown: CalendarSelection?) {
        if (state.value.selection != null) return
        startMove((shown as? CalendarSelection.Entry)?.entry)
        startDelete((shown as? CalendarSelection.Entry)?.entry)
        startLoose((shown as? CalendarSelection.Entry)?.entry)
    }

    /**
     * Closes the detail, the docked default included, until a chip or span is chosen or the month or plan changes; Esc
     * on the overlaid detail calls it too (SPEC AC 112).
     */
    fun clearSelection() {
        spans.cancel()
        mutableState.update { it.copy(selection = null, dismissed = true, spanReceipt = null) }
        startMove(null)
        startDelete(null)
        startLoose(null)
    }

    /**
     * Esc on the calendar (move SPEC AC 70–72; availability SPEC AC 5, 18, 92): it ends a drag across days with nothing
     * marked, closes the span editor or a span's delete confirmation, an open delete check or move preview as Cancel
     * does, else the open picker, else the detail; while a move is saving or a deletion sent it does nothing.
     */
    fun escape() {
        val move = state.value.move
        val delete = state.value.delete
        val loose = state.value.loose
        when {
            state.value.range != null -> mutableState.update { it.copy(range = null) }
            spans.state.value.open -> spans.cancel()
            move?.saving == true || delete?.deleting == true || loose?.saving == true -> Unit
            loose?.open == true -> cancelLoose()
            delete?.open == true -> cancelDelete()
            move?.preview != null || move?.checking == true -> cancelMove()
            move?.picking == true -> updateMove(move.workoutId) { it.copy(picking = false) }
            else -> clearSelection()
        }
    }

    /**
     * Whether [entry] is a workout of the selected plan that may be moved: planned, today or later, its event the plan's
     * or the plan not applied (move SPEC AC 1–5). A disabled one still shows "Move to…" with why ([MoveState.status]).
     */
    fun movable(entry: DayEntry): Boolean {
        val st = state.value
        val today = st.today ?: return false
        val folderId = st.selectedFolderId ?: return false
        return entry.workout != null &&
            entry.state == EntryState.PLANNED &&
            entry.date >= today &&
            (entry.notApplied || entry.event?.let { it.planFolderId == folderId || it.id in movedEvents } == true)
    }

    /** Whether [entry]'s chip can be dragged: a movable workout other than the race (move SPEC AC 19). */
    fun draggable(entry: DayEntry): Boolean = (movable(entry) || looseWorkout(entry)) && !entry.race

    /**
     * The move of [entry], the drawer's workout now, when it is movable; the move being saved stays as it is, and so does
     * that of the workout already shown.
     */
    private fun startMove(entry: DayEntry?) {
        val current = state.value.move
        if (current?.saving == true) return
        val workoutId = entry?.takeIf(::movable)?.workout?.id
        if (workoutId != null && current?.workoutId == workoutId) return
        listOfNotNull(statusJob, previewJob).forEach(Job::cancel)
        val st = state.value
        val folderId = st.selectedFolderId
        val range = moveRange()
        if (entry == null || workoutId == null || folderId == null || range == null) {
            mutableState.update { it.copy(move = null) }
            return
        }
        mutableState.update { it.copy(move = MoveState(folderId, workoutId, entry.date, range.start, range.endInclusive)) }
        statusJob = scope.launch { moves.entryStatus(folderId, workoutId).let { s -> updateMove(workoutId) { it.copy(status = s) } } }
    }

    /**
     * The dates the selected plan's workouts may move to (move SPEC AC 13): from today, and from its start, through its
     * end, as the move check reads its range; null without a dated folder holding a workout.
     */
    private fun moveRange(): ClosedRange<LocalDate>? {
        val st = state.value
        val today = st.today ?: return null
        val folder = st.folders.firstOrNull { it.id == st.selectedFolderId } ?: return null
        val dated = (st.calendar as? FolderCalendar.Aligned)?.dated?.takeIf { it.isNotEmpty() } ?: return null
        val record = records[folder.id]
        val plan = AnalysisService.classify(folder, dated.map { it.first }, record)
        val range = MoveCheck.planRange(plan, record?.goalRaceDate?.let(LocalDate::parse))
        return maxOf(today, range.start)..range.endInclusive
    }

    /** [transform]s the move of workout [workoutId], if it is still the one shown. */
    private fun updateMove(
        workoutId: Long,
        transform: (MoveState) -> MoveState,
    ) = mutableState.update { s -> s.copy(move = s.move?.takeIf { it.workoutId == workoutId }?.let(transform) ?: s.move) }

    /** Opens the date picker of "Move to…" when it is enabled (move SPEC AC 13). */
    fun openMovePicker() {
        val move = state.value.move ?: return
        if (move.status != MoveEntryStatus.Enabled || move.saving) return
        updateMove(move.workoutId) { it.copy(picking = true, error = null, verified = false, report = null) }
    }

    /**
     * Checks the move of the drawer's workout to [date] (move SPEC AC 15–17, 21, 68): its own date closes the picker
     * with no preview; any other is previewed, whether the picker offers it or not, with acceptance and reason cleared.
     */
    fun chooseMoveDate(date: LocalDate): Job? {
        val move = state.value.move ?: return null
        if (move.saving) return null
        if (date == move.date) {
            updateMove(move.workoutId) { it.copy(picking = false) }
            return null
        }
        previewJob?.cancel()
        updateMove(move.workoutId) {
            it.copy(
                picking = false,
                checking = true,
                preview = null,
                accepted = false,
                reason = "",
                reasonTooLong = false,
                notice = null,
                error = null,
                verified = false,
                report = null,
                landing = emptyList(),
                to = date,
                overlaid = true,
            )
        }
        return scope
            .launch {
                val result = moves.preview(move.folderId, move.workoutId, date)
                updateMove(move.workoutId) {
                    when (result) {
                        is MovePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                        is MovePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                        is MovePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                    }
                }
            }.also { previewJob = it }
    }

    /**
     * A drag of [entry]'s chip let go over [date] (move SPEC AC 18–21): the same preview as choosing that day through
     * "Move to…", with its hard block if the picker would not offer it; nothing for a chip that cannot be dragged, its
     * own day, or a drop outside the grid.
     */
    fun drop(
        entry: DayEntry,
        date: LocalDate?,
    ): Job? {
        if (date == null || date == entry.date || !draggable(entry)) return null
        select(entry)
        return if (looseWorkout(entry)) chooseLooseDate(date) else chooseMoveDate(date)
    }

    /** Clears the preview and the picker, sending nothing (move SPEC AC 69); not while a save runs (AC 72). */
    fun cancelMove() {
        val move = state.value.move ?: return
        if (move.saving) return
        previewJob?.cancel()
        updateMove(move.workoutId) {
            it.copy(
                picking = false,
                checking = false,
                preview = null,
                accepted = false,
                reason = "",
                reasonTooLong = false,
                notice = null,
                error = null,
            )
        }
    }

    /** Checks or unchecks "Accept deviation", keeping the reason (move SPEC AC 67). */
    fun setDeviationAccepted(accepted: Boolean) {
        val move = state.value.move?.takeUnless { it.saving } ?: return
        updateMove(move.workoutId) { it.copy(accepted = accepted) }
    }

    /**
     * The deviation's reason as typed (move SPEC AC 66): an edit that would take it past
     * [PlanDeviations.MAX_REASON_LENGTH] characters, a paste among them, is not taken, the reason kept as it was, and
     * [MoveState.reasonTooLong] says why.
     */
    fun setDeviationReason(reason: String) {
        val move = state.value.move?.takeUnless { it.saving } ?: return
        val tooLong = reason.length > PlanDeviations.MAX_REASON_LENGTH
        updateMove(move.workoutId) { if (tooLong) it.copy(reasonTooLong = true) else it.copy(reason = reason, reasonTooLong = false) }
    }

    /**
     * Saves the previewed move when Save is enabled (move SPEC AC 25, 65, 72, 89, 115, 117): the exact preview goes to
     * [moves], whose write then refreshes the grid. A stale preview is replaced by the fresh one, acceptance and reason
     * cleared; a result for an athlete no longer selected is dropped. Saving ends on every outcome, a cancelled save or
     * an unexpected exception included, so the plan picker and the athlete switcher unlock; an exception shows as the
     * move's error, a cancellation goes on.
     */
    fun saveMove(): Job? {
        val move = state.value.move ?: return null
        val preview = move.preview
        if (preview == null || !move.canSave) return null
        updateMove(move.workoutId) { it.copy(saving = true, notice = null, error = null, overlaid = true) }
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            try {
                val result = moves.save(preview, move.accepted, move.reason, athleteId)
                if (result is MoveSaveResult.Success || result is MoveSaveResult.VerificationFailed || result is MoveSaveResult.Failure) {
                    onMoved()
                }
                // Only a reread begun after these writes shows the move.
                if (result is MoveSaveResult.Success) landingAfter = session.writes.finishedWrites.value
                if (session.selectedAthleteId.value == athleteId) updateMove(move.workoutId) { it.saved(result) }
            } catch (e: CancellationException) {
                // Cancelled, it may have written before it restored (move-C RR-3), so the analysis is told (COR-3).
                onMoved()
                throw e
            } catch (e: Exception) {
                session.services.logger("Move save failed: $e")
                // What it wrote is unknown (COR-3); its sessions no longer show on their new dates.
                onMoved()
                if (session.selectedAthleteId.value == athleteId) {
                    updateMove(move.workoutId) { it.copy(error = moveFailed(e), overlaid = false) }
                }
            } finally {
                updateMove(move.workoutId) { it.copy(saving = false) }
            }
        }
    }

    /** The move's error once its save stopped on [e], which no result describes: what it wrote may need checking. */
    private fun moveFailed(e: Exception): String =
        "Saving the move failed unexpectedly (${e.message ?: e::class.simpleName}). Check this plan's workouts in intervals.icu."

    /** This move once its save returned [result]. */
    private fun MoveState.saved(result: MoveSaveResult): MoveState {
        val done = copy(saving = false, preview = null, accepted = false, reason = "", reasonTooLong = false)
        return when (result) {
            // A move's session is on its new date now; a swap's slot keeps its own.
            is MoveSaveResult.Success -> {
                val moved = preview?.check?.changes?.singleOrNull()
                // Shown on their new dates until the grid is read again, unless a reread since the writes already did.
                val landing =
                    preview
                        ?.check
                        ?.changes
                        .orEmpty()
                        .takeIf { rereadSeen < landingAfter }
                        .orEmpty()
                done.copy(verified = true, date = moved?.to ?: date, landing = landing)
            }
            is MoveSaveResult.VerificationFailed -> done.copy(report = result.report)
            is MoveSaveResult.Failure -> done.copy(error = result.message)
            is MoveSaveResult.Stale -> done.copy(preview = result.refreshedPreview, notice = STALE_MOVE)
            is MoveSaveResult.NotWritable -> copy(saving = false, error = result.reason)
            MoveSaveResult.Busy -> copy(saving = false, error = WRITE_BUSY)
        }
    }

    /**
     * Whether [entry] may offer "Delete workout" (availability SPEC AC 78, 79): a planned workout of the selected plan
     * while it is the applied one, today or later, on its own event of the plan. A disabled one still shows it with why
     * ([DeleteState.status]).
     */
    fun deletable(entry: DayEntry): Boolean {
        val st = state.value
        val today = st.today ?: return false
        val folderId = st.selectedFolderId?.takeIf { it == st.appliedPlanId } ?: return false
        return entry.workout != null &&
            entry.state == EntryState.PLANNED &&
            entry.date >= today &&
            !entry.notApplied &&
            entry.event?.let { it.planFolderId == folderId || it.id in movedEvents } == true
    }

    /**
     * The deletion of [entry], the drawer's workout now, when it is deletable; one being sent stays as it is, and so does
     * that of the workout already shown.
     */
    private fun startDelete(entry: DayEntry?) {
        val current = state.value.delete
        if (current?.deleting == true) return
        val workout = entry?.takeIf(::deletable)?.workout
        if (workout != null && current?.workoutId == workout.id) return
        listOfNotNull(deleteStatusJob, deleteCheckJob).forEach(Job::cancel)
        val folderId = state.value.selectedFolderId
        if (entry == null || workout == null || folderId == null) {
            mutableState.update { it.copy(delete = null) }
            return
        }
        mutableState.update { it.copy(delete = DeleteState(folderId, workout.id, entry.title, entry.date)) }
        deleteStatusJob =
            scope.launch { deletes.entryStatus(folderId, workout.id).let { s -> updateDelete(workout.id) { it.copy(status = s) } } }
    }

    /** [transform]s the deletion of workout [workoutId], if it is still the one shown. */
    private fun updateDelete(
        workoutId: Long,
        transform: (DeleteState) -> DeleteState,
    ) = mutableState.update { s -> s.copy(delete = s.delete?.takeIf { it.workoutId == workoutId }?.let(transform) ?: s.delete) }

    /** Checks the deletion of the drawer's workout when "Delete workout" is enabled and no move is open (AC 86, 87). */
    fun openDeleteCheck(): Job? {
        val delete = state.value.delete ?: return null
        if (delete.status != MoveEntryStatus.Enabled || delete.open || state.value.move?.open == true) return null
        updateDelete(delete.workoutId) { it.copy(checking = true, preview = null, notice = null, error = null, outcome = null) }
        return scope
            .launch {
                val result = deletes.check(delete.folderId, delete.workoutId)
                updateDelete(delete.workoutId) {
                    when (result) {
                        is DeletePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                        is DeletePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                        is DeletePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                    }
                }
            }.also { deleteCheckJob = it }
    }

    /** Closes the delete check, sending nothing (AC 92); not while the deletion is being sent. */
    fun cancelDelete() {
        val delete = state.value.delete ?: return
        if (delete.deleting) return
        deleteCheckJob?.cancel()
        updateDelete(delete.workoutId) { it.copy(checking = false, preview = null, notice = null, error = null) }
    }

    /**
     * Confirms the checked deletion (AC 91, 93–105): the exact check shown goes to [deletes], whose write then refreshes
     * the grid and the Dashboard; [onDeleted] marks the analysis out of date. A stale check is replaced by the fresh one;
     * a result for an athlete no longer selected is dropped. Deleting ends on every outcome; an exception shows as the
     * deletion's error, a cancellation goes on.
     */
    fun confirmDelete(): Job? {
        val delete = state.value.delete ?: return null
        val preview = delete.preview
        if (preview == null || delete.deleting || preview.check.hardBlocks.isNotEmpty()) return null
        updateDelete(delete.workoutId) { it.copy(deleting = true, notice = null, error = null) }
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            try {
                val result = deletes.confirm(preview, athleteId)
                if (result.mayHaveRemoved) onDeleted()
                if (session.selectedAthleteId.value == athleteId) updateDelete(delete.workoutId) { it.confirmed(result) }
            } catch (e: CancellationException) {
                onDeleted()
                throw e
            } catch (e: Exception) {
                session.services.logger("Workout deletion failed: $e")
                onDeleted()
                if (session.selectedAthleteId.value == athleteId) {
                    updateDelete(delete.workoutId) { it.copy(error = deleteFailed(e)) }
                }
            } finally {
                updateDelete(delete.workoutId) { it.copy(deleting = false) }
            }
        }
    }

    /** Whether this result may follow a removal, after which the analysis is out of date. */
    private val DeleteResult.mayHaveRemoved: Boolean
        get() =
            this is DeleteResult.Success ||
                this is DeleteResult.VerificationFailed ||
                this is DeleteResult.FolderFailed ||
                this is DeleteResult.Failure

    /** The deletion's error once it stopped on [e], which no result describes: what it removed may need checking. */
    private fun deleteFailed(e: Exception): String =
        "Deleting failed unexpectedly (${e.message ?: e::class.simpleName}). Check this workout in intervals.icu."

    /** This deletion once its confirmation returned [result]. */
    private fun DeleteState.confirmed(result: DeleteResult): DeleteState {
        val done = copy(deleting = false, preview = null)
        return when (result) {
            is DeleteResult.Success -> done.copy(outcome = WORKOUT_DELETED, verified = true)
            is DeleteResult.VerificationFailed -> done.copy(outcome = checkFailed(result.report))
            is DeleteResult.FolderFailed -> done.copy(outcome = result.message)
            is DeleteResult.Failure -> done.copy(error = result.message)
            is DeleteResult.Stale -> done.copy(preview = result.refreshedPreview, notice = STALE_DELETE)
            is DeleteResult.NotWritable -> done.copy(error = result.reason)
            DeleteResult.Busy -> copy(deleting = false, error = CHANGE_BUSY)
        }
    }

    /**
     * Removes again the selected plan's deleted workout [workoutId] its folder still holds (SPEC-5); the write refreshes
     * the grid, which then lists it no more once it is gone. Its error shows only while the athlete and the plan it ran
     * for are still the ones selected (COR-5).
     */
    fun retryDelete(workoutId: Long): Job? {
        val st = state.value
        val folderId = st.selectedFolderId
        if (folderId == null || st.retrying) return null
        val athleteId = session.selectedAthleteId.value
        mutableState.update { it.copy(retrying = true, retryError = null) }
        return scope.launch {
            try {
                val error =
                    when (val result = deletes.retry(folderId, workoutId, athleteId)) {
                        // Its date has passed: the line says so, and Retry stays off for it (RR-3).
                        DeleteResult.NotWritable(WorkoutDeleteService.LEFTOVER_PAST) -> {
                            pastLeftovers += Triple(athleteId, folderId, workoutId)
                            mutableState.update { s ->
                                s.copy(
                                    unfinishedDeletes =
                                        s.unfinishedDeletes.map {
                                            if (it.workoutId ==
                                                workoutId
                                            ) {
                                                it.copy(past = true)
                                            } else {
                                                it
                                            }
                                        },
                                )
                            }
                            null
                        }
                        is DeleteResult.Success -> null
                        is DeleteResult.VerificationFailed -> checkFailed(result.report)
                        is DeleteResult.FolderFailed -> result.message
                        is DeleteResult.Failure -> result.message
                        is DeleteResult.NotWritable -> result.reason
                        is DeleteResult.Stale -> STALE_DELETE
                        DeleteResult.Busy -> CHANGE_BUSY
                    }
                onDeleted()
                retryShown(athleteId, folderId, error)
            } finally {
                mutableState.update { it.copy(retrying = false) }
            }
        }
    }

    /**
     * Checks again whether the selected athlete's deletions whose outcome is not known went through (COR-1): each one
     * whose event is still there stays in the plan with its deletion dropped, one whose event is gone is recorded as
     * deleted; the grid reads again either way. Says so when nothing could be settled, as while intervals.icu cannot be
     * read.
     */
    fun checkDeletes(): Job? {
        val st = state.value
        val folderId = st.selectedFolderId
        if (folderId == null || st.retrying) return null
        val athleteId = session.selectedAthleteId.value
        mutableState.update { it.copy(retrying = true, retryError = null) }
        return scope.launch {
            try {
                val changed = settleDeletes(athleteId)
                retryShown(athleteId, folderId, STILL_NOT_KNOWN.takeUnless { changed })
            } finally {
                mutableState.update { it.copy(retrying = false) }
            }
        }
    }

    /** Shows [error] as the page's retry error while [athleteId] and folder [folderId] are still the ones selected (COR-5). */
    private fun retryShown(
        athleteId: String,
        folderId: Long,
        error: String?,
    ) = mutableState.update {
        if (session.selectedAthleteId.value == athleteId && it.selectedFolderId == folderId) it.copy(retryError = error) else it
    }

    /**
     * Whether [entry] is a calendar workout that is not part of a plan, today or later (DOMAIN "Moving and deleting calendar
     * workouts"): a planned run WORKOUT event with no plan link that neither the selected plan's record nor the applied
     * plan's maps to a moved workout. A disabled one still shows its actions with why ([LooseState.status]).
     */
    fun looseWorkout(entry: DayEntry): Boolean {
        val today = state.value.today ?: return false
        val event = entry.event ?: return false
        return entry.state == EntryState.PLANNED &&
            !entry.notApplied &&
            entry.date >= today &&
            CalendarWorkouts.isLoose(event, movedEvents.keys + appliedMovedEvents)
    }

    /**
     * The move or deletion of [entry], the drawer's workout now, when it is a loose calendar workout; one being saved stays
     * as it is, and so does that of the workout already shown.
     */
    private fun startLoose(entry: DayEntry?) {
        val current = state.value.loose
        if (current?.saving == true) return
        val event = entry?.takeIf(::looseWorkout)?.event
        if (event != null && current?.eventId == event.id) return
        listOfNotNull(looseStatusJob, looseCheckJob).forEach(Job::cancel)
        val today = state.value.today
        if (entry == null || event == null || today == null) {
            mutableState.update { it.copy(loose = null) }
            return
        }
        val last = today.plusDays(ANALYSIS_EVENTS_AHEAD_DAYS)
        mutableState.update { it.copy(loose = LooseState(event.id, entry.title, entry.date, today, last)) }
        looseStatusJob =
            scope.launch {
                looseEdits.entryStatus(event.id, entry.date).let { s -> updateLoose(event.id) { it.copy(status = s) } }
            }
    }

    /** [transform]s the loose workout's edit of event [eventId], if it is still the one shown. */
    private fun updateLoose(
        eventId: Long,
        transform: (LooseState) -> LooseState,
    ) = mutableState.update { s -> s.copy(loose = s.loose?.takeIf { it.eventId == eventId }?.let(transform) ?: s.loose) }

    /** Opens the loose workout's date picker when its actions are enabled. */
    fun openLoosePicker() {
        val loose = state.value.loose ?: return
        if (loose.status != MoveEntryStatus.Enabled || loose.open || loose.deleted) return
        updateLoose(loose.eventId) { it.copy(picking = true, notice = null, error = null, outcome = null, verified = false) }
    }

    /** Previews the loose workout's move to [date]: its own date closes the picker; any other is checked, offered or not. */
    fun chooseLooseDate(date: LocalDate): Job? {
        val loose = state.value.loose ?: return null
        if (loose.saving || loose.deleted) return null
        if (date == loose.date) {
            updateLoose(loose.eventId) { it.copy(picking = false) }
            return null
        }
        return checkLoose(loose, date)
    }

    /** Previews the loose workout's deletion when its actions are enabled. */
    fun openLooseDelete(): Job? {
        val loose = state.value.loose ?: return null
        if (loose.status != MoveEntryStatus.Enabled || loose.open || loose.deleted) return null
        return checkLoose(loose, null)
    }

    /** Checks [loose]'s move to [destination], or with none its deletion, showing its preview. */
    private fun checkLoose(
        loose: LooseState,
        destination: LocalDate?,
    ): Job {
        looseCheckJob?.cancel()
        updateLoose(loose.eventId) {
            it.copy(picking = false, checking = true, preview = null, notice = null, error = null, outcome = null, verified = false)
        }
        return scope
            .launch {
                val result = looseEdits.preview(loose.eventId, loose.date, destination)
                updateLoose(loose.eventId) {
                    when (result) {
                        is LoosePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                        is LoosePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                        is LoosePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                    }
                }
            }.also { looseCheckJob = it }
    }

    /** Closes the loose workout's picker or preview, sending nothing; not while it saves. */
    fun cancelLoose() {
        val loose = state.value.loose ?: return
        if (loose.saving) return
        looseCheckJob?.cancel()
        updateLoose(loose.eventId) { it.copy(picking = false, checking = false, preview = null, notice = null, error = null) }
    }

    /**
     * Saves the previewed move or deletion of the loose workout: the exact preview goes to [looseEdits], whose write then
     * refreshes the grid. A stale preview is replaced by the fresh one; a result for an athlete no longer selected is
     * dropped. Saving ends on every outcome; an exception shows as the error, a cancellation goes on. [onMoved] or
     * [onDeleted] marks the analysis out of date after any result that may have written.
     */
    fun saveLoose(): Job? {
        val loose = state.value.loose ?: return null
        val preview = loose.preview
        if (preview == null || !loose.canSave) return null
        updateLoose(loose.eventId) { it.copy(saving = true, notice = null, error = null) }
        val athleteId = session.selectedAthleteId.value
        val changed = if (preview.delete) onDeleted else onMoved
        return scope.launch {
            try {
                val result = looseEdits.save(preview, athleteId)
                if (result is LooseSaveResult.Success || result is LooseSaveResult.Failure) changed()
                if (session.selectedAthleteId.value == athleteId) updateLoose(loose.eventId) { it.saved(result) }
            } catch (e: CancellationException) {
                changed()
                throw e
            } catch (e: Exception) {
                session.services.logger("Calendar workout edit failed: $e")
                changed()
                if (session.selectedAthleteId.value == athleteId) {
                    updateLoose(loose.eventId) {
                        it.copy(error = looseFailed(e))
                    }
                }
            } finally {
                updateLoose(loose.eventId) { it.copy(saving = false) }
            }
        }
    }

    /** The loose edit's error once its save stopped on [e], which no result describes: what it wrote may need checking. */
    private fun looseFailed(e: Exception): String =
        "Saving failed unexpectedly (${e.message ?: e::class.simpleName}). Check this workout in intervals.icu."

    /** This edit once its save returned [result]. */
    private fun LooseState.saved(result: LooseSaveResult): LooseState {
        val done = copy(saving = false, preview = null)
        return when (result) {
            is LooseSaveResult.Success ->
                if (preview?.delete == true) {
                    done.copy(outcome = WORKOUT_DELETED, verified = true, deleted = true)
                } else {
                    done.copy(outcome = MOVED_AND_VERIFIED, verified = true, date = preview?.destination ?: date)
                }
            is LooseSaveResult.Failure -> done.copy(error = result.message)
            is LooseSaveResult.Stale -> done.copy(preview = result.refreshedPreview, notice = STALE_DELETE)
            is LooseSaveResult.NotWritable -> done.copy(error = result.reason)
            LooseSaveResult.Busy -> copy(saving = false, error = CHANGE_BUSY)
        }
    }

    /** Whether a click or drag on empty day space may open the editor: not while a move or a delete check is open (AC 9). */
    private val dayGesturesOpen: Boolean
        get() = state.value.move?.open != true && state.value.delete?.open != true && state.value.loose?.open != true

    /** A click on [date]'s empty day space, a past day's or another month's included: the editor on that day (AC 1, 6, 9). */
    fun clickDay(date: LocalDate) = openSpanEditor(date, date)

    /** A press on [date]'s empty day space dragged past the drag slop: a range from it, [date] marked (AC 2, 3, SPEC-8). */
    fun startRange(date: LocalDate) {
        if (dayGesturesOpen) mutableState.update { it.copy(range = RangeDrag(date, date)) }
    }

    /** The day under the pointer of the range drag, null outside every day, which marks none (AC 3, 4). */
    fun rangeTo(date: LocalDate?) = mutableState.update { it.copy(range = it.range?.copy(to = date)) }

    /** The range drag let go: the editor over its days, or nothing outside every day; either way no day stays marked (AC 2, 4). */
    fun endRange() {
        val days = state.value.range?.days
        mutableState.update { it.copy(range = null) }
        days?.let { openSpanEditor(it.start, it.endInclusive) }
    }

    /** Opens the editor on a new entry over [first] through [last], while no move or delete check is open (AC 9, 10). */
    private fun openSpanEditor(
        first: LocalDate,
        last: LocalDate,
    ) {
        val today = state.value.today ?: return
        if (!dayGesturesOpen) return
        mutableState.update { it.copy(spanReceipt = null, spanNotice = null) }
        spans.openNew(first, last, today)
    }

    /** The drawer's Edit of the span event [span] (AC 31, 33). */
    fun editSpan(span: CalendarSpan) {
        mutableState.update { it.copy(spanReceipt = null, spanNotice = null) }
        spans.openEdit(span)
    }

    /** The drawer's Delete of the span event [span], which asks first (AC 31, 44). */
    fun deleteSpan(span: CalendarSpan) {
        mutableState.update { it.copy(spanReceipt = null, spanNotice = null) }
        spans.openRemoval(span)
    }

    /**
     * What the drawer shows once a span write returned [result] (AC 27, 41, 48, 53): the saved span with its receipt,
     * nothing once it was deleted, or nothing and a line once it was gone or its deletion was not read back. The write ran under the lock, so the grid and
     * the Dashboard read again; [onSpansChanged] runs whenever it may have written.
     */
    private fun spanWritten(result: SpanWriteResult) {
        when (result) {
            is SpanWriteResult.Saved -> {
                select(CalendarSelection.Span(SpanEntry(result.span, result.span.first)))
                mutableState.update { it.copy(spanReceipt = SPAN_SAVED) }
            }
            SpanWriteResult.Removed -> clearSelection()
            SpanWriteResult.Gone -> {
                clearSelection()
                mutableState.update { it.copy(spanNotice = SPAN_GONE) }
            }
            // A removal answered but not read back closed its confirmation; the page says what is known (COR-8).
            is SpanWriteResult.Unconfirmed ->
                if (spans.state.value.editor == null) {
                    clearSelection()
                    mutableState.update { it.copy(spanNotice = result.message) }
                }
            else -> Unit
        }
        if (result.mayHaveWritten) onSpansChanged()
    }

    /** Today in the athlete's timezone, read once and kept, so every load can build the grid. */
    private suspend fun today(): LocalDate =
        state.value.today ?: session.today().also { today -> mutableState.update { it.copy(today = it.today ?: today) } }

    /**
     * Reads the events and runs around the month on the grid now and builds it, with the away periods last read; as a
     * reread begun once [writes] writes had finished, when [refresh] reads it.
     */
    private suspend fun loadMonth(writes: Long? = null) {
        val month = state.value.month ?: return
        val today = today()
        val (from, to) = MonthGrid.readSpan(month)
        // The read span's own events, and in a read of their own those that began up to a year before the grid and may
        // still cover it (AC 148).
        val earlier = session.eventsWithLookback(MonthGrid.span(month).first, from.minusDays(1))
        val events = EventSpans.overlapping((earlier + session.events(from, to)).distinctBy { it.id }, from, to)
        val listed = if (from <= today) session.activities(from, minOf(to, today)) else emptyList()
        val activities = withWorkIntervals(listed, events)
        if (state.value.month != month) return
        monthEvents = events
        monthActivities = activities
        rebuildGrid(writes)
    }

    /**
     * [runs] with the recorded intervals of those paired with one of [events], so a done workout can say how far off its
     * pace it ran ([paceMissSecPerMi]); without them when that read fails, since the grid needs none to show.
     */
    private suspend fun withWorkIntervals(
        runs: List<RunActivity>,
        events: List<CalendarEvent>,
    ): List<RunActivity> {
        val eventIds = events.filter { it.category == CalendarEvent.WORKOUT }.map { it.id }.toSet()
        val paired = runs.filter { it.pairedEventId in eventIds }.map { it.id }.toSet()
        return try {
            session.withIntervals(runs, paired)
        } catch (e: IntervalsApiException) {
            runs
        }
    }

    /**
     * Reads [folderId]'s workouts for zones and volumes and dates them, then, with [rebuild], rebuilds the grid; dropped
     * when another folder was chosen meanwhile.
     */
    private suspend fun loadCalendar(
        folderId: Long?,
        rebuild: Boolean = true,
    ) {
        val folder = state.value.folders.firstOrNull { it.id == folderId }
        val listed = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        // A workout its record lists as deleted is off the grid, its folder still holding it or not (availability SPEC AC 111);
        // one whose event is gone while the folder holds it is listed to remove again (SPEC-5). One whose deletion's outcome
        // is not known stays on the grid, listed to check again (COR-1).
        val record = folderId?.let(records::get)
        val deleted = record?.deletedWorkouts.orEmpty()
        val workouts = listed.filterNot { it.id in record?.recordedDeletions.orEmpty() }
        val athleteId = session.selectedAthleteId.value
        val unfinished =
            listed.mapNotNull { w ->
                deleted[w.id]
                    ?.takeIf { it.athleteId == athleteId && it.state != DeletionState.COMPLETE }
                    ?.let {
                        val date = LocalDate.parse(it.date)
                        val pending = it.state == DeletionState.PENDING
                        // Dated before today, Retry would refuse it (RR-3).
                        val past =
                            !pending &&
                                (Triple(athleteId, folderId, w.id) in pastLeftovers || state.value.today?.let(date::isBefore) == true)
                        UnfinishedDelete(w.id, w.name, date, pending, past)
                    }
            }
        if (state.value.selectedFolderId != folderId) return
        folderWorkouts = workouts.associateBy { it.id }
        val calendar = folder?.let { f -> CalendarMapper.folderCalendar(f, workouts) }
        // Only those that apply: a deviation lapses while a workout it involves is on another date than the one stored
        // (move SPEC AC 126).
        val dates = (calendar as? FolderCalendar.Aligned)?.dated.orEmpty().associate { (w, date) -> w.id to date }
        val deviations =
            PlanDeviations
                .live(folderId?.let(records::get)?.let(DtoMapping::acceptedDeviations).orEmpty(), dates)
                .groupBy { it.workoutId }
        mutableState.update { it.copy(calendar = calendar, deviations = deviations, unfinishedDeletes = unfinished) }
        if (rebuild) rebuildGrid()
    }

    /**
     * Builds the grid from the reads so far and re-points the open detail at its rebuilt chip or span, if still shown.
     * An away period's detail follows the period by its stable id, off the grid too, and closes once it is deleted. Built
     * by a reread begun once [writes] writes had finished, it shows a saved move those writes made as read, in the same
     * update, so its sessions never show twice or in their old places (COR-2).
     */
    private fun rebuildGrid(writes: Long? = null) {
        val st = state.value
        val month = st.month ?: return
        val today = st.today ?: return
        val folderId = st.selectedFolderId
        // A plan's events whose link a move dropped, on this athlete's calendar (move SPEC AC 132).
        val athleteId = session.selectedAthleteId.value
        val movedOf = { id: Long? -> MovedEvents.of(id?.let(records::get), id, session.ownerId, athleteId, monthEvents) }
        val unapplied =
            (st.calendar as? FolderCalendar.Aligned)
                ?.takeIf { folderId != null && folderId != st.appliedPlanId }
                ?.let { UnappliedPlan(checkNotNull(folderId), it.dated, st.appliedPlanId, movedOf(st.appliedPlanId).keys) }
        movedEvents = movedOf(folderId)
        appliedMovedEvents = movedOf(st.appliedPlanId).keys
        // The selected plan's chips measured as its record says, so its week totals agree with its checks (COR-1).
        val walksCounted = folderId?.let(records::get).walksCountedIn
        val weeks =
            MonthGrid.build(month, monthEvents, monthActivities, folderWorkouts, today, awaySpans, unapplied, movedEvents, walksCounted)
        writes?.let { rereadSeen = maxOf(rereadSeen, it) }
        mutableState.update { s0 ->
            val s = writes?.let { s0.reread(it) } ?: s0
            val days = weeks.flatMap { it.days }
            val selection =
                when (val sel = s.selection) {
                    is CalendarSelection.Entry ->
                        days.flatMap { it.entries }.firstOrNull { it.sameAs(sel.entry) }?.let(CalendarSelection::Entry) ?: sel
                    is CalendarSelection.Span -> {
                        val id = sel.entry.span.eventId
                        days.flatMap { it.spans }.firstOrNull { it.span.eventId == id }?.let(CalendarSelection::Span)
                            ?: if (sel.entry.span.kind == SpanKind.AWAY) {
                                awaySpans.firstOrNull { it.eventId == id }?.let { CalendarSelection.Span(sel.entry.copy(span = it)) }
                            } else {
                                sel
                            }
                    }
                    null -> null
                }
            s.copy(weeks = weeks, selection = selection)
        }
    }

    /**
     * A load of [kind] reporting its status. A failed read of the grid's plan or month leaves rows built for another plan
     * or month, so they and the open detail go, and only the error shows until a read succeeds (RR-2).
     */
    private fun runner(kind: Kind) =
        LoadRunner(scope, session) { loading, error ->
            statuses[kind] = loading to error
            mutableState.update {
                val status =
                    it.copy(
                        loading = statuses.values.any { s -> s.first },
                        error = Kind.entries.firstNotNullOfOrNull { k -> statuses[k]?.second },
                    )
                if (error != null && kind != Kind.AWAY) status.copy(weeks = emptyList(), selection = null) else status
            }
        }

    companion object {
        /** The intervals.icu page of activity [id], which the drawer opens for a completed run (SPEC AC 110). */
        fun activityUrl(id: String): String = "https://intervals.icu/activities/$id"

        /** The intervals.icu page of [entry]'s run, by the activity's id, null for an entry with no run (SPEC AC 110). */
        fun activityUrl(entry: DayEntry): String? = entry.activity?.let { activityUrl(it.id) }

        /** What the plan picker and the athlete switcher say while a move is saving, which neither may change (move-B RR-2). */
        const val SAVING_MOVE = "Saving move…"

        /** What the plan picker and the athlete switcher say while a workout's deletion is sent, which neither may change (COR-4). */
        const val DELETING = "Deleting…"

        /** What Check again says when it still could not tell whether a deletion went through (COR-1). */
        const val STILL_NOT_KNOWN = "Still couldn't tell whether it was deleted; try again once intervals.icu can be read."

        /** What the drawer says when Save found the plan changed since the preview, which it shows checked again (move SPEC AC 89). */
        const val STALE_MOVE = "This plan changed; review the move again"
    }
}
