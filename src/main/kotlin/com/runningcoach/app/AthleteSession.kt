package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinTimeZone
import java.io.Closeable
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.toKotlinInstant

/** Weeks of activity history the dashboard shows, ending today. */
const val DASHBOARD_WEEKS = 12

/** Years of calendar events read from today when looking at an applied plan's future workouts (AC 91, 92). */
const val FUTURE_EVENT_YEARS = 10L

/** Today's date in [timezone] (the athlete's `/training-plan` zone), or in [clock]'s zone when it is absent or invalid (AC 79). */
fun todayFor(
    timezone: String?,
    clock: Clock,
): LocalDate = athleteDateAtOrFallback(timezone, clock.instant().toKotlinInstant(), clock.zone.toKotlinTimeZone()).toJavaLocalDate()

/**
 * One connected intervals.icu account. Athlete-scoped reads go to the [selectedAthleteId] (AC 77); folders and
 * workouts always live under [ownerId], the account the API key belongs to. [athleteIds] is the owner followed by
 * every coached athlete, none repeated (AC 76); coached athletes can be added and removed while connected. The
 * session owns [client] and closes it on [close].
 */
class AthleteSession(
    override val client: IntervalsClient,
    val ownerId: String,
    athleteIds: List<String>,
    val services: AppServices,
    /** The gate every intervals.icu write sequence runs under. */
    override val writes: WriteAccess = WriteCoordinator(),
) : Closeable,
    SelectedAthleteSession,
    ThresholdSession {
    init {
        requireValidIds(athleteIds)
    }

    private val ids = MutableStateFlow(athleteIds)

    /** The owner then the coached athletes, as they change. */
    val athletes: StateFlow<List<String>> = ids.asStateFlow()

    /** The current athlete list. */
    val athleteIds: List<String> get() = ids.value

    private val selected = MutableStateFlow(ownerId)
    override val selectedAthleteId: StateFlow<String> = selected.asStateFlow()

    private val selections = AtomicLong()

    /**
     * Counts the changes of the selected athlete, so a write that captured it sees a switch away and back (A→B→A) that
     * [selectedAthleteId] alone would not.
     */
    override val selectionEpoch: Long get() = selections.get()

    private fun selectId(athleteId: String) {
        if (selected.value == athleteId) return
        selections.incrementAndGet()
        selected.value = athleteId
    }

    /** Replaces the coached athletes; selects the owner when the selected athlete is no longer listed. */
    fun setCoached(coachedIds: List<String>) {
        val next = Companion.athleteIds(ownerId, coachedIds)
        requireValidIds(next)
        ids.value = next
        if (selected.value !in next) selectId(ownerId)
    }

    private fun requireValidIds(list: List<String>) =
        require(list.firstOrNull() == ownerId && list.distinct() == list) {
            "athleteIds must start with the owner and repeat no id: $list"
        }

    /** Held from a folder-name check until that folder's POST, so no two athletes' writes create same-named folders. */
    val ownerFolderNames = Mutex()

    /** Switches every athlete-scoped read to [athleteId], one of [athleteIds]. */
    fun select(athleteId: String) {
        require(athleteId in athleteIds) { "Unknown athlete id: $athleteId" }
        selectId(athleteId)
    }

    /** The plan applied to [athleteId], by default the selected athlete. */
    suspend fun trainingPlan(athleteId: String = selected.value): TrainingPlanDto = client.getTrainingPlan(athleteId)

    /** Today in the selected athlete's `/training-plan` timezone (AC 79). */
    suspend fun today(): LocalDate = today(trainingPlan())

    /** Today in [plan]'s timezone, for a caller that already holds the selected athlete's plan (AC 79). */
    fun today(plan: TrainingPlanDto): LocalDate = todayFor(plan.timezone, services.clock)

    /**
     * Today in [plan]'s timezone, null when it is absent or invalid, never the computer's: what a delete is judged by, so
     * a coach in another zone never takes the athlete's today for tomorrow (REQUEST 13).
     */
    fun athleteToday(plan: TrainingPlanDto): LocalDate? =
        athleteDateAt(plan.timezone, services.clock.instant().toKotlinInstant())?.toJavaLocalDate()

    override suspend fun currentThresholdAnchor(athleteId: String): AnchorCandidate? {
        val today = today(trainingPlan(athleteId))
        val settings = services.preferencesIo("read") { it.load() }.settings(athleteId)
        val window = windowActivities(athleteId, today, settings.hardEffortActivityIds)
        return currentAnchor(window.runs, settings, today.toKotlinLocalDate())
    }

    /**
     * The first day [athleteId]'s plan may be changed on [today], their own today: [today], or tomorrow once they have a
     * run dated today, whose planned workout then stays ([PlanRevision.firstChangeableDay], REQUEST 14).
     */
    suspend fun firstChangeableDay(
        today: LocalDate,
        athleteId: String,
    ): LocalDate =
        PlanRevision.firstChangeableDay(today.toKotlinLocalDate(), activities(today, today, athleteId = athleteId)).toJavaLocalDate()

    /** The selected athlete's profile. */
    suspend fun athlete(): AthleteDto = client.getAthlete(selected.value)

    /**
     * [athleteId]'s activities from [oldest] to [newest], by default the selected athlete's; those in [withIntervalsFor]
     * carry their recorded intervals.
     */
    suspend fun activities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String> = emptySet(),
        athleteId: String = selected.value,
    ): List<RunActivity> {
        val activities = client.getActivities(athleteId, oldest.toKotlinLocalDate(), newest.toKotlinLocalDate())
        val detailIds = activities.map { it.id }.filter { it in withIntervalsFor }
        val details = if (detailIds.isEmpty()) emptyMap() else client.getActivityDetails(athleteId, detailIds).associateBy { it.id }
        return activities.map { DtoMapping.activity(it, details[it.id]) }
    }

    /** [runs] of the selected athlete with the recorded intervals of those in [ids] read in; the rest as they are. */
    suspend fun withIntervals(
        runs: List<RunActivity>,
        ids: Set<String>,
    ): List<RunActivity> {
        val detailIds = runs.map { it.id }.filter { it in ids }
        if (detailIds.isEmpty()) return runs
        val details = client.getActivityDetails(selected.value, detailIds).associateBy { it.id }
        return runs.map { run -> details[run.id]?.let { run.copy(intervals = DtoMapping.intervals(it)) } ?: run }
    }

    /**
     * The selected athlete's activities before [from] in the [Analytics.ESTABLISHED_LOOKBACK_WEEKS] weeks before
     * [today]'s week: what a caller that read from [from] needs added for the progression basis (`Analytics.volumeBasis`).
     */
    suspend fun activitiesBefore(
        from: LocalDate,
        today: LocalDate,
    ): List<RunActivity> =
        activities(mondayOnOrBefore(today).minusWeeks(Analytics.ESTABLISHED_LOOKBACK_WEEKS), from.minusDays(1))
            .filter { it.startDateLocal.date.toJavaLocalDate() < from }

    /** The selected athlete's wellness records from [oldest] to [newest]. */
    suspend fun wellness(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessRecord> =
        client.getWellness(selected.value, oldest.toKotlinLocalDate(), newest.toKotlinLocalDate()).map(DtoMapping::wellness)

    /** [athleteId]'s calendar events from [oldest] to [newest], by default the selected athlete's. */
    suspend fun events(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String = selected.value,
    ): List<CalendarEvent> = client.getEvents(athleteId, oldest.toKotlinLocalDate(), newest.toKotlinLocalDate()).map(DtoMapping::event)

    /**
     * [athleteId]'s events, by default the selected athlete's, starting from [EventSpans.READ_LOOKBACK_DAYS] before
     * [windowStart] through [newest]: read that far back so a span that began up to a year before a window and still
     * covers it is seen (AC 148). Old single-day events come with it; [eventsOverlapping] drops them.
     */
    suspend fun eventsWithLookback(
        windowStart: LocalDate,
        newest: LocalDate,
        athleteId: String = selected.value,
    ): List<CalendarEvent> = events(windowStart.minusDays(EventSpans.READ_LOOKBACK_DAYS), newest, athleteId)

    /**
     * [athleteId]'s events, by default the selected athlete's, whose covered range overlaps [from] through [to], however
     * long before it they began (AC 148), in one read.
     */
    suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String = selected.value,
    ): List<CalendarEvent> =
        CalendarEventRanges.overlapping(eventsWithLookback(from, to, athleteId), from.toKotlinLocalDate(), to.toKotlinLocalDate())

    /** [athleteId]'s calendar events from [today] through [FUTURE_EVENT_YEARS] years on. */
    suspend fun futureEvents(
        today: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = events(today, today.plusYears(FUTURE_EVENT_YEARS), athleteId)

    /** The owner's workout library folders and plans; coached athletes' plans are written there too. */
    suspend fun ownerFolders(): List<FolderSnapshot> = client.getFolders(ownerId).map(DtoMapping::folder)

    /** The workouts of the owner's folder [folderId], in creation order. */
    suspend fun folderWorkouts(folderId: Long): List<PlanWorkout> = client.getWorkouts(ownerId, folderId).map(DtoMapping::workout)

    override fun close() = client.close()

    companion object {
        /** The session's athlete list: [ownerId] then [coachedIds], none repeated (AC 76). */
        fun athleteIds(
            ownerId: String,
            coachedIds: List<String>,
        ): List<String> = (listOf(ownerId) + coachedIds).distinct()
    }
}
