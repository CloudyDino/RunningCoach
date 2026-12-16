package com.runningcoach.ui

import com.runningcoach.app.ANALYSIS_EVENTS_AHEAD_DAYS
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.LoosePreviewResult
import com.runningcoach.app.LooseSaveResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.app.methodId
import com.runningcoach.app.preferenceReadResources
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.plus
import kotlinx.datetime.yearMonth
import kotlin.concurrent.Volatile

/**
 * Loads the calendar for the selected athlete, and again, back on the applied plan, whenever another athlete is
 * selected, or after any write for the session finishes. Folder and plan reloads, folder choice and month navigation run
 * independently, so none cancels another; every one that builds the grid first makes sure today is known. The move of a
 * workout is checked and written by [services] (move SPEC C21); [onMoved] runs after a save that may have written, one
 * stopped by an exception or cancelled included. A workout's deletion is checked and sent by [services], which settles
 * the athlete's unfinished deletions as the calendar first loads for them and on Check again (SPEC-5, COR-1);
 * [onDeleted] runs after a confirmation or retry that may have removed anything, and after a settling that changed a
 * deletion (COR-6). A click or drag on empty day space opens [spans]' editor, which adds, edits and deletes sick,
 * injured and holiday events; [onSpansChanged] runs after any of its writes that may have changed one.
 */
