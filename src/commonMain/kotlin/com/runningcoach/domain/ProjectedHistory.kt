package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.math.roundToInt

/** History the plan builder assumes is complete by a future plan's start date. */
data class ProjectedHistory(
    val activities: List<RunActivity>,
    val plannedRuns: Int,
    val qualityWeeks: Int,
    val coveredFutureWeeks: Int,
    val asOf: LocalDate,
    /** Pending workouts before the start week, paired with dates for estimated CTL/ATL loads. */
    val plannedWorkouts: List<Pair<LocalDate, PlanWorkout>>,
) {
    val hasFutureCoverage: Boolean get() = coveredFutureWeeks > 0
}

/** Builds projected history from completed activities and the athlete's current calendar. */
object ProjectedHistoryBuilder {
    /** A start is future only when its Monday–Sunday week is after the current week. */
    fun isFutureStart(
        today: LocalDate,
        start: LocalDate,
    ): Boolean = mondayOnOrBefore(start) > mondayOnOrBefore(today)

    /** The Monday on or before [start]; the partial start week does not enter the projected history. */
    fun historyAsOf(start: LocalDate): LocalDate = mondayOnOrBefore(start)

    fun build(
        history: List<RunActivity>,
        events: List<CalendarEvent>,
        today: LocalDate,
        start: LocalDate,
        method: TrainingMethod,
        bands: MethodBands?,
        spans: List<CalendarSpan> = emptyList(),
    ): ProjectedHistory? {
        if (!isFutureStart(today, start)) return null

        val startWeek = mondayOnOrBefore(start)
        val planned =
            events.filter {
                it.category == CalendarEvent.WORKOUT &&
                    it.type in RUN_TYPES &&
                    it.date >= today &&
                    it.date < startWeek
            }
        val completedEvents =
            history
                .filter { it.startDateLocal.date <= today }
                .mapNotNull { it.pairedEventId }
                .toSet()
        val unpairedRunLoggedToday =
            history.any {
                it.startDateLocal.date == today && it.type in RUN_TYPES && it.pairedEventId == null
            }
        val pending =
            planned.filterNot {
                it.id in completedEvents || (unpairedRunLoggedToday && it.date == today)
            }
        val monday = planned.minOfOrNull { it.date }?.let(::mondayOnOrBefore)
        val workouts =
            if (monday == null) {
                emptyList()
            } else {
                planned.map {
                    PlanWorkout(
                        it.id,
                        PROJECTED_FOLDER_ID,
                        daysBetweenLong(monday, it.date).toInt(),
                        it.name,
                        it.description,
                        it.doc?.takeIf { doc -> CalendarWorkouts.isReadable(doc) } ?: fallbackDoc(it) ?: it.doc,
                    )
                }
            }
        val classified =
            if (monday == null) {
                emptyList()
            } else {
                WorkoutClassifier
                    .classifyCalendar(
                        FolderSnapshot(PROJECTED_FOLDER_ID, "Projected calendar", monday),
                        workouts,
                        method,
                        bands,
                        DistanceUnit.MI,
                    ).workouts
            }
        val classifiedById = classified.associateBy { it.workout.id }
        val projectedActivities =
            pending.mapNotNull { event ->
                val workout = classifiedById[event.id] ?: return@mapNotNull null
                val distance =
                    if (method.volumeUnit == VolumeUnit.DISTANCE_M) {
                        workout.volume
                    } else {
                        workout.zoneDistanceM.values.sum()
                    }
                val movingTime =
                    if (method.volumeUnit == VolumeUnit.TIME_SEC) {
                        workout.volume
                    } else {
                        workout.zoneTimeSec.values.sum()
                    }
                RunActivity(
                    id = "calendar:${event.id}",
                    startDateLocal = LocalDateTime(event.date, LocalTime(12, 0)),
                    type = event.type,
                    distanceM = distance,
                    movingTimeSec = movingTime.asSeconds(),
                    elapsedTimeSec = movingTime.asSeconds(),
                    race = workout.kind == WorkoutKind.RACE,
                    pairedEventId = event.id,
                    name = event.name,
                )
            }
        val currentWeek = mondayOnOrBefore(today)
        val completedRunWeeks =
            history
                .filter { it.startDateLocal.date <= today && Analytics.countsForVolume(it) }
                .map { mondayOnOrBefore(it.startDateLocal.date) }
                .toSet()
        val plannedRunWeeks =
            projectedActivities
                .filter(Analytics::countsForVolume)
                .map { mondayOnOrBefore(it.startDateLocal.date) }
                .toSet()
        var coveredFutureWeeks = 0
        var lastCoveredWeek = currentWeek
        var week = currentWeek
        while (week < startWeek) {
            val hasPlannedRun = week in plannedRunWeeks
            if (restrictedWeek(spans, week)) {
                if (week > currentWeek && hasPlannedRun) {
                    coveredFutureWeeks++
                    lastCoveredWeek = week
                }
                week = week.plus(1, DateTimeUnit.WEEK)
                continue
            }
            if (week == currentWeek) {
                if (week !in completedRunWeeks && !hasPlannedRun) break
            } else {
                if (!hasPlannedRun) break
                coveredFutureWeeks++
                lastCoveredWeek = week
            }
            week = week.plus(1, DateTimeUnit.WEEK)
        }
        val asOf =
            if (coveredFutureWeeks > 0) {
                minOf(historyAsOf(start), lastCoveredWeek.plus(1, DateTimeUnit.WEEK))
            } else {
                today
            }
        val qualityWeeks =
            classified
                .filter { it.kind == WorkoutKind.QUALITY }
                .map { mondayOnOrBefore(it.date) }
                .filter { it < asOf }
                .filterNot { restrictedWeek(spans, it) }
                .distinct()
                .size
        return ProjectedHistory(
            activities = history.filter { it.startDateLocal.date <= today } + projectedActivities,
            plannedRuns = pending.size,
            qualityWeeks = qualityWeeks,
            coveredFutureWeeks = coveredFutureWeeks,
            asOf = asOf,
            plannedWorkouts =
                pending.mapNotNull { event ->
                    classifiedById[event.id]?.workout?.let { event.date to it }
                },
        )
    }

