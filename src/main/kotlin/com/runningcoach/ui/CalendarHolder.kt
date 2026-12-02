package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventStatus
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.time.YearMonth

/**
 * The owner's plan folders and the selected one on the calendar. [appliedPlanId] is the selected athlete's applied
 * plan; [calendar] is Misaligned for a folder that does not start on a Monday (AC 80); [events] are the selected
 * athlete's events over the folder's dated span. [month] is the month the grid shows, [weeks] its rows, built from
 * the athlete's events and runs over the grid with the selected folder's workouts supplying zones and volumes.
 */
data class CalendarState(
    val loading: Boolean = false,
    val error: String? = null,
    val folders: List<FolderSnapshot> = emptyList(),
    val appliedPlanId: Long? = null,
    val selectedFolderId: Long? = null,
    val calendar: FolderCalendar? = null,
    val events: List<EventStatus> = emptyList(),
    val today: LocalDate? = null,
    val month: YearMonth? = null,
    val weeks: List<CalendarWeek> = emptyList(),
)

/** Loads the calendar for the selected athlete, and again, back on the applied plan, whenever another athlete is selected. */
class CalendarHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(CalendarState())
    val state: StateFlow<CalendarState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }
    private var monthEvents: List<CalendarEvent> = emptyList()
    private var monthActivities: List<RunActivity> = emptyList()
    private var folderWorkouts: Map<Long, PlanWorkout> = emptyMap()

    init {
        refresh()
        session.onAthleteChange(scope) {
            // The owner's folders stay; nothing of the previous athlete is shown under the new selection.
            mutableState.update { CalendarState(folders = it.folders, month = it.month) }
            monthEvents = emptyList()
            monthActivities = emptyList()
            folderWorkouts = emptyMap()
            refresh()
        }
    }

    /** Reloads folders and the applied plan; keeps the selected folder while it exists, else selects the applied plan. */
    fun refresh(): Job =
        loads.launch {
            val plan = session.trainingPlan()
            val folders = session.ownerFolders()
            val appliedPlanId = plan.trainingPlanId
            val selected = state.value.selectedFolderId?.takeIf { id -> folders.any { it.id == id } } ?: appliedPlanId
            val today = session.today(plan)
            val month = state.value.month ?: YearMonth.from(today)
            mutableState.update {
                it.copy(folders = folders, appliedPlanId = appliedPlanId, selectedFolderId = selected, today = today, month = month)
            }
            loadMonth(month, today)
            loadCalendar(selected, today)
        }

    /** Shows [month] on the grid, reading its events and runs. */
    fun showMonth(month: YearMonth): Job =
        loads.launch {
            mutableState.update { it.copy(month = month) }
            loadMonth(month, state.value.today ?: session.today())
        }

    /** Shows the month after or before the current one. */
    fun stepMonth(by: Long): Job = showMonth((state.value.month ?: YearMonth.now(session.services.clock)).plusMonths(by))

    /** Shows the month holding today. */
    fun showToday(): Job = showMonth(YearMonth.from(state.value.today ?: LocalDate.now(session.services.clock)))

    private suspend fun loadMonth(
        month: YearMonth,
        today: LocalDate,
    ) {
        val (first, last) = MonthGrid.span(month)
        monthEvents = session.events(first, last)
        monthActivities = if (first <= today) session.activities(first, minOf(last, today)) else emptyList()
        rebuildGrid()
    }

    private fun rebuildGrid() {
        val st = state.value
        val month = st.month ?: return
        val today = st.today ?: return
        mutableState.update { it.copy(weeks = MonthGrid.build(month, monthEvents, monthActivities, folderWorkouts, today)) }
    }

    /** Shows folder [id] on the calendar. */
    fun selectFolder(id: Long): Job =
        loads.launch {
            mutableState.update { it.copy(selectedFolderId = id) }
            loadCalendar(id, session.today())
        }

    /**
     * Dates [folderId]'s workouts and reads the events over the dated span, and the activities completing them from the
     * span's start through today, since a planned workout may be run after its date.
     */
    private suspend fun loadCalendar(
        folderId: Long?,
        today: LocalDate,
    ) {
        val folder = state.value.folders.firstOrNull { it.id == folderId }
        if (folder == null) {
            folderWorkouts = emptyMap()
            mutableState.update { it.copy(calendar = null, events = emptyList()) }
            rebuildGrid()
            return
        }
        val workouts = session.folderWorkouts(folder.id)
        folderWorkouts = workouts.associateBy { it.id }
        val calendar = CalendarMapper.folderCalendar(folder, workouts)
        val dates = (calendar as? FolderCalendar.Aligned)?.dated?.map { it.second }.orEmpty()
        val events =
            if (dates.isEmpty()) {
                emptyList()
            } else {
                val first = dates.min()
                val last = dates.max()
                val activities = if (first <= today) session.activities(first, today) else emptyList()
                CalendarMapper.eventStatuses(session.events(first, last), activities, today)
            }
        mutableState.update { it.copy(calendar = calendar, events = events) }
        rebuildGrid()
    }
}
