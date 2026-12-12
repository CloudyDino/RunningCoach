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
    val asOf: LocalDate,
)

/** Builds projected history from completed activities and the athlete's current calendar. */
object ProjectedHistoryBuilder {
    /** A start is future only when its Monday–Sunday week is after the current week. */
    fun isFutureStart(
        today: LocalDate,
        start: LocalDate,
    ): Boolean = mondayOnOrBefore(start) > mondayOnOrBefore(today)

    /**
     * The Monday after the week containing the last day before [start], so that partial pre-start weeks are treated as
     * completed weeks and their unplanned days contribute zero volume.
     */
    fun historyAsOf(start: LocalDate): LocalDate = mondayOnOrBefore(start.minus(1, DateTimeUnit.DAY)).plus(1, DateTimeUnit.WEEK)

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

        val planned =
            events.filter {
                it.category == CalendarEvent.WORKOUT &&
                    it.type in RUN_TYPES &&
                    it.date >= today &&
                    it.date < start
            }
        val completedEvents =
            history
                .filter { it.startDateLocal.date <= today }
                .mapNotNull { it.pairedEventId }
                .toSet()
        val pending = planned.filterNot { it.id in completedEvents }
        val projectedActivities =
            pending.map { event ->
                val (distance, duration) = measured(event, bands?.e?.midSecPerMi)
                RunActivity(
                    id = "calendar:${event.id}",
                    startDateLocal = LocalDateTime(event.date, LocalTime(12, 0)),
                    type = event.type,
                    distanceM = distance,
                    movingTimeSec = duration,
                    elapsedTimeSec = duration,
                    race = false,
                    pairedEventId = event.id,
                    name = event.name,
                )
            }
        val projectionEvents = planned
        val qualityWeeks =
            if (projectionEvents.isEmpty()) {
                0
            } else {
                val monday = mondayOnOrBefore(projectionEvents.minOf { it.date })
                val workouts =
                    projectionEvents.map {
                        PlanWorkout(
                            it.id,
                            PROJECTED_FOLDER_ID,
                            daysBetweenLong(monday, it.date).toInt(),
                            it.name,
                            it.description,
                            it.doc,
                        )
                    }
                val classified =
                    WorkoutClassifier.classifyCalendar(
                        FolderSnapshot(PROJECTED_FOLDER_ID, "Projected calendar", monday),
                        workouts,
                        method,
                        bands,
                        DistanceUnit.MI,
                    )
                classified.workouts
                    .filter { it.kind == WorkoutKind.QUALITY }
                    .map { mondayOnOrBefore(it.date) }
                    .filterNot { monday -> restrictedWeek(spans, monday) }
                    .distinct()
                    .size
            }
        return ProjectedHistory(
            activities = history.filter { it.startDateLocal.date <= today } + projectedActivities,
            plannedRuns = pending.size,
            qualityWeeks = qualityWeeks,
            asOf = if (planned.isEmpty()) today else historyAsOf(start),
        )
    }

    /**
     * A projected VDOT is a conservative app interpretation of Daniels' guidance: only a real anchor, after six
     * distinct planned quality weeks at its current paces, and at most one VDOT point.
     */
    fun projectedAnchor(
        base: AnchorCandidate?,
        qualityWeeks: Int,
        start: LocalDate,
    ): AnchorCandidate? {
        if (base == null || base.source == AnchorSource.EASY_RUNS || base.source == AnchorSource.PROJECTED || qualityWeeks < 6) {
            return null
        }
        val vdot = AnchorSelector.anchorVdot(base) + 1.0
        val time = Vdot.raceTimeSecOrNull(vdot, FIVE_K_M) ?: return null
        return AnchorCandidate(AnchorSource.PROJECTED, start.minus(1, DateTimeUnit.DAY), FIVE_K_M, time, null)
    }

    private fun measured(
        event: CalendarEvent,
        easyPace: Double?,
    ): Pair<Double, Int?> {
        val leaves = event.doc?.leaves().orEmpty()
        var distance = 0.0
        var time = 0.0
        for (leaf in leaves) {
            val pace = leaf.pace?.midSecPerMi ?: easyPace
            val leafDistance =
                if (leaf.isWalk) {
                    0.0
                } else {
                    leaf.distanceM ?: leaf.durationSec?.let { duration -> pace?.let { duration / it * METERS_PER_MILE } } ?: 0.0
                }
            val leafTime =
                leaf.durationSec?.toDouble()
                    ?: leaf.distanceM?.let { metres -> pace?.let { metres / METERS_PER_MILE * it } }
                    ?: 0.0
            distance += leafDistance
            time += leafTime
        }
        val fallbackDistance = (event.distanceM ?: event.distanceTargetM)?.takeIf { it > 0.0 }
        if (distance <= 0.0) distance = fallbackDistance ?: 0.0
        if (time <= 0.0 && distance > 0.0 && easyPace != null) {
            time = distance / METERS_PER_MILE * easyPace
        }
        val seconds = time.takeIf { it > 0.0 && it.isFinite() && it <= Int.MAX_VALUE }?.roundToInt()
        return distance to seconds
    }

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