internal class CalendarHolder(
    private val session: CalendarSession,
    private val scope: CoroutineScope,
    private val services: CalendarServices,
    private val timeOff: TimeOffSession,
    val gate: CalendarEditGate = AlwaysReadyCalendarEditGate(),
    val recovery: CalendarRecovery = NoCalendarRecovery(),
    private val onDeleted: () -> Unit = {},
    private val onSpansChanged: () -> Unit = {},
    private val onMoved: () -> Unit = {},
) : CalendarEditActions,
    LooseCalendarActions {
    private val mutableState = MutableStateFlow(CalendarState())
    override val state: StateFlow<CalendarState> = mutableState.asStateFlow()

    /** The athlete whose calendar this is. */
    val athlete: StateFlow<String> get() = session.selectedAthleteId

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
    private var recoveryJob: Job? = null
    private var lockCheck: () -> Boolean = { false }

    // A deferred drop belongs to the entry and selection whose gate is answering (A-D32/D33).
    private data class DeferredDrop(
        val entry: DayEntry,
        val destination: LocalDate,
        val selection: Int,
    )

    private var deferredDrop: DeferredDrop? = null
    private var selectionToken = 0
    private var preparedEntry: DayEntry? = null

    // Bumped when another athlete is selected, so a result for work begun under an earlier selection is dropped even
    // when the athlete id matches again, A→B→A included (A-D58); the jobs' cancellation is the first line, this the second.
    private var generation = 0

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
            timeOff,
            scope,
            known = { EventSpans.spans(monthEvents) + awaySpans },
            onResult = ::spanWritten,
            readKnown = {
                athleteId,
                first,
                last,
                ->
                EventSpans.spans(session.eventsOverlapping(first, last, athleteId))
            },
        )

    init {
        refreshCalendar()
        recoveryJob =
            scope.launch {
                settleDeletes()
                recovery.refresh()
            }
        session.onAthleteChange(scope) {
            // The owner's folders and their methods stay; nothing of the previous athlete is shown under the new selection.
            generation++
            selectionChanged()
            gate.reset()
            listOf(refreshes, folderLoads, monthLoads, awayLoads).forEach(LoadRunner::cancel)
            // An open picker, preview or delete check closes with nothing sent (move SPEC AC 73).
            listOfNotNull(statusJob, previewJob, deleteStatusJob, deleteCheckJob, looseStatusJob, looseCheckJob).forEach(Job::cancel)
            statuses.clear()
            mutableState.update { CalendarState(folders = it.folders, methods = it.methods, month = it.month) }
            monthEvents = emptyList()
            monthActivities = emptyList()
            awaySpans = emptyList()
            folderWorkouts = emptyMap()
            refreshCalendar()
            val previousRecovery = recoveryJob
            recoveryJob =
                scope.launch {
                    previousRecovery?.join()
                    settleDeletes()
                    recovery.refresh()
                }
        }
        // A finished write (a plan created or applied, a suggestion accepted) may change the folders, the applied plan
        // and the workouts on the grid.
        scope.launch {
            session.writes.finishedWrites
                .drop(1)
                .collect { refreshCalendar() }
        }
    }

    /** Binds the session-wide lock after this holder has been created as one of the lock's sources. */
    fun withLock(lock: LockState) {
        lockCheck = lock::isLocked
    }

    /**
     * Reloads folders and the applied plan, the plan records and the athlete's away periods, the selected folder's
     * workouts and the month on the grid, which is built once from all of them; follows the applied plan when it was the
     * one selected, so a plan a write applied shows at once, else keeps the selected folder while it exists, else selects
     * the applied plan. Once it ends, or fails, a saved move whose writes finished before it began
     * stops showing its sessions over the grid ([MoveState.landing]): the grid shows them as read, or the error.
     */
    fun refresh(): Job {
        if (lockCheck()) return completedJob()
        queueRecovery()
        return refreshCalendar()
    }

    /** Reloads without consulting the lock, for lifecycle and post-write work already in progress. */
    private fun refreshCalendar(): Job {
        val writes = session.writes.finishedWrites.value
        return refreshes.launch { rereading(writes) { reload(writes) } }
    }

    /**
     * Settles the athlete's unfinished deletions; one that changed makes the analysis out of date (COR-6) and the
     * calendar reads again, the read it settled differing from the one on the grid.
     */
    private suspend fun settleDeletes(athleteId: String = session.selectedAthleteId.value): Boolean =
        services.settleDeletes(athleteId).also { changed ->
            if (changed) {
                onDeleted()
                refreshCalendar()
            }
        }

    /** Reads the pending-write panels again after a write that may have left one pending (A-D54). */
    private fun afterWrite() {
        queueRecovery()
    }

    /** Reads the pending-write panels again on Check again, which sends nothing. */
    fun refreshRecovery() {
        if (lockCheck()) return
        queueRecovery()
    }

    private fun queueRecovery() {
        val previous = recoveryJob
        recoveryJob =
            scope.launch {
                previous?.join()
                recovery.refresh()
            }
    }

    /** The athlete's display name, which the pending-write panels name their entries with. */
    val athleteNames: (String) -> String
        get() = session.athleteName

    /** Starts the plan history the gate needs for the shown entry, and prepares its edit again once it is verified (A-D24). */
    fun startGateHistory(): Job? {
        val job = gate.startHistory() ?: return null
        scope.launch {
            job.join()
            if (!job.isCancelled) prepareEdit((state.value.selection as? CalendarSelection.Entry)?.entry)
        }
        return job
    }

    /** Checks the pending calendar edit the user confirmed went through, then reads the calendar again. */
    fun confirmPendingEdit(edit: CalendarPendingEdit): Job? =
        scope.launch {
            recoveryJob?.join()
            recovery.confirmChecked(edit)
            refreshCalendar()
        }

    private fun selectionChanged() {
        selectionToken++
        deferredDrop = null
        preparedEntry = null
    }

    private fun completedJob(): Job = Job().apply { complete() }

    /** [refresh]'s reads, the grid rebuilt from them as a reread begun once [writes] writes had finished. */
    private suspend fun reload(writes: Long) {
        val plan = session.trainingPlan()
        val folders = session.ownerFolders()
        val athleteId = session.selectedAthleteId.value
        val appliedPlanId = plan.trainingPlanId
        val today = session.today(plan)
        // The selection follows the plan, the folders and the current state alone, so it is settled before the
        // preferences are read; the records are then read scoped to the selected folder (A-D9), not the whole file.
        val current = state.value
        val onApplied = current.selectedFolderId == null || current.selectedFolderId == current.appliedPlanId
        val kept = current.selectedFolderId?.takeIf { id -> folders.any { f -> f.id == id } }
        val selected = appliedPlanId.takeIf { onApplied } ?: kept ?: appliedPlanId
        // Another plan closes the previous one's move, as choosing it in the picker does (move SPEC AC 73).
        val switched = current.selectedFolderId != null && selected != current.selectedFolderId && current.lockHint == null
        val prefs = readPrefs(selected, athleteId)
        val ownedFolders = folders.filter { it.athleteId == session.ownerId }.map { it.id }.toSet()
        val ownedRecords =
            prefs
                ?.plans
                ?.values
                .orEmpty()
                .filter {
                    it.folderId in ownedFolders &&
                        it.ownerId == session.ownerId &&
                        it.athleteId in session.athleteIds
                }
        val records = ownedRecords.filter { it.athleteId == athleteId }
        val recordMap = records.associateBy { it.folderId }
        this@CalendarHolder.records = recordMap
        applyAway(prefs?.settings(athleteId)?.awayPeriods)
        mutableState.update {
            it.copy(
                folders = folders,
                // The picker names methods for the owner's library regardless of which athlete a folder last served.
                methods = ownedRecords.mapNotNull { r -> r.methodId?.let { r.folderId to it } }.toMap(),
                appliedPlanId = appliedPlanId,
                selectedFolderId = selected,
                today = today,
                month = it.month ?: today.yearMonth,
                // The selected folder's record is not known on this device, so its plan settings show as unknown.
                planSettingsUnknown = selected != null && recordMap[selected] == null,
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
        if (writes >= landingAfter) copy(move = move?.copy(landing = emptyList()), loose = loose?.copy(landing = emptyList())) else this

    /**
     * Reads the selected athlete's away periods again and rebuilds the grid with them, after a change in Settings; the
     * month's events and runs are kept.
     */
    fun reloadAwayPeriods(): Job =
        awayLoads.launch {
            val athleteId = session.selectedAthleteId.value
            val folderId = state.value.selectedFolderId
            val prefs = readPrefs(folderId, athleteId)
            if (athleteId != session.selectedAthleteId.value) return@launch
            applyAway(prefs?.settings(athleteId)?.awayPeriods)
            rebuildGrid()
        }

    /**
     * The stored preferences for [athleteId] and the selected folder [folderId], null when they cannot be read: the
     * calendar then shows without records or away periods. The read is scoped to those partitions (A-D9), so a device
     * that partitions its preferences reads no other folder's record.
     */
    private suspend fun readPrefs(
        folderId: Long?,
        athleteId: String,
    ): AppPreferences? =
        try {
            session.loadPreferences(preferenceReadResources(athleteId, session.ownerId, folderId))
        } catch (e: PreferencesException) {
            session.log("Calendar preferences unreadable: ${e.message}")
            AppPreferences().takeIf { e.missing }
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
        if (lockCheck()) return completedJob()
        if (month == state.value.month) {
            mutableState.update {
                it.copy(
                    dismissed = false,
                    move = it.move?.copy(picking = false),
                    loose = it.loose?.copy(picking = false),
                )
            }
            return completedJob()
        }
        mutableState.update { st ->
            val move =
                st.move
                    ?.copy(picking = false, landing = emptyList(), overlaid = false)
            val loose =
                st.loose
                    ?.copy(picking = false, landing = emptyList(), overlaid = false)
            st.copy(month = month, dismissed = false, move = move, loose = loose)
        }
        return monthLoads.launch { loadMonth() }
    }

    /** Shows the month after or before the current one. */
    fun stepMonth(by: Long): Job =
        showMonth(
            (
                state.value.month ?: session.deviceToday().let { YearMonth(it.year, it.month) }
            ).plus(by, DateTimeUnit.MONTH),
        )

    /** Shows the month holding today. */
    fun showToday(): Job =
        if (lockCheck()) {
            completedJob()
        } else {
            state.value.today?.let { showMonth(it.yearMonth) }
                ?: monthLoads.launch {
                    val today = today()
                    mutableState.update { it.copy(month = today.yearMonth) }
                    loadMonth()
                }
        }

    /**
     * Shows folder [id] on the calendar. Another plan closes the previous one's date picker and preview, and its Save
     * goes with them (move SPEC AC 73). While a move is saving or a deletion is sent it does nothing, and the write goes on
     * with its outcome in view ([CalendarState.lockHint], COR-4).
     */
    fun selectFolder(id: Long): Job {
        if (lockCheck() || state.value.lockHint != null) return completedJob()
        selectionChanged()
        gate.reset()
        if (id != state.value.selectedFolderId) {
            listOfNotNull(statusJob, previewJob, deleteStatusJob, deleteCheckJob, looseStatusJob, looseCheckJob).forEach(Job::cancel)
            mutableState.update { it.copy(move = null, delete = null, loose = null, unfinishedDeletes = emptyList(), retryError = null) }
        }
        mutableState.update { it.copy(selectedFolderId = id, dismissed = false) }
        return folderLoads.launch { loadCalendar(id) }
    }

    /** Opens [selection]'s detail, with the move of a movable workout (move SPEC AC 1–10), in place of an open editor. */
    fun select(selection: CalendarSelection) {
        if (lockCheck()) return
        selectForDetail(selection)
    }

    /** Selects a holder-owned result even while its write still holds the session lock. */
    private fun selectForDetail(selection: CalendarSelection) {
        selectionChanged()
        spans.cancel()
        mutableState.update { it.copy(selection = selection, dismissed = false, spanReceipt = null, spanNotice = null) }
        prepareEdit((selection as? CalendarSelection.Entry)?.entry)
    }

    /** Opens [entry]'s detail. */
    fun select(entry: DayEntry) = select(CalendarSelection.Entry(entry))

    /**
     * The drawer shows [shown], the docked default entry while none is chosen (CA-12): its move then follows it as a
     * chosen chip's does (move SPEC AC 1–10).
     */
    fun showDefault(shown: CalendarSelection?) {
        if (lockCheck() || state.value.selection != null) return
        selectionChanged()
        // A docked default is not a user choice: a partial-history device must not start its browser safety checks.
        if (gate.partialHistory) return
        prepareEdit((shown as? CalendarSelection.Entry)?.entry)
    }

    /**
     * Prepares the edit of [entry] once it is chosen or docked, after the gate has answered (A-D24, R3): the gate is
     * consulted undispatched, so the desktop's gate, which answers [CalendarEditPreparation.Ready] without suspending,
     * prepares the edit as it always has, while the web's gate checks history and method first and suspends until it
     * has. A refusal prepares no edit; the gate's own status says why.
     */
    private fun prepareEdit(entry: DayEntry?) {
        if (entry == null) {
            startMove(null)
            startDelete(null)
            startLoose(null)
            return
        }
        val current = generation
        val selection = selectionToken
        preparedEntry = entry
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            when (gate.prepare(entry, state.value)) {
                CalendarEditPreparation.Ready -> {
                    if (!preparationIsCurrent(current, selection, entry)) return@launch
                    startMove(entry)
                    startDelete(entry)
                    startLoose(entry)
                    applyDeferredDrop(entry, selection)
                }
                is CalendarEditPreparation.Refused -> {
                    if (!preparationIsCurrent(current, selection, entry)) return@launch
                    if (!gate.status.value.needsHistory && !gate.status.value.needsMethod) deferredDrop = null
                    startMove(null)
                    startDelete(null)
                    startLoose(null)
                }
            }
        }
    }

    /**
     * Applies a drop let go while the gate was still answering its day, once the edit is ready (A-D32/D33); the preview
     * shows a hard block as on the desktop, and nothing is applied for an edit that is not ready.
     */
    private fun applyDeferredDrop(
        entry: DayEntry,
        selection: Int,
    ) {
        val drop = deferredDrop?.takeIf { it.selection == selection && it.entry.sameAs(entry) } ?: return
        deferredDrop = null
        if (state.value.loose != null) {
            chooseLooseDate(drop.destination)
        } else if (state.value.move != null) {
            chooseMoveDate(drop.destination)
        }
    }

    private fun preparationIsCurrent(
        generation: Int,
        selection: Int,
        entry: DayEntry,
    ): Boolean =
        generation == this.generation &&
            selection == selectionToken &&
            preparedEntry?.sameAs(entry) == true

    /**
     * Closes the detail, the docked default included, until a chip or span is chosen or the month or plan changes; Esc
     * on the overlaid detail calls it too (SPEC AC 112).
     */
    fun clearSelection() {
        selectionChanged()
        gate.reset()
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
    fun draggable(entry: DayEntry): Boolean = !lockCheck() && (movable(entry) || looseWorkout(entry)) && !entry.race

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
        statusJob = scope.launch { services.moveStatus(folderId, workoutId).let { s -> updateMove(workoutId) { it.copy(status = s) } } }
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
        val range = MoveCheck.planRange(plan, record?.goalRaceDate?.let(kotlinx.datetime.LocalDate::parse))
        return maxOf(today, range.start)..range.endInclusive
    }

    /** [transform]s the move of workout [workoutId], if it is still the one shown. */
    private fun updateMove(
        workoutId: Long,
        transform: (MoveState) -> MoveState,
    ) = mutableState.update { s -> s.copy(move = s.move?.takeIf { it.workoutId == workoutId }?.let(transform) ?: s.move) }

    /** Opens the date picker of "Move to…" when it is enabled (move SPEC AC 13). */
    override fun openMovePicker() {
        val move = state.value.move ?: return
        if (move.status != MoveEntryStatus.Enabled || move.saving) return
        updateMove(move.workoutId) { it.copy(picking = true, error = null, verified = false, report = null) }
    }

    /**
     * Checks the move of the drawer's workout to [date] (move SPEC AC 15–17, 21, 68): its own date closes the picker
     * with no preview; any other is previewed, whether the picker offers it or not, with acceptance and reason cleared.
     */
    override fun chooseMoveDate(date: LocalDate): Job? {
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
                val result = services.movePreview(move.folderId, move.workoutId, date)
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
     * own day, or a drop outside the grid. While the gate has not yet answered the edit, the drop is deferred to it
     * (A-D32/D33), applied once the gate answers.
     */
    fun drop(
        entry: DayEntry,
        date: LocalDate?,
    ): Job? {
        if (lockCheck()) return null
        if (date == null || date == entry.date || !draggable(entry)) return null
        val selected = (state.value.selection as? CalendarSelection.Entry)?.entry
        if (selected?.sameAs(entry) != true) selectForDetail(CalendarSelection.Entry(entry))
        // The web gate prepares the edit asynchronously, so the edit may not be ready yet; the drop is then deferred.
        val ready = if (looseWorkout(entry)) state.value.loose != null else state.value.move != null
        if (!ready) {
            deferredDrop = DeferredDrop(entry, date, selectionToken)
            return null
        }
        return if (looseWorkout(entry)) chooseLooseDate(date) else chooseMoveDate(date)
    }

    /** Clears the preview and the picker, sending nothing (move SPEC AC 69); not while a save runs (AC 72). */
    override fun cancelMove() {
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
    override fun setDeviationAccepted(accepted: Boolean) {
        val move = state.value.move?.takeUnless { it.saving } ?: return
        updateMove(move.workoutId) { it.copy(accepted = accepted) }
    }

    /**
     * The deviation's reason as typed (move SPEC AC 66): an edit that would take it past
     * [PlanDeviations.MAX_REASON_LENGTH] characters, a paste among them, is not taken, the reason kept as it was, and
     * [MoveState.reasonTooLong] says why.
     */
    override fun setDeviationReason(reason: String) {
        val move = state.value.move?.takeUnless { it.saving } ?: return
        val tooLong = reason.length > PlanDeviations.MAX_REASON_LENGTH
        updateMove(move.workoutId) { if (tooLong) it.copy(reasonTooLong = true) else it.copy(reason = reason, reasonTooLong = false) }
    }

    /**
     * Saves the previewed move when Save is enabled (move SPEC AC 25, 65, 72, 89, 115, 117): the exact preview goes to
     * [services], whose write then refreshes the grid. A stale preview is replaced by the fresh one, acceptance and reason
     * cleared; a result for an athlete no longer selected is dropped. Saving ends on every outcome, a cancelled save or
     * an unexpected exception included, so the plan picker and the athlete switcher unlock; an exception shows as the
     * move's error, a cancellation goes on.
     */
    override fun saveMove(): Job? {
        val move = state.value.move ?: return null
        val preview = move.preview
        if (preview == null || !move.canSave) return null
        updateMove(move.workoutId) { it.copy(saving = true, notice = null, error = null, overlaid = true) }
        val athleteId = session.selectedAthleteId.value
        val current = generation
        return scope.launch {
            try {
                val result = services.moveSave(preview, move.accepted, move.reason, athleteId)
                if (result is MoveSaveResult.Success || result is MoveSaveResult.VerificationFailed || result is MoveSaveResult.Failure) {
                    onMoved()
                }
                // Only a reread begun after these writes shows the move.
                if (result is MoveSaveResult.Success) landingAfter = session.writes.finishedWrites.value
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateMove(move.workoutId) { it.saved(result) }
                }
            } catch (e: CancellationException) {
                // Cancelled, it may have written before it restored (move-C RR-3), so the analysis is told (COR-3).
                onMoved()
                throw e
            } catch (e: Exception) {
                session.log("Move save failed: $e")
                // What it wrote is unknown (COR-3); its sessions no longer show on their new dates.
                if (calendarWriteFailure(e) == null) onMoved()
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateMove(move.workoutId) { it.copy(error = moveFailed(e), overlaid = false) }
                }
            } finally {
                updateMove(move.workoutId) { it.copy(saving = false) }
                afterWrite()
            }
        }
    }

    /** The move's error once its save stopped on [e], which no result describes: what it wrote may need checking. */
    private fun moveFailed(e: Exception): String =
        calendarWriteFailure(e)
            ?: "Saving the move failed unexpectedly (${e.message ?: e::class.simpleName}). Check this plan's workouts in intervals.icu."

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
            scope.launch { services.deleteStatus(folderId, workout.id).let { s -> updateDelete(workout.id) { it.copy(status = s) } } }
    }

    /** [transform]s the deletion of workout [workoutId], if it is still the one shown. */
    private fun updateDelete(
        workoutId: Long,
        transform: (DeleteState) -> DeleteState,
    ) = mutableState.update { s -> s.copy(delete = s.delete?.takeIf { it.workoutId == workoutId }?.let(transform) ?: s.delete) }

    /** Checks the deletion of the drawer's workout when "Delete workout" is enabled and no move is open (AC 86, 87). */
    override fun openDeleteCheck(): Job? {
        val delete = state.value.delete ?: return null
        if (delete.status != MoveEntryStatus.Enabled || delete.open || state.value.move?.open == true) return null
        updateDelete(delete.workoutId) { it.copy(checking = true, preview = null, notice = null, error = null, outcome = null) }
        return scope
            .launch {
                val result = services.deleteCheck(delete.folderId, delete.workoutId)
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
    override fun cancelDelete() {
        val delete = state.value.delete ?: return
        if (delete.deleting) return
        deleteCheckJob?.cancel()
        updateDelete(delete.workoutId) { it.copy(checking = false, preview = null, notice = null, error = null) }
    }

    /**
     * Confirms the checked deletion (AC 91, 93–105): the exact check shown goes to [services], whose write then refreshes
     * the grid and the Dashboard; [onDeleted] marks the analysis out of date. A stale check is replaced by the fresh one;
     * a result for an athlete no longer selected is dropped. Deleting ends on every outcome; an exception shows as the
     * deletion's error, a cancellation goes on.
     */
    override fun confirmDelete(): Job? {
        val delete = state.value.delete ?: return null
        val preview = delete.preview
        if (preview == null || delete.deleting || preview.check.hardBlocks.isNotEmpty()) return null
        updateDelete(delete.workoutId) { it.copy(deleting = true, notice = null, error = null) }
        val athleteId = session.selectedAthleteId.value
        val current = generation
        return scope.launch {
            try {
                val result = services.deleteConfirm(preview, athleteId)
                if (result.mayHaveRemoved) onDeleted()
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateDelete(delete.workoutId) { it.confirmed(result) }
                }
            } catch (e: CancellationException) {
                onDeleted()
                throw e
            } catch (e: Exception) {
                session.log("Workout deletion failed: $e")
                if (calendarWriteFailure(e) == null) onDeleted()
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateDelete(delete.workoutId) { it.copy(error = deleteFailed(e)) }
                }
            } finally {
                updateDelete(delete.workoutId) { it.copy(deleting = false) }
                afterWrite()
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
        calendarWriteFailure(e)
            ?: "Deleting failed unexpectedly (${e.message ?: e::class.simpleName}). Check this workout in intervals.icu."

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
    override fun retryDelete(workoutId: Long): Job? {
        val st = state.value
        val folderId = st.selectedFolderId
        if (folderId == null || st.retrying) return null
        val athleteId = session.selectedAthleteId.value
        mutableState.update { it.copy(retrying = true, retryError = null) }
        return scope.launch {
            try {
                val error =
                    when (val result = services.deleteRetry(folderId, workoutId, athleteId)) {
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
                afterWrite()
            }
        }
    }

    /**
     * Checks again whether the selected athlete's deletions whose outcome is not known went through (COR-1): each one
     * whose event is still there stays in the plan with its deletion dropped, one whose event is gone is recorded as
     * deleted; the grid reads again either way. Says so when nothing could be settled, as while intervals.icu cannot be
     * read.
     */
    override fun checkDeletes(): Job? {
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
        val last = today.plus(ANALYSIS_EVENTS_AHEAD_DAYS, DateTimeUnit.DAY)
        mutableState.update { it.copy(loose = LooseState(event.id, entry.title, entry.date, today, last)) }
        looseStatusJob =
            scope.launch {
                services.looseStatus(event.id, entry.date).let { s -> updateLoose(event.id) { it.copy(status = s) } }
            }
    }

    /** [transform]s the loose workout's edit of event [eventId], if it is still the one shown. */
    private fun updateLoose(
        eventId: Long,
        transform: (LooseState) -> LooseState,
    ) = mutableState.update { s -> s.copy(loose = s.loose?.takeIf { it.eventId == eventId }?.let(transform) ?: s.loose) }

    /** Opens the loose workout's date picker when its actions are enabled. */
    override fun openLoosePicker() {
        val loose = state.value.loose ?: return
        if (loose.status != MoveEntryStatus.Enabled || loose.open || loose.deleted) return
        updateLoose(loose.eventId) { it.copy(picking = true, notice = null, error = null, outcome = null, verified = false) }
    }

    /** Previews the loose workout's move to [date]: its own date closes the picker; any other is checked, offered or not. */
    override fun chooseLooseDate(date: LocalDate): Job? {
        val loose = state.value.loose ?: return null
        if (loose.saving || loose.deleted) return null
        if (date == loose.date) {
            updateLoose(loose.eventId) { it.copy(picking = false) }
            return null
        }
        return checkLoose(loose, date)
    }

    /** Previews the loose workout's deletion when its actions are enabled. */
    override fun openLooseDelete(): Job? {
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
            it.copy(
                picking = false,
                checking = true,
                preview = null,
                notice = null,
                error = null,
                outcome = null,
                verified = false,
                to = destination,
                landing = emptyList(),
                overlaid = true,
            )
        }
        return scope
            .launch {
                val result = services.loosePreview(loose.eventId, loose.date, destination)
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
    override fun cancelLoose() {
        val loose = state.value.loose ?: return
        if (loose.saving) return
        looseCheckJob?.cancel()
        updateLoose(loose.eventId) { it.copy(picking = false, checking = false, preview = null, notice = null, error = null) }
    }

    /**
     * Saves the previewed move or deletion of the loose workout: the exact preview goes to [services], whose write then
     * refreshes the grid. A stale preview is replaced by the fresh one; a result for an athlete no longer selected is
     * dropped. Saving ends on every outcome; an exception shows as the error, a cancellation goes on. [onMoved] or
     * [onDeleted] marks the analysis out of date after any result that may have written.
     */
    override fun saveLoose(): Job? {
        val loose = state.value.loose ?: return null
        val preview = loose.preview
        if (preview == null || !loose.canSave) return null
        updateLoose(loose.eventId) { it.copy(saving = true, notice = null, error = null) }
        val athleteId = session.selectedAthleteId.value
        val current = generation
        val changed = if (preview.delete) onDeleted else onMoved
        return scope.launch {
            try {
                val result = services.looseSave(preview, athleteId)
                if (result is LooseSaveResult.Success && !preview.delete) landingAfter = session.writes.finishedWrites.value
                if (result is LooseSaveResult.Success || result is LooseSaveResult.Failure) changed()
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateLoose(loose.eventId) { it.saved(result) }
                }
            } catch (e: CancellationException) {
                changed()
                throw e
            } catch (e: Exception) {
                session.log("Calendar workout edit failed: $e")
                if (calendarWriteFailure(e) == null) changed()
                if (current == generation && session.selectedAthleteId.value == athleteId) {
                    updateLoose(loose.eventId) {
                        it.copy(error = looseFailed(e))
                    }
                }
            } finally {
                updateLoose(loose.eventId) { it.copy(saving = false) }
                afterWrite()
            }
        }
    }

    /** The loose edit's error once its save stopped on [e], which no result describes: what it wrote may need checking. */
    private fun looseFailed(e: Exception): String =
        calendarWriteFailure(e)
            ?: "Saving failed unexpectedly (${e.message ?: e::class.simpleName}). Check this workout in intervals.icu."

    /** This edit once its save returned [result]. */
    private fun LooseState.saved(result: LooseSaveResult): LooseState {
        val done = copy(saving = false, preview = null)
        return when (result) {
            is LooseSaveResult.Success ->
                if (preview?.delete == true) {
                    done.copy(outcome = WORKOUT_DELETED, verified = true, deleted = true)
                } else {
                    done.copy(
                        outcome = MOVED_AND_VERIFIED,
                        verified = true,
                        date = preview?.destination ?: date,
                        landing =
                            preview
                                ?.changes
                                ?.let(::looseSwapSlots)
                                ?.takeIf { rereadSeen < landingAfter }
                                .orEmpty(),
                    )
                }
            is LooseSaveResult.Failure -> done.copy(error = result.message)
            is LooseSaveResult.Stale -> done.copy(preview = result.refreshedPreview, notice = STALE_DELETE)
            is LooseSaveResult.NotWritable -> done.copy(error = result.reason)
            // Another write is in flight and may have changed the calendar, so the preview can no longer be trusted (A-D47).
            LooseSaveResult.Busy -> done.copy(error = CHANGE_BUSY)
        }
    }

    /** Whether a click or drag on empty day space may open the editor: not while a move or a delete check is open (AC 9). */
    private val dayGesturesOpen: Boolean
        get() = state.value.move?.open != true && state.value.delete?.open != true && state.value.loose?.open != true

    /** A click on [date]'s empty day space, a past day's or another month's included: the editor on that day (AC 1, 6, 9). */
    fun clickDay(date: LocalDate) {
        if (!lockCheck()) openSpanEditor(date, date)
    }

    /** A press on [date]'s empty day space dragged past the drag slop: a range from it, [date] marked (AC 2, 3, SPEC-8). */
    fun startRange(date: LocalDate) {
        if (lockCheck()) return
        if (dayGesturesOpen) mutableState.update { it.copy(range = RangeDrag(date, date)) }
    }

    /** The day under the pointer of the range drag, null outside every day, which marks none (AC 3, 4). */
    fun rangeTo(date: LocalDate?) = mutableState.update { it.copy(range = it.range?.copy(to = date)) }

    /** The range drag let go: the editor over its days, or nothing outside every day; either way no day stays marked (AC 2, 4). */
    fun endRange() {
        if (lockCheck()) return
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
    internal fun spanWritten(result: SpanWriteResult) {
        when (result) {
            is SpanWriteResult.Saved -> {
                selectForDetail(CalendarSelection.Span(SpanEntry(result.span, result.span.first)))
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
        // A create's Check again that finds it changed in intervals.icu settles it too, which the pending list follows (A-D53).
        val settledCreate =
            result is SpanWriteResult.Changed &&
                spans.state.value.editor
                    ?.externalId != null ||
                result is SpanWriteResult.NotWritable &&
                result.reason == AvailabilityService.FOUND_NOT_A_SPAN
        if (result.mayHaveWritten || settledCreate) {
            onSpansChanged()
            afterWrite()
        }
    }

    /** Today in the athlete's timezone, read once and kept, so every load can build the grid. */
    private suspend fun today(): LocalDate =
        state.value.today
            ?: session.today().also { today -> mutableState.update { it.copy(today = it.today ?: today) } }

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
        val events =
            CalendarEventRanges.overlapping(
                (earlier + session.events(from, to)).distinctBy { it.id },
                from,
                to,
            )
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
                                (Triple(athleteId, folderId, w.id) in pastLeftovers || state.value.today?.let { date < it } == true)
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
                ?.let {
                    UnappliedPlan(
                        checkNotNull(folderId),
                        it.dated.map { (w, d) ->
                            w to d
                        },
                        st.appliedPlanId,
                        movedOf(st.appliedPlanId).keys,
                    )
                }
        movedEvents = movedOf(folderId)
        appliedMovedEvents = movedOf(st.appliedPlanId).keys
        // The selected plan's chips measured as its record says, so its week totals agree with its checks (COR-1).
        val walksCounted = folderId?.let(records::get).walksCountedIn
        val priorPlanCutoff =
            st.appliedPlanId
                ?.let(records::get)
                ?.requestedStartDate
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val weeks =
            MonthGrid.build(
                month,
                monthEvents,
                monthActivities,
                folderWorkouts,
                today,
                awaySpans,
                unapplied,
                movedEvents,
                walksCounted,
                appliedFolderId = st.appliedPlanId,
                priorPlanNames = st.folders.associate { it.id to it.name },
                priorPlanCutoff = priorPlanCutoff,
            )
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
        LoadRunner(scope, { session.loadErrorText(it) }, session::log) { loading, error ->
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
        fun activityUrl(id: String): String = intervalsActivityUrl(id)

        /** The intervals.icu page of [entry]'s run, by the activity's id, null for an entry with no run (SPEC AC 110). */
        fun activityUrl(entry: DayEntry): String? = intervalsActivityUrl(entry)

        const val SAVING_MOVE = CalendarLocks.SAVING_MOVE
        const val DELETING = CalendarLocks.DELETING

        /** What Check again says when it still could not tell whether a deletion went through (COR-1). */
        const val STILL_NOT_KNOWN = "Still couldn't tell whether it was deleted; try again once intervals.icu can be read."

        /** What the drawer says when Save found the plan changed since the preview, which it shows checked again (move SPEC AC 89). */
        const val STALE_MOVE = "This plan changed; review the move again"
    }
}
