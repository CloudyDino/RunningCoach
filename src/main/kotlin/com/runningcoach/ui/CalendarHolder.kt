package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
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
 * workouts supplying zones and volumes. [selected] is the chip whose detail is open, or [selectedSpan] the span whose
 * dates and note are (AC 30); at most one of them is set.
 */
data class CalendarState(
    val loading: Boolean = false,
    val error: String? = null,
    val folders: List<FolderSnapshot> = emptyList(),
    val appliedPlanId: Long? = null,
    val selectedFolderId: Long? = null,
    val calendar: FolderCalendar? = null,
    val today: LocalDate? = null,
    val month: YearMonth? = null,
    val weeks: List<CalendarWeek> = emptyList(),
    val selected: DayEntry? = null,
    val selectedSpan: SpanEntry? = null,
)

/**
 * Loads the calendar for the selected athlete, and again, back on the applied plan, whenever another athlete is
 * selected, or after any write for the session finishes. Folder and plan reloads, folder choice and month navigation run
 * independently, so none cancels another; every one that builds the grid first makes sure today is known.
 */
class CalendarHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(CalendarState())
    val state: StateFlow<CalendarState> = mutableState.asStateFlow()

    private enum class Kind { REFRESH, FOLDER, MONTH }

    private val statuses = mutableMapOf<Kind, Pair<Boolean, String?>>()
    private val refreshes = runner(Kind.REFRESH)
    private val folderLoads = runner(Kind.FOLDER)
    private val monthLoads = runner(Kind.MONTH)
    private var monthEvents: List<CalendarEvent> = emptyList()
    private var monthActivities: List<RunActivity> = emptyList()
    private var folderWorkouts: Map<Long, PlanWorkout> = emptyMap()

    init {
        refresh()
        session.onAthleteChange(scope) {
            // The owner's folders stay; nothing of the previous athlete is shown under the new selection.
            listOf(refreshes, folderLoads, monthLoads).forEach(LoadRunner::cancel)
            statuses.clear()
            mutableState.update { CalendarState(folders = it.folders, month = it.month) }
            monthEvents = emptyList()
            monthActivities = emptyList()
            folderWorkouts = emptyMap()
            refresh()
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
     * Reloads folders and the applied plan, the selected folder's workouts and the month on the grid; keeps the selected
     * folder while it exists, else selects the applied plan.
     */
    fun refresh(): Job =
        refreshes.launch {
            val plan = session.trainingPlan()
            val folders = session.ownerFolders()
            val appliedPlanId = plan.trainingPlanId
            val selected = state.value.selectedFolderId?.takeIf { id -> folders.any { it.id == id } } ?: appliedPlanId
            val today = session.today(plan)
            mutableState.update {
                it.copy(
                    folders = folders,
                    appliedPlanId = appliedPlanId,
                    selectedFolderId = selected,
                    today = today,
                    month = it.month ?: YearMonth.from(today),
                )
            }
            loadCalendar(selected)
            monthLoads.launch { loadMonth() }.join()
        }

    /** Shows [month] on the grid, reading its events and runs. */
    fun showMonth(month: YearMonth): Job {
        mutableState.update { it.copy(month = month) }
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

    /** Shows folder [id] on the calendar. */
    fun selectFolder(id: Long): Job {
        mutableState.update { it.copy(selectedFolderId = id) }
        return folderLoads.launch { loadCalendar(id) }
    }

    /** Opens [entry]'s detail. */
    fun select(entry: DayEntry) = mutableState.update { it.copy(selected = entry, selectedSpan = null) }

    /** Opens [entry]'s span detail. */
    fun selectSpan(entry: SpanEntry) = mutableState.update { it.copy(selected = null, selectedSpan = entry) }

    /** Closes the detail. */
    fun clearSelection() = mutableState.update { it.copy(selected = null, selectedSpan = null) }

    /** Today in the athlete's timezone, read once and kept, so every load can build the grid. */
    private suspend fun today(): LocalDate =
        state.value.today ?: session.today().also { today -> mutableState.update { it.copy(today = it.today ?: today) } }

    /** Reads the events and runs around the month on the grid now, and builds it. */
    private suspend fun loadMonth() {
        val month = state.value.month ?: return
        val today = today()
        val (from, to) = MonthGrid.readSpan(month)
        // The read span's own events, and in a read of their own those that began up to a year before the grid and may
        // still cover it (AC 148).
        val earlier = session.eventsWithLookback(MonthGrid.span(month).first, from.minusDays(1))
        val events = EventSpans.overlapping((earlier + session.events(from, to)).distinctBy { it.id }, from, to)
        val activities = if (from <= today) session.activities(from, minOf(to, today)) else emptyList()
        if (state.value.month != month) return
        monthEvents = events
        monthActivities = activities
        rebuildGrid()
    }

    /** Reads [folderId]'s workouts for zones and volumes and dates them; dropped when another folder was chosen meanwhile. */
    private suspend fun loadCalendar(folderId: Long?) {
        val folder = state.value.folders.firstOrNull { it.id == folderId }
        val workouts = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        if (state.value.selectedFolderId != folderId) return
        folderWorkouts = workouts.associateBy { it.id }
        mutableState.update { it.copy(calendar = folder?.let { f -> CalendarMapper.folderCalendar(f, workouts) }) }
        rebuildGrid()
    }

    /** Builds the grid from the reads so far and re-points the open detail at its rebuilt chip or span, if still shown. */
    private fun rebuildGrid() {
        val st = state.value
        val month = st.month ?: return
        val today = st.today ?: return
        val weeks = MonthGrid.build(month, monthEvents, monthActivities, folderWorkouts, today)
        mutableState.update { s ->
            val days = weeks.flatMap { it.days }
            val rebuilt = s.selected?.let { sel -> days.flatMap { it.entries }.firstOrNull { it.sameAs(sel) } }
            val rebuiltSpan = s.selectedSpan?.let { sel -> days.flatMap { it.spans }.firstOrNull { it.span.eventId == sel.span.eventId } }
            s.copy(weeks = weeks, selected = rebuilt ?: s.selected, selectedSpan = rebuiltSpan ?: s.selectedSpan)
        }
    }

    private fun runner(kind: Kind) =
        LoadRunner(scope) { loading, error ->
            statuses[kind] = loading to error
            mutableState.update {
                it.copy(
                    loading = statuses.values.any { s -> s.first },
                    error = Kind.entries.firstNotNullOfOrNull { k -> statuses[k]?.second },
                )
            }
        }
}