    /**
     * A projected VDOT is a conservative app interpretation of Daniels' guidance: only a real anchor, after six
     * distinct planned quality weeks at its current paces, and at most one VDOT point.
     */
    fun projectedAnchor(
        base: AnchorCandidate?,
        qualityWeeks: Int,
    ): AnchorCandidate? {
        if (base == null || base.source == AnchorSource.EASY_RUNS || qualityWeeks < 6) {
            return null
        }
        val vdot = AnchorSelector.anchorVdot(base) + 1.0
        val time = Vdot.raceTimeSecOrNull(vdot, FIVE_K_M) ?: return null
        return AnchorCandidate(base.source, base.date, FIVE_K_M, time, null)
    }

    private fun fallbackDoc(event: CalendarEvent): WorkoutDoc? =
        (event.distanceM ?: event.distanceTargetM)
            ?.takeIf { it > 0.0 }
            ?.let { distance ->
                WorkoutDoc(
                    listOf(
                        LeafStep(
                            label = null,
                            durationSec = null,
                            distanceM = distance,
                            distanceUnit = DistanceUnit.MI,
                            pace = null,
                            intensity = StepIntensity.ACTIVE,
                        ),
                    ),
                )
            }

    private fun Double.asSeconds(): Int? = takeIf { it.isFinite() && it > 0.0 && it <= Int.MAX_VALUE }?.roundToInt()

    private fun restrictedWeek(
        spans: List<CalendarSpan>,
        monday: LocalDate,
    ): Boolean =
        spans.any {
            it.restricts &&
                it.first < monday.plus(1, DateTimeUnit.WEEK) &&
                it.last >= monday
        }

    private const val PROJECTED_FOLDER_ID = -2L
}
