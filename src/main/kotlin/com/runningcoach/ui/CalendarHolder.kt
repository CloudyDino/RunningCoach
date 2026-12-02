package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.todayFor
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventStatus
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * The owner's plan folders and the selected one on the calendar. [appliedPlanId] is the selected athlete's applied
 * plan; [calendar] is Misaligned for a folder that does not start on a Monday (AC 80); [events] are the selected
 * athlete's events over the folder's dated span.
 */
data class CalendarState(
    val loading: Boolean = false,
    val error: String? = null,
    val folders: List<FolderSnapshot> = emptyList(),
    val appliedPlanId: Long? = null,
    val selectedFolderId: Long? = null,
    val calendar: FolderCalendar? = null,
    val events: List<EventStatus> = emptyList(),
)

/** Loads the calendar for the selected athlete, and again, back on the applied plan, whenever another athlete is selected. */
class CalendarHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(CalendarState())
    val state: StateFlow<CalendarState> = mutableState.asStateFlow()
    private var current: Job? = null

    init {
        refresh()
        // The current athlete is loaded above; only a later selection reloads.
        scope.launch {
            session.selectedAthleteId.drop(1).collect {
                mutableState.update { it.copy(selectedFolderId = null) }
                refresh()
            }
        }
    }

    /** Reloads folders and the applied plan; keeps the selected folder while it exists, else selects the applied plan. */
    fun refresh(): Job =
        launchLoad {
            val plan = session.trainingPlan()
            val folders = session.ownerFolders()
            val appliedPlanId = plan.trainingPlanId
            val selected = state.value.selectedFolderId?.takeIf { id -> folders.any { it.id == id } } ?: appliedPlanId
            mutableState.update { it.copy(folders = folders, appliedPlanId = appliedPlanId, selectedFolderId = selected) }
            loadCalendar(selected, todayFor(plan.timezone, session.services.clock))
        }

    /** Shows folder [id] on the calendar. */
    fun selectFolder(id: Long): Job =
        launchLoad {
            mutableState.update { it.copy(selectedFolderId = id) }
            loadCalendar(id, session.today())
        }

    private fun launchLoad(load: suspend () -> Unit): Job {
        current?.cancel()
        return scope
            .launch {
                mutableState.update { it.copy(loading = true, error = null) }
                try {
                    load()
                    mutableState.update { it.copy(loading = false) }
                } catch (e: IntervalsApiException) {
                    mutableState.update { it.copy(loading = false, error = e.message) }
                }
            }.also { current = it }
    }

    /** Dates [folderId]'s workouts and reads the events, and the activities completing them, over the dated span. */
    private suspend fun loadCalendar(
        folderId: Long?,
        today: LocalDate,
    ) {
        val folder = state.value.folders.firstOrNull { it.id == folderId }
        if (folder == null) {
            mutableState.update { it.copy(calendar = null, events = emptyList()) }
            return
        }
        val calendar = CalendarMapper.folderCalendar(folder, session.folderWorkouts(folder.id))
        val dates = (calendar as? FolderCalendar.Aligned)?.dated?.map { it.second }.orEmpty()
        val events =
            if (dates.isEmpty()) {
                emptyList()
            } else {
                val first = dates.min()
                val last = dates.max()
                val activities = if (first <= today) session.activities(first, minOf(last, today)) else emptyList()
                CalendarMapper.eventStatuses(session.events(first, last), activities, today)
            }
        mutableState.update { it.copy(calendar = calendar, events = events) }
    }
}
