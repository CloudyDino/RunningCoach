package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.methodId
import com.runningcoach.app.prefsIo
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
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
 * workouts supplying zones and volumes. [selection] is the chip or span whose detail is open (AC 30); [dismissed] is set
 * when the user closed the detail, until they choose a chip or span or change the month or plan. [methods] is the
 * training method each folder's stored record names, which the plan picker shows (CA-6).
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
) {
    /** The chip whose detail is open, if the selection is a chip. */
    val selected: DayEntry? get() = (selection as? CalendarSelection.Entry)?.entry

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
    private var awaySpans: List<CalendarSpan> = emptyList()
    private var folderWorkouts: Map<Long, PlanWorkout> = emptyMap()

    init {
        refresh()
        session.onAthleteChange(scope) {
            // The owner's folders and their methods stay; nothing of the previous athlete is shown under the new selection.
            listOf(refreshes, folderLoads, monthLoads).forEach(LoadRunner::cancel)
            statuses.clear()
            mutableState.update { CalendarState(folders = it.folders, methods = it.methods, month = it.month) }
            monthEvents = emptyList()
            monthActivities = emptyList()
            awaySpans = emptyList()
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
            val records =
                try {
                    session.services
                        .prefsIo("read") { it.load() }
                        .plans.values
                } catch (e: PreferencesException) {
                    // The records only label the plan picker; the calendar shows without them.
                    session.services.logger("Calendar plan records unreadable: ${e.message}")
                    emptyList()
                }
            val appliedPlanId = plan.trainingPlanId
            val selected = state.value.selectedFolderId?.takeIf { id -> folders.any { it.id == id } } ?: appliedPlanId
            val today = session.today(plan)
            mutableState.update {
                it.copy(
                    folders = folders,
                    methods = records.mapNotNull { r -> r.methodId?.let { r.folderId to it } }.toMap(),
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
        mutableState.update { it.copy(month = month, dismissed = false) }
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
        mutableState.update { it.copy(selectedFolderId = id, dismissed = false) }
        return folderLoads.launch { loadCalendar(id) }
    }

    /** Opens [selection]'s detail. */
    fun select(selection: CalendarSelection) = mutableState.update { it.copy(selection = selection, dismissed = false) }

    /** Opens [entry]'s detail. */
    fun select(entry: DayEntry) = select(CalendarSelection.Entry(entry))

    /**
     * Closes the detail, the docked default included, until a chip or span is chosen or the month or plan changes; Esc
     * on the overlaid detail calls it too (SPEC AC 112).
     */
    fun clearSelection() = mutableState.update { it.copy(selection = null, dismissed = true) }

    /** Today in the athlete's timezone, read once and kept, so every load can build the grid. */
    private suspend fun today(): LocalDate =
        state.value.today ?: session.today().also { today -> mutableState.update { it.copy(today = it.today ?: today) } }

    /** Reads the events and runs around the month on the grid now, and the athlete's away periods, and builds it. */
    private suspend fun loadMonth() {
        val month = state.value.month ?: return
        val today = today()
        val athleteId = session.selectedAthleteId.value
        val away =
            try {
                session.services.prefsIo("read") { it.load().settings(athleteId).awayPeriods }
            } catch (e: PreferencesException) {
                // The away periods only shade the grid; the calendar shows without them.
                session.services.logger("Calendar away periods unreadable: ${e.message}")
                emptyList()
            }
        val (from, to) = MonthGrid.readSpan(month)
        // The read span's own events, and in a read of their own those that began up to a year before the grid and may
        // still cover it (AC 148).
        val earlier = session.eventsWithLookback(MonthGrid.span(month).first, from.minusDays(1))
        val events = EventSpans.overlapping((earlier + session.events(from, to)).distinctBy { it.id }, from, to)
        val activities = if (from <= today) session.activities(from, minOf(to, today)) else emptyList()
        if (state.value.month != month) return
        monthEvents = events
        monthActivities = activities
        awaySpans = DtoMapping.awaySpans(away)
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
        val weeks = MonthGrid.build(month, monthEvents, monthActivities, folderWorkouts, today, awaySpans)
        mutableState.update { s ->
            val days = weeks.flatMap { it.days }
            val rebuilt =
                when (val sel = s.selection) {
                    is CalendarSelection.Entry ->
                        days.flatMap { it.entries }.firstOrNull { it.sameAs(sel.entry) }?.let(CalendarSelection::Entry)
                    is CalendarSelection.Span ->
                        days.flatMap { it.spans }.firstOrNull { it.span.eventId == sel.entry.span.eventId }?.let(CalendarSelection::Span)
                    null -> null
                }
            s.copy(weeks = weeks, selection = rebuilt ?: s.selection)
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

    companion object {
        /** The intervals.icu page of activity [id], which the drawer opens for a completed run (SPEC AC 110). */
        fun activityUrl(id: String): String = "https://intervals.icu/activities/$id"

        /** The intervals.icu page of [entry]'s run, by the activity's id, null for an entry with no run (SPEC AC 110). */
        fun activityUrl(entry: DayEntry): String? = entry.activity?.let { activityUrl(it.id) }
    }
}
