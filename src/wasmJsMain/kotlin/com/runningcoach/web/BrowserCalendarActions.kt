package com.runningcoach.web

import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.MoveService
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.app.readPlan
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.ui.CHANGE_BUSY
import com.runningcoach.ui.CalendarState
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.DeleteState
import com.runningcoach.ui.EntryState
import com.runningcoach.ui.MoveState
import com.runningcoach.ui.STALE_DELETE
import com.runningcoach.ui.WORKOUT_DELETED
import com.runningcoach.ui.WRITE_BUSY
import com.runningcoach.ui.WebCalendarActions
import com.runningcoach.ui.WebCalendarEditStatus
import com.runningcoach.ui.checkFailed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/** Browser calendar edits use the same service previews and durable recovery as desktop's shared controls. */
internal class BrowserCalendarActions(
    private val session: BrowserCalendarSession,
    private val store: BrowserPreferencesStore,
    private val edits: BrowserCalendarEdits,
    private val history: BrowserPlanHistory,
    private val scope: CoroutineScope,
) : WebCalendarActions {
    private val mutable = MutableStateFlow(CalendarState())
    override val state = mutable.asStateFlow()
    private val status = MutableStateFlow(WebCalendarEditStatus())
    override val editStatus = status.asStateFlow()
    private val revisions = MutableStateFlow(0)
    override val changes = revisions.asStateFlow()
    private var selected: DayEntry? = null
    private var selectionJob: Job? = null
    private var previewJob: Job? = null
    private var deleteJob: Job? = null
    private var generation = 0
    private var externalMethod: MethodId? = null

    override fun calendarLoaded(calendar: CalendarState) {
        mutable.update {
            it.copy(selectedFolderId = calendar.selectedFolderId, appliedPlanId = calendar.appliedPlanId, today = calendar.today)
        }
    }

    override fun select(
        entry: DayEntry?,
        calendar: CalendarState,
    ) {
        if (state.value.lockHint != null) return
        generation++
        selectionJob?.cancel()
        previewJob?.cancel()
        deleteJob?.cancel()
        selected = entry
        externalMethod = null
        mutable.value = calendar.copy(move = null, delete = null)
        status.value = WebCalendarEditStatus()
        val folderId = calendar.appliedPlanId ?: return
        val event = entry?.event ?: return
        val workout =
            entry.workout ?: run {
                if (entry.state == EntryState.PLANNED && event.planFolderId == null && event.planWorkoutId == null) {
                    status.value =
                        WebCalendarEditStatus(
                            error = "This workout isn't linked to this plan, or was changed outside RunningCoach on the web.",
                        )
                }
                return
            }
        if (entry.state != EntryState.PLANNED ||
            entry.notApplied ||
            event.planFolderId != null &&
            event.planFolderId != folderId ||
            event.planWorkoutId != null &&
            event.planWorkoutId != workout.id
        ) {
            return
        }
        val athlete = session.selectedAthleteId.value
        val current = generation
        status.value = WebCalendarEditStatus(loading = true)
        selectionJob =
            scope.launch {
                safely {
                    val local = store.load(session.ownerId, setOf(PreferenceResources.plan("$folderId")))
                    if (current != generation || session.selectedAthleteId.value != athlete) return@safely
                    if (local?.preferences?.plans?.get("$folderId") == null) {
                        val next =
                            if (event.planFolderId != folderId || event.planWorkoutId != workout.id) {
                                WebCalendarEditStatus(error = "This workout was changed outside RunningCoach on the web.")
                            } else if (history.available(athlete, folderId)) {
                                WebCalendarEditStatus(needsHistory = true)
                            } else if (history.owned(folderId)) {
                                WebCalendarEditStatus(needsMethod = true, external = true)
                            } else {
                                WebCalendarEditStatus(error = "Plan details are unavailable; this plan cannot yet be edited on the web.")
                            }
                        if (current == generation && session.selectedAthleteId.value == athlete) status.value = next
                    } else {
                        if (local.preferences.plans["$folderId"]?.external == true) {
                            when (val result = history.start(athlete, folderId)) {
                                BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing -> Unit
                                BrowserPlanHistoryResult.Busy -> {
                                    if (current == generation && session.selectedAthleteId.value == athlete) {
                                        status.value = WebCalendarEditStatus(error = WRITE_BUSY)
                                    }
                                    return@safely
                                }
                                is BrowserPlanHistoryResult.Refused -> {
                                    if (current == generation && session.selectedAthleteId.value == athlete) {
                                        status.value = WebCalendarEditStatus(error = result.message)
                                    }
                                    return@safely
                                }
                            }
                        }
                        prepare(entry, folderId, athlete, current)
                    }
                }
            }
    }

    override fun chooseMethod(method: MethodId) {
        if (!status.value.needsMethod || status.value.loading) return
        externalMethod = method
        status.value = WebCalendarEditStatus(needsHistory = true, external = true)
    }

    override fun startHistory(): Job? {
        val entry = selected ?: return null
        val folderId = state.value.appliedPlanId ?: return null
        val athlete = session.selectedAthleteId.value
        val current = generation
        if (!status.value.needsHistory || status.value.loading) return null
        status.value = WebCalendarEditStatus(loading = true)
        return scope
            .launch {
                safely {
                    when (val result = history.start(athlete, folderId, externalMethod)) {
                        BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing -> {
                            if (current == generation && athlete == session.selectedAthleteId.value) {
                                prepare(entry, folderId, athlete, current)
                            }
                        }
                        BrowserPlanHistoryResult.Busy ->
                            if (current == generation) status.value = WebCalendarEditStatus(error = "Another change is in progress.")
                        is BrowserPlanHistoryResult.Refused ->
                            if (current == generation) status.value = WebCalendarEditStatus(error = result.message)
                    }
                }
            }.also { selectionJob = it }
    }

    private suspend fun prepare(
        entry: DayEntry,
        folderId: Long,
        athlete: String,
        current: Int,
    ) {
        val read = session.readPlan(folderId, athlete)
        if (read == null || entry.workout == null || read.plan.workouts.isEmpty()) {
            if (current == generation) status.value = WebCalendarEditStatus(error = MoveService.NOT_FOUND)
            return
        }
        val today = read.today
        if (today == null) {
            if (current == generation) status.value = WebCalendarEditStatus(error = MoveCheck.NO_TIME_ZONE)
            return
        }
        val workout = entry.workout
        val range = MoveCheck.planRange(read.plan, read.record?.goalRaceDate?.let(LocalDate::parse))
        val first = maxOf(today, range.start)
        val move = MoveState(folderId, workout.id, entry.date, first, range.endInclusive)
        val delete = DeleteState(folderId, workout.id, entry.title, entry.date)
        val moveStatus = edits.moves.entryStatus(folderId, workout.id, athlete)
        val deleteStatus = edits.deletes.entryStatus(folderId, workout.id, athlete)
        if (current != generation || athlete != session.selectedAthleteId.value) return
        mutable.update { it.copy(today = today, move = move.copy(status = moveStatus), delete = delete.copy(status = deleteStatus)) }
        status.value = WebCalendarEditStatus(external = read.record?.external == true)
    }

    override fun openMovePicker() {
        mutable.update { s ->
            val move = s.move
            if (move?.status != MoveEntryStatus.Enabled ||
                move.saving ||
                s.delete?.open == true
            ) {
                s
            } else {
                s.copy(move = move.copy(picking = true, error = null, verified = false, report = null))
            }
        }
    }

    override fun chooseMoveDate(date: LocalDate): Job? {
        val move = state.value.move ?: return null
        if (move.saving) return null
        if (date == move.date) {
            previewJob?.cancel()
            mutable.update { it.copy(move = move.copy(picking = false)) }
            return null
        }
        mutable.update {
            it.copy(
                move =
                    move.copy(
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
                    ),
            )
        }
        previewJob?.cancel()
        return scope
            .launch {
                safely {
                    val result = edits.moves.preview(move.folderId, move.workoutId, date)
                    updateMove(move.workoutId) {
                        when (result) {
                            is MovePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                            is MovePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                            is MovePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                        }
                    }
                }
            }.also { previewJob = it }
    }

    override fun cancelMove() {
        val move = state.value.move ?: return
        if (!move.saving) {
            previewJob?.cancel()
            updateMove(move.workoutId) { it.copy(picking = false, checking = false, preview = null, error = null) }
        }
    }

    override fun setDeviationAccepted(accepted: Boolean) {
        val move = state.value.move ?: return
        if (!move.saving) updateMove(move.workoutId) { it.copy(accepted = accepted) }
    }

    override fun setDeviationReason(reason: String) {
        val move = state.value.move ?: return
        if (!move.saving) {
            updateMove(move.workoutId) {
                if (reason.length >
                    PlanDeviations.MAX_REASON_LENGTH
                ) {
                    it.copy(reasonTooLong = true)
                } else {
                    it.copy(reason = reason, reasonTooLong = false)
                }
            }
        }
    }

    override fun saveMove(): Job? {
        val move = state.value.move ?: return null
        val preview = move.preview ?: return null
        if (!move.canSave) return null
        updateMove(move.workoutId) { it.copy(saving = true, notice = null, error = null, overlaid = true) }
        return scope.launch {
            try {
                safely {
                    val result = edits.moves.save(preview, move.accepted, move.reason)
                    updateMove(move.workoutId) {
                        val done = it.copy(saving = false, preview = null, accepted = false, reason = "", reasonTooLong = false)
                        when (result) {
                            is MoveSaveResult.Success ->
                                done.copy(
                                    verified = true,
                                    date =
                                        preview.check.changes
                                            .singleOrNull()
                                            ?.to ?: done.date,
                                )
                            is MoveSaveResult.VerificationFailed -> done.copy(report = result.report)
                            is MoveSaveResult.Failure -> done.copy(error = result.message)
                            is MoveSaveResult.Stale ->
                                done.copy(
                                    preview = result.refreshedPreview,
                                    notice = "This plan changed; review the move again",
                                )
                            is MoveSaveResult.NotWritable -> it.copy(saving = false, error = result.reason)
                            MoveSaveResult.Busy -> it.copy(saving = false, error = WRITE_BUSY)
                        }
                    }
                }
            } finally {
                updateMove(move.workoutId) { it.copy(saving = false) }
                revisions.update { it + 1 }
            }
        }
    }

    override fun openDeleteCheck(): Job? {
        val delete = state.value.delete ?: return null
        if (delete.status != MoveEntryStatus.Enabled || delete.open || state.value.move?.open == true) return null
        updateDelete(delete.workoutId) { it.copy(checking = true, preview = null, notice = null, error = null, outcome = null) }
        deleteJob?.cancel()
        return scope
            .launch {
                safely {
                    val result = edits.deletes.check(delete.folderId, delete.workoutId)
                    updateDelete(delete.workoutId) {
                        when (result) {
                            is DeletePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                            is DeletePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                            is DeletePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                        }
                    }
                }
            }.also { deleteJob = it }
    }

    override fun cancelDelete() {
        val delete = state.value.delete ?: return
        if (!delete.deleting) {
            deleteJob?.cancel()
            updateDelete(delete.workoutId) { it.copy(checking = false, preview = null, notice = null, error = null) }
        }
    }

    override fun confirmDelete(): Job? {
        val delete = state.value.delete ?: return null
        val preview = delete.preview ?: return null
        if (delete.deleting || preview.check.hardBlocks.isNotEmpty()) return null
        updateDelete(delete.workoutId) { it.copy(deleting = true, notice = null, error = null) }
        return scope.launch {
            try {
                safely {
                    val result = edits.deletes.confirm(preview)
                    updateDelete(delete.workoutId) {
                        val done = it.copy(deleting = false, preview = null)
                        when (result) {
                            is DeleteResult.Success -> done.copy(outcome = WORKOUT_DELETED, verified = true)
                            is DeleteResult.VerificationFailed -> done.copy(outcome = checkFailed(result.report))
                            is DeleteResult.FolderFailed -> done.copy(outcome = result.message)
                            is DeleteResult.Failure -> done.copy(error = result.message)
                            is DeleteResult.Stale -> done.copy(preview = result.refreshedPreview, notice = STALE_DELETE)
                            is DeleteResult.NotWritable -> done.copy(error = result.reason)
                            DeleteResult.Busy -> it.copy(deleting = false, error = CHANGE_BUSY)
                        }
                    }
                }
            } finally {
                updateDelete(delete.workoutId) { it.copy(deleting = false) }
                revisions.update { it + 1 }
            }
        }
    }

    override fun retryDelete(workoutId: Long): Job? {
        val folderId = state.value.selectedFolderId ?: return null
        if (state.value.retrying || state.value.lockHint != null) return null
        val athlete = session.selectedAthleteId.value
        mutable.update { it.copy(retrying = true, retryError = null) }
        return scope.launch {
            try {
                safely {
                    val result = edits.deletes.retry(folderId, workoutId, athlete)
                    val error =
                        when (result) {
                            is DeleteResult.Success -> null
                            is DeleteResult.VerificationFailed -> checkFailed(result.report)
                            is DeleteResult.FolderFailed -> result.message
                            is DeleteResult.Failure -> result.message
                            is DeleteResult.NotWritable -> result.reason
                            is DeleteResult.Stale -> STALE_DELETE
                            DeleteResult.Busy -> CHANGE_BUSY
                        }
                    mutable.update { it.copy(retryError = error) }
                }
            } finally {
                mutable.update { it.copy(retrying = false) }
                revisions.update { it + 1 }
            }
        }
    }

    override fun checkDeletes(): Job? {
        if (state.value.retrying || state.value.lockHint != null) return null
        mutable.update { it.copy(retrying = true, retryError = null) }
        return scope.launch {
            try {
                safely {
                    val results = edits.deletes.reconcilePending()
                    val message =
                        results.firstNotNullOfOrNull {
                            when (it) {
                                is com.runningcoach.app.PendingEditResult.Failure -> it.message
                                is com.runningcoach.app.PendingEditResult.Unresolved -> it.message
                                com.runningcoach.app.PendingEditResult.Busy -> "Another change is in progress."
                                else -> null
                            }
                        }
                    mutable.update { it.copy(retryError = message) }
                }
            } finally {
                mutable.update { it.copy(retrying = false) }
                revisions.update { it + 1 }
            }
        }
    }

    private fun updateMove(
        id: Long,
        transform: (MoveState) -> MoveState,
    ) {
        mutable.update { s -> s.copy(move = s.move?.let { if (it.workoutId == id) transform(it) else it }) }
    }

    private fun updateDelete(
        id: Long,
        transform: (DeleteState) -> DeleteState,
    ) {
        mutable.update { s -> s.copy(delete = s.delete?.let { if (it.workoutId == id) transform(it) else it }) }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrowserPendingWriteException) {
            status.value = WebCalendarEditStatus(error = PENDING_CALENDAR_EDIT)
            mutable.update { it.copy(move = it.move?.copy(checking = false), delete = it.delete?.copy(checking = false)) }
        } catch (e: Exception) {
            println("Calendar edit failed: ${e::class.simpleName}")
            status.value = WebCalendarEditStatus(error = "Could not check or save this change. Check intervals.icu before trying again.")
            mutable.update { it.copy(move = it.move?.copy(checking = false), delete = it.delete?.copy(checking = false)) }
        }
    }
}
