package com.runningcoach.ui

import com.runningcoach.app.AppSession
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.preferencesIo
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * What the shared calendar holder reads, writes and logs through, stated once for every platform: the selected
 * athlete and the one write gate, the plan, folder, event, activity and preference reads the grid is built from, and
 * how a failure is said ([loadErrorText]). Each platform's session adapts its own services and storage to it.
 */
interface CalendarSession : com.runningcoach.app.SelectedAthleteSession {
    /** The account whose library holds the plan folders. */
    val ownerId: String

    /** The owner then the coached athletes. */
    val athleteIds: List<String>

    /** Each athlete's display name, as sign-in knows it. */
    val athleteName: (String) -> String

    /** Whether the credential is OAuth, which words read failures differently. */
    val oauth: Boolean

    /** The plan applied to [athleteId], by default the selected athlete. */
    suspend fun trainingPlan(athleteId: String = selectedAthleteId.value): TrainingPlanDto

    /** Today in the selected athlete's `/training-plan` timezone. */
    suspend fun today(): LocalDate

    /** Today in [plan]'s timezone, or this device's when it is absent or invalid. */
    fun today(plan: TrainingPlanDto): LocalDate

    /** Today on this device, for a caller with no athlete zone to go by. */
    fun deviceToday(): LocalDate

    /** The owner's workout library folders and plans. */
    suspend fun ownerFolders(): List<FolderSnapshot>

    /** The workouts of the owner's folder [folderId], in creation order. */
    suspend fun folderWorkouts(folderId: Long): List<PlanWorkout>

    /** The selected athlete's calendar events from [from] through [to]. */
    suspend fun events(
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent>

    /** The events whose covered range may reach [from] through [to], however long before it they began. */
    suspend fun eventsWithLookback(
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent>

    /** [athleteId]'s events whose covered range overlaps [from] through [to], however long before it they began. */
    suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent>

    /** The selected athlete's activities from [from] through [to]. */
    suspend fun activities(
        from: LocalDate,
        to: LocalDate,
    ): List<RunActivity>

    /** [runs] with the recorded intervals of those among [ids]. */
    suspend fun withIntervals(
        runs: List<RunActivity>,
        ids: Set<String>,
    ): List<RunActivity>

    /**
     * This device's stored preferences for [resources] — the athlete's settings and the named plan folders' records,
     * which the grid and its checks read — throwing [com.runningcoach.app.PreferencesException] when they cannot be
     * read. A platform whose preferences are not partitioned reads them whole regardless.
     */
    suspend fun loadPreferences(resources: Set<String>): AppPreferences

    /** Logs only non-sensitive diagnostic metadata such as an exception class or message it already names. */
    fun log(message: String)

    /** What a load that [e] stopped says, never the request line. */
    fun loadErrorText(e: IntervalsApiException): String
}

/** The calendar's session on any platform: [session]'s reads, preferences and log, each ported to [CalendarSession]. */
class AppCalendarSession(
    private val session: AppSession,
) : CalendarSession {
    override val selectedAthleteId get() = session.selectedAthleteId
    override val selectionEpoch get() = session.selectionEpoch
    override val selectionChanges get() = session.selectionChanges
    override val writes get() = session.writes
    override val client get() = session.client
    override val ownerId get() = session.ownerId
    override val athleteIds get() = session.athleteIds
    override val athleteName get() = session.athleteName
    override val oauth get() = session.client.oauth

    override suspend fun trainingPlan(athleteId: String) = session.trainingPlan(athleteId)

    override suspend fun today() = session.today()

    override fun today(plan: TrainingPlanDto) = session.today(plan)

    override fun deviceToday() = session.deviceToday()

    override suspend fun ownerFolders() = session.ownerFolders()

    override suspend fun folderWorkouts(folderId: Long) = session.folderWorkouts(folderId)

    override suspend fun events(
        from: LocalDate,
        to: LocalDate,
    ) = session.reads.events(from, to)

    override suspend fun eventsWithLookback(
        from: LocalDate,
        to: LocalDate,
    ) = session.reads.eventsWithLookback(from, to)

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ) = session.reads.eventsOverlapping(from, to, athleteId)

    override suspend fun activities(
        from: LocalDate,
        to: LocalDate,
    ) = session.reads.activities(from, to)

    override suspend fun withIntervals(
        runs: List<RunActivity>,
        ids: Set<String>,
    ) = session.reads.withIntervals(runs, ids)

    override suspend fun loadPreferences(resources: Set<String>) =
        session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }

    override fun log(message: String) = session.calendarEditLog(message)

    override fun loadErrorText(e: IntervalsApiException) =
        readLoadErrorText(e, session.client.oauth, session.athleteIds, session.athleteName)
}

/**
 * The calendar's write services as the holder calls them: a plan workout's move, its deletion and the settling of the
 * athlete's unfinished deletions, plus a calendar workout's move, swap or deletion. Each platform builds them once
 * per session in its [com.runningcoach.app.SessionGraph]; the holder never constructs one itself.
 */
interface CalendarServices {
    suspend fun moveStatus(
        folderId: Long,
        workoutId: Long,
    ): com.runningcoach.app.MoveEntryStatus

    suspend fun movePreview(
        folderId: Long,
        workoutId: Long,
        date: LocalDate,
    ): com.runningcoach.app.MovePreviewResult

    suspend fun moveSave(
        preview: com.runningcoach.app.MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
    ): com.runningcoach.app.MoveSaveResult

