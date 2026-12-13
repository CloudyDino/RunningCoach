package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectedHistoryCommonTest {
    private val today = LocalDate(2026, 1, 5)
    private val start = LocalDate(2026, 2, 2)
    private val method = methodFor(MethodId.DANIELS)

    @Test
    fun futureCalendarRunsBecomeCompletedHistoryForStartingFigures() {
        val events =
            (0 until 4).flatMap { week ->
                listOf(0, 1, 3, 6).map { day ->
                    calendarRun(
                        id = week * 10L + day,
                        date = today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK).plus(day, kotlinx.datetime.DateTimeUnit.DAY),
                        distanceM = 5 * METERS_PER_MILE,
                    )
                }
            }

        val projection = ProjectedHistoryBuilder.build(emptyList(), events, today, start, method, null)

        assertEquals(16, projection?.plannedWorkouts?.size)
        assertEquals(LocalDate(2026, 2, 2), projection?.asOf)
        val basis = Analytics.volumeBasis(projection!!.activities, projection.asOf, VolumeUnit.DISTANCE_M, emptyList(), emptyList())
        assertEquals(20 * METERS_PER_MILE, basis.currentVolume!!, 0.001)
        assertEquals(20 * METERS_PER_MILE, basis.establishedVolume!!, 0.001)
        assertEquals(5 * METERS_PER_MILE, basis.recentLongestRun!!, 0.001)
        assertEquals(4, Analytics.recentRunPattern(projection.activities, projection.asOf, emptyList())?.runsPerWeek)
    }

    @Test
    fun coverageStopsAtTheLastScheduledWeekAndDropsANonMondayStartWeek() {
        val runs =
            (0 until 4).flatMap { week ->
                listOf(0, 1, 3, 6).map { day ->
                    calendarRun(
                        id = week * 10L + day,
                        date = today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK).plus(day, kotlinx.datetime.DateTimeUnit.DAY),
                        distanceM = 5 * METERS_PER_MILE,
                    )
                }
            }
        val partial =
            calendarRun(
                91,
                LocalDate(2026, 2, 3),
                30 * METERS_PER_MILE,
            )
        val futureStart = LocalDate(2026, 2, 4)

        val projection = ProjectedHistoryBuilder.build(emptyList(), runs + partial, today, futureStart, method, null)!!
        val basis = Analytics.volumeBasis(projection.activities, projection.asOf, VolumeUnit.DISTANCE_M, emptyList(), emptyList())

        assertEquals(LocalDate(2026, 2, 2), projection.asOf)
        assertEquals(16, projection.plannedWorkouts.size)
        assertTrue(projection.plannedWorkouts.all { it.first < LocalDate(2026, 2, 2) })
        assertEquals(3, projection.coveredFutureWeeks)
        assertTrue(projection.hasFutureCoverage)
        assertEquals(20 * METERS_PER_MILE, basis.currentVolume!!, 0.001)
        assertEquals(5 * METERS_PER_MILE, basis.recentLongestRun!!, 0.001)
    }

    @Test
    fun aCurrentWeekRunAloneDoesNotProvideFutureCoverage() {
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(calendarRun(1, today.plus(2, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE)),
                today,
                LocalDate(2026, 4, 6),
                method,
                null,
            )!!

        assertEquals(0, projection.coveredFutureWeeks)
        assertFalse(projection.hasFutureCoverage)
        assertEquals(today, projection.asOf)
    }

    @Test
    fun oneContiguousFutureRunWeekIsEnoughCoverage() {
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(
                    calendarRun(1, today.plus(2, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE),
                    calendarRun(2, today.plus(9, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE),
                ),
                today,
                LocalDate(2026, 4, 6),
                method,
                null,
            )!!

        assertEquals(1, projection.coveredFutureWeeks)
        assertTrue(projection.hasFutureCoverage)
        assertEquals(LocalDate(2026, 1, 19), projection.asOf)
    }

    @Test
    fun loneDistantRunAfterAnEmptyWeekDoesNotExtendCoverage() {
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(
                    calendarRun(1, today.plus(2, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE),
                    calendarRun(2, today.plus(23, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE),
                ),
                today,
                LocalDate(2026, 2, 2),
                method,
                null,
            )!!

        assertEquals(0, projection.coveredFutureWeeks)
        assertFalse(projection.hasFutureCoverage)
        assertEquals(today, projection.asOf)
    }

    @Test
    fun coverageContinuesAcrossAnEmptyHolidayWeek() {
        val holiday =
            restrictedSpan(
                70,
                SpanKind.HOLIDAY,
                LocalDate(2026, 1, 12),
                LocalDate(2026, 1, 18),
            )
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(
                    calendarRun(1, LocalDate(2026, 1, 7), 5 * METERS_PER_MILE),
                    calendarRun(2, LocalDate(2026, 1, 21), 5 * METERS_PER_MILE),
                ),
                today,
                start,
                method,
                null,
                listOf(holiday),
            )!!

        assertEquals(1, projection.coveredFutureWeeks)
        assertTrue(projection.hasFutureCoverage)
        assertEquals(LocalDate(2026, 1, 26), projection.asOf)
    }

    @Test
    fun awayCurrentWeekDoesNotPreventTheFollowingPlannedWeekFromStartingCoverage() {
        val away =
            restrictedSpan(
                71,
                SpanKind.AWAY,
                LocalDate(2026, 1, 5),
                LocalDate(2026, 1, 11),
            )
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(calendarRun(1, LocalDate(2026, 1, 14), 5 * METERS_PER_MILE)),
                today,
                start,
                method,
                null,
                listOf(away),
            )!!

        assertEquals(1, projection.coveredFutureWeeks)
        assertTrue(projection.hasFutureCoverage)
        assertEquals(LocalDate(2026, 1, 19), projection.asOf)
    }

    @Test
    fun plannedRunsInARestrictedWeekStillCountAsCoverage() {
        val holiday =
            restrictedSpan(
                72,
                SpanKind.HOLIDAY,
                LocalDate(2026, 1, 12),
                LocalDate(2026, 1, 18),
            )
        val projection =
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(
                    calendarRun(1, LocalDate(2026, 1, 7), 5 * METERS_PER_MILE),
                    calendarRun(2, LocalDate(2026, 1, 14), 5 * METERS_PER_MILE),
                    calendarRun(3, LocalDate(2026, 1, 21), 5 * METERS_PER_MILE),
                ),
                today,
                start,
                method,
                null,
                listOf(holiday),
            )!!

        assertEquals(2, projection.coveredFutureWeeks)
        assertTrue(projection.hasFutureCoverage)
        assertEquals(LocalDate(2026, 1, 26), projection.asOf)
    }

    @Test
    fun durationOnlyWorkoutWithoutAPaceDoesNotAddAZeroDistancePatternDay() {
        val events =
            (0 until 4).flatMap { week ->
                val monday = today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK)
                val regular =
                    listOf(0, 1, 2).map { day ->
                        calendarRun(
                            week * 10L + day,
                            monday.plus(day, kotlinx.datetime.DateTimeUnit.DAY),
                            5 * METERS_PER_MILE,
                        )
                    }
                val durationOnly =
                    if (week == 1) {
                        listOf(
                            calendarRun(
                                19,
                                monday.plus(6, kotlinx.datetime.DateTimeUnit.DAY),
                                0.0,
                                WorkoutDoc(listOf(LeafStep("easy", 600, null, null, null, StepIntensity.ACTIVE))),
                            ),
                        )
                    } else {
                        emptyList()
                    }
                regular + durationOnly
            }
        val projection = ProjectedHistoryBuilder.build(emptyList(), events, today, start, method, null)!!
        val pattern = Analytics.recentRunPattern(projection.activities, projection.asOf, emptyList())

        assertFalse(DayOfWeek.SUNDAY in pattern!!.runDays)
        assertEquals(3, pattern.runsPerWeek)
    }

    @Test
    fun projectedVolumesReuseCalendarClassifierWalkAndPaceRules() {
        val bands = method.bands(40.0)
        val withWalk =
            WorkoutDoc(
                listOf(
                    LeafStep("easy", null, 5 * METERS_PER_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE),
                    LeafStep(StepLabels.WALK_BACK, 60, 0.1 * METERS_PER_MILE, DistanceUnit.MI, bands.rest, StepIntensity.REST),
                ),
            )
        val events =
            (0 until 4).map { week ->
                calendarRun(
                    week.toLong(),
                    today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK).plus(2, kotlinx.datetime.DateTimeUnit.DAY),
                    5 * METERS_PER_MILE,
                    withWalk,
                )
            }

        val projection = ProjectedHistoryBuilder.build(emptyList(), events, today, start, method, bands)!!
        val basis = Analytics.volumeBasis(projection.activities, projection.asOf, VolumeUnit.DISTANCE_M, emptyList(), emptyList())
        val expectedRunVolume =
            WorkoutClassifier
                .classifyCalendar(
                    FolderSnapshot(-3, "Calendar", mondayOnOrBefore(today)),
                    events.mapIndexed { i, event ->
                        PlanWorkout(event.id, -3, i * 7 + 2, event.name, event.description, event.doc)
                    },
                    method,
                    bands,
                    DistanceUnit.MI,
                ).workouts
                .first()
                .volume

        assertEquals(expectedRunVolume, basis.recentLongestRun!!, 0.001)
        assertTrue(expectedRunVolume > 5 * METERS_PER_MILE, "calendar schedule volume counts its walk-back distance")
    }

    @Test
    fun pairedCompletedRunIsNotCountedTwiceAndCalendarDateIsAuthoritative() {
        val event = calendarRun(41, today, 5 * METERS_PER_MILE)
        val completed =
            RunActivity(
                "done",
                LocalDateTime(event.date, LocalTime(8, 0)),
                "Run",
                5 * METERS_PER_MILE,
                1800,
                1800,
                false,
                event.id,
            )
        val moved = calendarRun(42, today.plus(2, kotlinx.datetime.DateTimeUnit.DAY), 5 * METERS_PER_MILE)

        val projection =
            ProjectedHistoryBuilder.build(
                listOf(completed),
                listOf(event, moved),
                today,
                start,
                method,
                null,
            )

        assertEquals(1, projection?.plannedWorkouts?.size)
        assertEquals(2, projection?.activities?.size)
        assertTrue(projection?.activities?.any { it.startDateLocal.date == moved.date } == true)
        assertFalse(ProjectedHistoryBuilder.isFutureStart(today, today.plus(3, kotlinx.datetime.DateTimeUnit.DAY)))
        assertNull(
            ProjectedHistoryBuilder.build(
                emptyList(),
                listOf(event),
                today,
                today.plus(2, kotlinx.datetime.DateTimeUnit.DAY),
                method,
                null,
            ),
        )
    }

    @Test
    fun unpairedRunLoggedTodaySuppressesTheSameDayPlannedEvent() {
        val event = calendarRun(49, today, 5 * METERS_PER_MILE)
        val completed =
            RunActivity(
                "unpaired",
                LocalDateTime(today, LocalTime(8, 0)),
                "Run",
                5 * METERS_PER_MILE,
                1800,
                1800,
                false,
                null,
            )

        val projection = ProjectedHistoryBuilder.build(listOf(completed), listOf(event), today, start, method, null)

        assertTrue(projection?.plannedWorkouts.isNullOrEmpty())
        assertEquals(listOf(completed), projection?.activities)
    }

    @Test
    fun restrictedCalendarWeeksAreExcludedByTheSameHistoryRules() {
        val events =
            (0 until 4).map { week ->
                calendarRun(
                    id = week.toLong(),
                    date = today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK).plus(2, kotlinx.datetime.DateTimeUnit.DAY),
                    distanceM = (10.0 * (week + 1)) * METERS_PER_MILE,
                )
            }
        val restricted = LocalDate(2026, 1, 19)
        val spans =
            listOf(
                CalendarSpan(
                    eventId = 90,
                    kind = SpanKind.INJURED,
                    first = restricted,
                    last = restricted.plus(6, kotlinx.datetime.DateTimeUnit.DAY),
                    name = "Injured",
                    note = null,
                    availability = Availability.UNAVAILABLE,
                ),
            )
        val projection = ProjectedHistoryBuilder.build(emptyList(), events, today, start, method, null)!!
        val basis = Analytics.volumeBasis(projection.activities, projection.asOf, VolumeUnit.DISTANCE_M, emptyList(), spans)

        assertEquals((70.0 / 3) * METERS_PER_MILE, basis.currentVolume!!, 0.001, "10, 20 and 40 mi weeks; the injured week is left out")
        assertTrue(basis.recentInjury, "a future injured span remains in the projected basis")
        assertEquals(3, Analytics.recentRunPattern(projection.activities, projection.asOf, spans)?.runsPerWeek)
    }

    @Test
    fun vdotProjectionNeedsSixQualityWeeksAndARealAnchorAndNeverAddsMoreThanOnePoint() {
        val anchor = AnchorCandidate(AnchorSource.RACE, today, FIVE_K_M, Vdot.raceTimeSec(40.0, FIVE_K_M), "race")
        val easy = anchor.copy(source = AnchorSource.EASY_RUNS, activityId = null)

        assertNull(ProjectedHistoryBuilder.projectedAnchor(null, 12))
        assertNull(ProjectedHistoryBuilder.projectedAnchor(easy, 12))
        assertNull(ProjectedHistoryBuilder.projectedAnchor(anchor, 5))
        val projected = ProjectedHistoryBuilder.projectedAnchor(anchor, 12)

        assertEquals(anchor.source, projected?.source)
        assertEquals(41.0, AnchorSelector.anchorVdot(projected!!), 0.02)
        assertEquals(anchor.date, projected.date)
        assertNull(projected.activityId, "a projection is not the measured activity")
    }

    @Test
    fun sixDistinctPlannedQualityWeeksAreRecognized() {
        val quality = LeafStep("T", null, 3 * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE)
        val events =
            (0 until 6).map { week ->
                calendarRun(
                    id = week.toLong(),
                    date = today.plus(week, kotlinx.datetime.DateTimeUnit.WEEK).plus(2, kotlinx.datetime.DateTimeUnit.DAY),
                    distanceM = 3 * METERS_PER_MILE,
                    doc = WorkoutDoc(listOf(quality)),
                )
            }

        val projection = ProjectedHistoryBuilder.build(emptyList(), events, today, LocalDate(2026, 3, 2), method, null)

        assertEquals(6, projection?.qualityWeeks)
    }

    private fun calendarRun(
        id: Long,
        date: LocalDate,
        distanceM: Double,
        doc: WorkoutDoc = WorkoutDoc(listOf(LeafStep("easy", null, distanceM, DistanceUnit.MI, null, StepIntensity.ACTIVE))),
    ) = CalendarEvent(
        id = id,
        category = CalendarEvent.WORKOUT,
        date = date,
        name = "Planned run",
        planFolderId = 8,
        planWorkoutId = id,
        type = "Run",
        distanceM = distanceM,
        doc = doc,
    )

    private fun restrictedSpan(
        id: Long,
        kind: SpanKind,
        first: LocalDate,
        last: LocalDate,
    ) = CalendarSpan(
        eventId = id,
        kind = kind,
        first = first,
        last = last,
        name = kind.name.lowercase(),
        note = null,
        availability = Availability.UNAVAILABLE,
    )
}
