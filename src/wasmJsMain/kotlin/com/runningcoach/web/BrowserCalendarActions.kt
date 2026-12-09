package com.runningcoach.web

import com.runningcoach.app.ANALYSIS_EVENTS_AHEAD_DAYS
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.LoosePreviewResult
import com.runningcoach.app.LooseSaveResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.MoveService
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.app.readPlan
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.ui.CHANGE_BUSY
import com.runningcoach.ui.CalendarState
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.DeleteState
import com.runningcoach.ui.EntryState
import com.runningcoach.ui.LooseState
import com.runningcoach.ui.MOVED_AND_VERIFIED
import com.runningcoach.ui.MoveState
import com.runningcoach.ui.STALE_DELETE
import com.runningcoach.ui.WORKOUT_DELETED
import com.runningcoach.ui.WRITE_BUSY
import com.runningcoach.ui.WebCalendarActions
import com.runningcoach.ui.WebCalendarEditStatus
import com.runningcoach.ui.checkFailed
import com.runningcoach.ui.looseSwapSlots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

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
    private var selectedLoose = false
    private var dropDestination: LocalDate? = null

    override fun calendarLoaded(calendar: CalendarState) {
        mutable.update {
            val move = it.move
            val movedLanded =
                move?.landing?.takeIf { changes ->
                    changes.isNotEmpty() &&
                        changes.all { change ->
                            calendar.weeks.flatMap { week -> week.days }.any { day ->
                                day.date == change.to && day.entries.any { entry -> entry.workout?.id == change.workoutId }
                            }
                        }
                }
            val loose = it.loose
            val landed =
                loose?.landing?.takeIf { changes ->
                    changes.isNotEmpty() &&
                        changes.all { change ->
                            calendar.weeks.flatMap { week -> week.days }.any { day ->
                                day.date == change.to && day.entries.any { entry -> entry.event?.id == change.workoutId }
                            }
                        }
                }
            it.copy(
                selectedFolderId = calendar.selectedFolderId,
                appliedPlanId = calendar.appliedPlanId,
                today = calendar.today,
                move = if (movedLanded != null) move?.copy(landing = emptyList()) else move,
                loose = if (landed != null) loose?.copy(landing = emptyList()) else loose,
            )
        }
    }

    override fun select(
        entry: DayEntry?,
        calendar: CalendarState,
    ) {
        if (state.value.lockHint != null || state.value.loose?.saving == true) return
        generation++
        selectionJob?.cancel()
        previewJob?.cancel()
        deleteJob?.cancel()
        selected = entry
        selectedLoose = entry != null && isLoose(entry, calendar)
        dropDestination = null
        externalMethod = null
        mutable.value = calendar.copy(move = null, delete = null, loose = null)
        status.value = WebCalendarEditStatus()
        // A picked non-applied plan has no calendar events: its move edits only the folder workout, and it has no deletions.
        if (entry?.notApplied == true) {
            if (entry.state != EntryState.PLANNED || entry.date < (calendar.today ?: entry.date)) return
            val folderId = calendar.selectedFolderId ?: return
            val athlete = session.selectedAthleteId.value
            val current = generation
            status.value = WebCalendarEditStatus(loading = true)
            selectionJob =
                scope.launch {
                    safely {
                        if (store.load(session.ownerId, setOf(PreferenceResources.plan("$folderId"))) == null) {
                            refuseWithoutRecord(entry, folderId, athlete, current)
                        } else {
                            prepare(entry, folderId, athlete, current)
                        }
                    }
                }
            return
        }
        val event = entry?.event ?: return
        if (selectedLoose) {
            prepareLooseSelection(entry, calendar.appliedPlanId)
            return
        }
        val folderId = calendar.appliedPlanId ?: return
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
        val folderId = state.value.appliedPlanId
        if (folderId == null && !selectedLoose) return null
        val athlete = session.selectedAthleteId.value
        val epoch = session.selectionEpoch
        val current = generation
        if (!status.value.needsHistory || status.value.loading) return null
        status.value = WebCalendarEditStatus(loading = true)
        return scope
            .launch {
                safely {
                    if (folderId == null && selectedLoose) {
                        val created =
                            session.writes.runOrBusy(athlete, false) {
                                val plan = session.verificationTrainingPlan(athlete)
                                if (current != generation ||
                                    session.selectedAthleteId.value != athlete ||
                                    session.selectionEpoch != epoch ||
                                    plan.trainingPlanId != null
                                ) {
                                    false
                                } else {
                                    store.createAfterHistoryVerified(AppPreferences(ownerAthleteId = session.ownerId)) ||
                                        store.load(session.ownerId, setOf(PreferenceResources.athlete(athlete))) != null
                                }
                            }
                        if (!created) {
                            if (current ==
                                generation
                            ) {
                                status.value =
                                    WebCalendarEditStatus(error = "The plan or browser history changed. Refresh and try again.")
                            }
                        } else if (current == generation) {
                            prepareLoose(entry, athlete, current)
                        }
                        return@safely
                    }
                    if (folderId == null) return@safely
                    when (val result = history.start(athlete, folderId, externalMethod)) {
                        BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing -> {
                            if (current == generation && athlete == session.selectedAthleteId.value) {
                                if (selectedLoose) prepareLoose(entry, athlete, current) else prepare(entry, folderId, athlete, current)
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

    private fun isLoose(
        entry: DayEntry,
        calendar: CalendarState,
    ): Boolean {
        val event = entry.event ?: return false
        val today = calendar.today ?: return false
        return entry.state == EntryState.PLANNED &&
            !entry.notApplied &&
            entry.workout == null &&
            entry.date >= today &&
            CalendarWorkouts.isLoose(event, emptySet())
    }

    override fun draggable(
        entry: DayEntry,
        calendar: CalendarState,
    ): Boolean =
        state.value.lockHint == null &&
            state.value.move?.saving != true &&
            state.value.delete?.deleting != true &&
            state.value.loose?.saving != true &&
            !entry.race &&
            (isPlanWorkout(entry, calendar) || isLoose(entry, calendar))

    private fun isPlanWorkout(
        entry: DayEntry,
        calendar: CalendarState,
    ): Boolean {
        val folderId = calendar.selectedFolderId ?: return false
        val today = calendar.today ?: state.value.today ?: return false
        val workout = entry.workout ?: return false
        if (entry.state != EntryState.PLANNED || entry.date < today) return false
        if (entry.notApplied) return folderId != calendar.appliedPlanId
        if (folderId != calendar.appliedPlanId) return false
        val event = entry.event ?: return false
        return (event.planFolderId == null || event.planFolderId == folderId) &&
            (event.planWorkoutId == null || event.planWorkoutId == workout.id)
    }

    override fun drop(
        entry: DayEntry,
        date: LocalDate?,
        calendar: CalendarState,
    ) {
        dropDestination = null
        if (date == null ||
            date == entry.date ||
            selected?.date != entry.date ||
            selected?.workout?.id != entry.workout?.id ||
            selected?.event?.id != entry.event?.id ||
            !draggable(entry, calendar)
        ) {
            return
        }
        if (isPlanWorkout(entry, calendar)) {
            val workoutId = entry.workout?.id ?: return
            val move = state.value.move?.takeIf { it.workoutId == workoutId }
            if (move != null) {
                if (move.status == MoveEntryStatus.Enabled) chooseMoveDate(date)
            } else {
                dropDestination = date
            }
            return
        }
        val loose = state.value.loose?.takeIf { it.eventId == entry.event?.id }
        if (loose != null) {
            if (loose.status == MoveEntryStatus.Enabled) chooseLooseDate(date)
        } else {
            dropDestination = date
        }
    }

    private fun prepareLooseSelection(
        entry: DayEntry,
        folderId: Long?,
    ) {
        val athlete = session.selectedAthleteId.value
        val current = generation
        status.value = WebCalendarEditStatus(loading = true)
        selectionJob =
            scope.launch {
                safely {
                    val resources = setOfNotNull(folderId?.let { PreferenceResources.plan("$it") }, PreferenceResources.athlete(athlete))
                    val prefs = store.load(session.ownerId, resources)?.preferences
                    if (current != generation || session.selectedAthleteId.value != athlete) return@safely
                    if (prefs == null && folderId == null) {
                        status.value = WebCalendarEditStatus(needsHistory = true)
                    } else if (folderId != null && prefs?.plans?.get("$folderId") == null) {
                        status.value =
                            WebCalendarEditStatus(
                                error = "This workout isn't linked to this plan, or was changed outside RunningCoach on the web.",
                            )
                    } else {
                        prepareLoose(entry, athlete, current)
                    }
                }
            }
    }

    private suspend fun prepareLoose(
        entry: DayEntry,
        athlete: String,
        current: Int,
    ) {
        val event = entry.event ?: return
        val plan = session.verificationTrainingPlan(athlete)
        val today = session.analysisAthleteToday(plan)
        if (today == null) {
            if (current == generation) status.value = WebCalendarEditStatus(error = MoveCheck.NO_TIME_ZONE)
            return
        }
        val checked = edits.loose.entryStatus(event.id, entry.date, athlete)
        if (current != generation || athlete != session.selectedAthleteId.value) return
        mutable.update {
            it.copy(
                today = today,
                loose =
                    LooseState(
                        event.id,
                        entry.title,
                        entry.date,
                        today,
                        today.plus(ANALYSIS_EVENTS_AHEAD_DAYS, DateTimeUnit.DAY),
                        checked,
                    ),
            )
        }
        status.value = WebCalendarEditStatus()
        val destination = dropDestination
        dropDestination = null
        if (destination != null && checked == MoveEntryStatus.Enabled) chooseLooseDate(destination)
    }

    /**
     * A picked plan in a browser with no record at all. Desktop reads absent preferences as no plan record and refuses
     * the move ([MoveService.NO_RECORD]); the browser's safety history refuses any read without a record, so the plan
     * is not read through it.
     */
    private fun refuseWithoutRecord(
        entry: DayEntry,
        folderId: Long,
        athlete: String,
        current: Int,
    ) {
        val workout = entry.workout ?: return
        if (current != generation || athlete != session.selectedAthleteId.value) return
        dropDestination = null
        val move = MoveState(folderId, workout.id, entry.date, entry.date, entry.date, MoveEntryStatus.Disabled(MoveService.NO_RECORD))
        mutable.update { it.copy(move = move, delete = null) }
        status.value = WebCalendarEditStatus()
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
        val moveStatus = edits.moves.entryStatus(folderId, workout.id, athlete)
        val delete =
            if (entry.notApplied) {
                null
            } else {
                DeleteState(
                    folderId,
                    workout.id,
                    entry.title,
                    entry.date,
                    edits.deletes.entryStatus(folderId, workout.id, athlete),
                )
            }
        if (current != generation || athlete != session.selectedAthleteId.value) return
        mutable.update { it.copy(today = today, move = move.copy(status = moveStatus), delete = delete) }
        status.value = WebCalendarEditStatus(external = read.record?.external == true)
        val destination = dropDestination
        dropDestination = null
        if (destination != null && moveStatus == MoveEntryStatus.Enabled) chooseMoveDate(destination)
    }

    private fun updateLoose(
        id: Long,
        transform: (LooseState) -> LooseState,
    ) {
        mutable.update { s -> s.copy(loose = s.loose?.let { if (it.eventId == id) transform(it) else it }) }
    }

    override fun openLoosePicker() {
        val loose = state.value.loose ?: return
        if (loose.status == MoveEntryStatus.Enabled && !loose.open && !loose.deleted) {
            updateLoose(loose.eventId) { it.copy(picking = true, notice = null, error = null, outcome = null, verified = false) }
        }
    }

    override fun chooseLooseDate(date: LocalDate): Job? {
        val loose = state.value.loose ?: return null
        if (loose.saving || loose.deleted) return null
        if (date == loose.date) {
            updateLoose(loose.eventId) { it.copy(picking = false) }
            return null
        }
        return checkLoose(loose, date)
    }

    override fun openLooseDelete(): Job? {
        val loose = state.value.loose ?: return null
        if (loose.status != MoveEntryStatus.Enabled || loose.open || loose.deleted) return null
        return checkLoose(loose, null)
    }

    private fun checkLoose(
        loose: LooseState,
        destination: LocalDate?,
    ): Job {
        previewJob?.cancel()
        updateLoose(loose.eventId) {
            it.copy(
                picking = false,
                checking = true,
                preview = null,
                notice = null,
                error = null,
                outcome = null,
                to = destination,
                landing = emptyList(),
                overlaid = true,
            )
        }
        return scope
            .launch {
                safely {
                    val result = edits.loose.preview(loose.eventId, loose.date, destination)
                    updateLoose(loose.eventId) {
                        when (result) {
                            is LoosePreviewResult.Ready -> it.copy(checking = false, preview = result.preview)
                            is LoosePreviewResult.Disabled -> it.copy(checking = false, error = result.reason)
                            is LoosePreviewResult.Failure -> it.copy(checking = false, error = result.message)
                        }
                    }
                }
            }.also { previewJob = it }
    }

    override fun cancelLoose() {
        val loose = state.value.loose ?: return
        if (loose.saving) return
        previewJob?.cancel()
        updateLoose(loose.eventId) { it.copy(picking = false, checking = false, preview = null, notice = null, error = null) }
    }

    override fun saveLoose(): Job? {
        val loose = state.value.loose ?: return null
        val preview = loose.preview ?: return null
        if (!loose.canSave) return null
        updateLoose(loose.eventId) { it.copy(saving = true, notice = null, error = null) }
        return scope.launch {
            try {
                safely {
                    val result = edits.loose.save(preview)
                    updateLoose(loose.eventId) {
                        val done = it.copy(saving = false, preview = null)
                        when (result) {
                            is LooseSaveResult.Success ->
                                if (preview.delete) {
                                    done.copy(outcome = WORKOUT_DELETED, verified = true, deleted = true)
                                } else {
                                    done.copy(
                                        outcome = MOVED_AND_VERIFIED,
                                        verified = true,
                                        date = preview.destination ?: done.date,
                                        landing = looseSwapSlots(preview.changes),
                                    )
                                }
                            is LooseSaveResult.Failure -> done.copy(error = result.message)
                            is LooseSaveResult.Stale ->
                                done.copy(
                                    preview = result.refreshedPreview,
                                    notice = "The calendar changed; review this change again.",
                                )
                            is LooseSaveResult.NotWritable -> done.copy(error = result.reason)
                            LooseSaveResult.Busy -> done.copy(error = CHANGE_BUSY)
                        }
                    }
                }
            } finally {
                updateLoose(loose.eventId) { it.copy(saving = false) }
                revisions.update { it + 1 }
            }
        }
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
                                    landing = preview.check.changes,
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
        val folderId = state.value.selectedFolderId?.takeIf { it == state.value.appliedPlanId } ?: return null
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
            mutable.update {
                it.copy(
                    move = it.move?.copy(checking = false),
                    delete = it.delete?.copy(checking = false),
                    loose = it.loose?.copy(checking = false),
                )
            }
        } catch (e: Exception) {
            println("Calendar edit failed: ${e::class.simpleName}")
            status.value = WebCalendarEditStatus(error = "Could not check or save this change. Check intervals.icu before trying again.")
            mutable.update {
                it.copy(
                    move = it.move?.copy(checking = false),
                    delete = it.delete?.copy(checking = false),
                    loose = it.loose?.copy(checking = false),
                )
            }
        }
    }
}