    suspend fun deleteStatus(
        folderId: Long,
        workoutId: Long,
    ): com.runningcoach.app.MoveEntryStatus

    suspend fun deleteCheck(
        folderId: Long,
        workoutId: Long,
    ): com.runningcoach.app.DeletePreviewResult

    suspend fun deleteConfirm(
        preview: com.runningcoach.app.DeletePreview,
        athleteId: String,
    ): com.runningcoach.app.DeleteResult

    suspend fun deleteRetry(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
    ): com.runningcoach.app.DeleteResult

    /** Settles [athleteId]'s unfinished deletions; true when the settling changed one. */
    suspend fun settleDeletes(athleteId: String): Boolean

    suspend fun looseStatus(
        eventId: Long,
        date: LocalDate,
    ): com.runningcoach.app.MoveEntryStatus

    suspend fun loosePreview(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
    ): com.runningcoach.app.LoosePreviewResult

    suspend fun looseSave(
        preview: com.runningcoach.app.LoosePreview,
        athleteId: String,
    ): com.runningcoach.app.LooseSaveResult
}

/** [graph]'s calendar services, as [CalendarServices]. */
class GraphCalendarServices(
    private val graph: SessionGraph,
) : CalendarServices {
    override suspend fun moveStatus(
        folderId: Long,
        workoutId: Long,
    ) = graph.moves.entryStatus(folderId, workoutId)

    override suspend fun movePreview(
        folderId: Long,
        workoutId: Long,
        date: LocalDate,
    ) = graph.moves.preview(folderId, workoutId, date)

    override suspend fun moveSave(
        preview: com.runningcoach.app.MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
    ) = graph.moves.save(preview, accepted, reason, athleteId)

    override suspend fun deleteStatus(
        folderId: Long,
        workoutId: Long,
    ) = graph.deletes.entryStatus(folderId, workoutId)

    override suspend fun deleteCheck(
        folderId: Long,
        workoutId: Long,
    ) = graph.deletes.check(folderId, workoutId)

    override suspend fun deleteConfirm(
        preview: com.runningcoach.app.DeletePreview,
        athleteId: String,
    ) = graph.deletes.confirm(preview, athleteId)

    override suspend fun deleteRetry(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
    ) = graph.deletes.retry(folderId, workoutId, athleteId)

    override suspend fun settleDeletes(athleteId: String) = graph.deletes.reconcile(athleteId)

    override suspend fun looseStatus(
        eventId: Long,
        date: LocalDate,
    ) = graph.looseEdits.entryStatus(eventId, date)

    override suspend fun loosePreview(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
    ) = graph.looseEdits.preview(eventId, date, destination)

    override suspend fun looseSave(
        preview: com.runningcoach.app.LoosePreview,
        athleteId: String,
    ) = graph.looseEdits.save(preview, athleteId)
}

/** Whether this device can prepare a calendar edit, and what it still needs before one runs. */
internal data class CalendarEditGateStatus(
    val loading: Boolean = false,
    val needsHistory: Boolean = false,
    val needsMethod: Boolean = false,
    val external: Boolean = false,
    val error: String? = null,
    /** Why a workout offers no edit here, shown muted. */
    val notice: String? = null,
)

/** What [CalendarEditGate.prepare] answered about an entry's edit. */
internal sealed interface CalendarEditPreparation {
    /** The edit may run. */
    data object Ready : CalendarEditPreparation

    /** The edit may not run; [message] says why. */
    data class Refused(
        val message: String,
    ) : CalendarEditPreparation
}

/**
 * What stands between choosing a calendar entry and editing it: on the desktop every edit is ready at once; on the web
 * the device's history and the method question are answered first ([startHistory], [chooseMethod]).
 */
internal interface CalendarEditGate {
    val status: StateFlow<CalendarEditGateStatus>

    /** Whether this device's plan history may be missing or partial, so the drawer says what it cannot know (§3.6). */
    val partialHistory: Boolean

    /** Prepares [entry]'s edit under [calendar]; the desktop's gate answers without suspending. */
    suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation

    /** Starts the plan history the device needs, for the selected athlete. */
    fun startHistory(): Job?

    /** Answers the method question [CalendarEditGateStatus.needsMethod] asked. */
    fun chooseMethod(method: MethodId)

    /** Forgets the entry and answer owned by a selection that is no longer shown. */
    fun reset()
}

/** The desktop's gate: every edit is ready at once, with no history or method question. */
internal class AlwaysReadyCalendarEditGate : CalendarEditGate {
    private val mutable = kotlinx.coroutines.flow.MutableStateFlow(CalendarEditGateStatus())
    override val status: StateFlow<CalendarEditGateStatus> = mutable

    override val partialHistory = false

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation = CalendarEditPreparation.Ready

    override fun startHistory(): Job? = null

    override fun chooseMethod(method: MethodId) = Unit

    override fun reset() = Unit
}

/** The desktop's calendar recovery: nothing is ever pending, and a check settles nothing. */
internal class NoCalendarRecovery : CalendarRecovery {
    override val state = kotlinx.coroutines.flow.MutableStateFlow(CalendarRecoveryState())

    override suspend fun refresh() = Unit

    override suspend fun confirmChecked(edit: CalendarPendingEdit) = Unit
}

/** Calls [action] for every athlete selected after now; the current athlete is the caller's to load. */
internal fun CalendarSession.onAthleteChange(
    scope: CoroutineScope,
    action: () -> Unit,
): Job = scope.launch { selectedAthleteId.drop(1).collect { action() } }
