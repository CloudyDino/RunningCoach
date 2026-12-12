package com.runningcoach.ui

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.methodFor
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.plus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GeneratorProjectionTest {
    private val today = LocalDate(2026, 12, 12)
    private val start =
        com.runningcoach.domain
            .mondayOnOrBefore(today)
            .plus(7, DateTimeUnit.WEEK)
    private val baseAnchor =
        AnchorCandidate(AnchorSource.RACE, today, FIVE_K_M, Vdot.raceTimeSec(40.0, FIVE_K_M), "race")
    private val method = methodFor(MethodId.DANIELS)
    private val events =
        (0 until 6).flatMap { week ->
            val monday =
                com.runningcoach.domain
                    .mondayOnOrBefore(today)
                    .plus(1 + week, DateTimeUnit.WEEK)
            listOf(0, 1, 3, 6).mapIndexed { index, day ->
                val distance = 5.0
                val workout =
                    if (index == 0) {
                        WorkoutDoc(
                            listOf(
                                LeafStep(
                                    "T",
                                    600,
                                    distance * METERS_PER_MILE,
                                    DistanceUnit.MI,
                                    method.bands(40.0).t,
                                    StepIntensity.ACTIVE,
                                ),
                            ),
                        )
                    } else {
                        WorkoutDoc(
                            listOf(
                                LeafStep(
                                    "easy",
                                    null,
                                    distance * METERS_PER_MILE,
                                    DistanceUnit.MI,
                                    null,
                                    StepIntensity.ACTIVE,
                                ),
                            ),
                        )
                    }
                CalendarEvent(
                    id = week * 10L + index,
                    category = CalendarEvent.WORKOUT,
                    date = monday.plus(day, DateTimeUnit.DAY),
                    name = if (index == 0) "Tempo" else "Planned run",
                    planFolderId = 12,
                    planWorkoutId = week * 10L + index,
                    type = "Run",
                    doc = workout,
                )
            }
        }
    private val loaded =
        LoadedInputs(
            today = today,
            settings = AthleteSettings(),
            calendarEvents = events,
            eventsThrough = start,
            historyRuns = emptyList(),
            appliedFolderId = 12,
        )

    @Test
    fun futureStartUsesProjectedHistoryAndVDOTInTheBuiltRequest() {
        val form =
            GeneratorDefaults.refresh(
                GeneratorState(
                    today = today,
                    startDate = start,
                    planType = PlanType.MAINTENANCE,
                    selectedAnchor = baseAnchor,
                ),
                loaded,
                emptySet(),
            )
        val (request, errors) = GeneratorRequest.read(form, loaded)

        assertEquals(emptyMap(), errors)
        assertNotNull(request)
        assertEquals(20 * METERS_PER_MILE, form.computedCurrentVolume!!, 0.001)
        assertEquals(5 * METERS_PER_MILE, form.computedRecentLongestRun!!, 0.001)
        assertEquals(4, form.runsPerWeek)
        assertEquals(24, form.projectedFigures?.plannedRuns)
        assertEquals(6, form.projectedFigures?.qualityWeeks)
        assertEquals(AnchorSource.PROJECTED, form.selectedAnchor?.source)
        assertEquals(41.0, AnchorSelector.anchorVdot(form.selectedAnchor!!), 0.02)
        val note = projectedStartingNote(assertNotNull(form.projectedFigures), METERS_PER_MILE, "mi")
        assertTrue(
            note.contains(
                "Assumes you complete 24 planned runs before ${start.format(Dates.dayMonthYear)}. " +
                    "Current volume, longest run and pattern use projected history through the day before the start.",
            ),
        )
        assertTrue(note.contains("Projected longest recent run: 5 mi."))
        assertTrue(note.contains("Suggested projected VDOT 41.0."))
        assertEquals(20 * METERS_PER_MILE, request.basis.currentVolume!!, 0.001)
        assertEquals(5 * METERS_PER_MILE, request.basis.recentLongestRun!!, 0.001)
        assertEquals(AnchorSource.PROJECTED, request.anchor?.source)
    }

    @Test
    fun typedStartingFiguresAndAnchorSelectionOverrideTheProjection() {
        val initial =
            GeneratorDefaults.refresh(
                GeneratorState(
                    today = today,
                    startDate = start,
                    planType = PlanType.MAINTENANCE,
                    selectedAnchor = baseAnchor,
                ),
                loaded,
                emptySet(),
            )
        val edited =
            GeneratorDefaults.refresh(
                initial.copy(
                    currentVolume = VolumeInput.typed("25", METERS_PER_MILE),
                    recentLongestRun = VolumeInput.typed("8", METERS_PER_MILE),
                    selectedAnchor = baseAnchor,
                    anchorEdited = true,
                ),
                loaded,
                emptySet(),
            )
        val (request, errors) = GeneratorRequest.read(edited, loaded)

        assertEquals(emptyMap(), errors)
        assertNotNull(request)
        assertEquals(25 * METERS_PER_MILE, request.basis.currentVolume!!, 0.001)
        assertEquals(8 * METERS_PER_MILE, request.basis.recentLongestRun!!, 0.01)
        assertEquals(baseAnchor, request.anchor)
    }

    @Test
    fun startsThisWeekOrEarlierKeepTheUnprojectedHistoryAndAnchor() {
        val base = com.runningcoach.domain.ProgressionBasis(currentVolume = 10 * METERS_PER_MILE, recentLongestRun = 3 * METERS_PER_MILE)
        val current = loaded.copy(bases = mapOf(VolumeUnit.DISTANCE_M to base))

        val form =
            GeneratorDefaults.refresh(
                GeneratorState(
                    today = today,
                    startDate = today,
                    planType = PlanType.MAINTENANCE,
                    selectedAnchor = baseAnchor,
                ),
                current,
                emptySet(),
            )

        assertEquals(10 * METERS_PER_MILE, form.computedCurrentVolume)
        assertEquals(3 * METERS_PER_MILE, form.computedRecentLongestRun)
        assertEquals(baseAnchor, form.selectedAnchor)
        assertEquals(null, form.projectedFigures)
    }

    @Test
    fun futureStartWithoutScheduledRunsDoesNotInferWeeksOfZeroTraining() {
        val historical = com.runningcoach.domain.ProgressionBasis(currentVolume = 20 * METERS_PER_MILE)
        val noCalendarRuns = loaded.copy(bases = mapOf(VolumeUnit.DISTANCE_M to historical), calendarEvents = emptyList())
        val form =
            GeneratorDefaults.refresh(
                GeneratorState(
                    today = today,
                    startDate = start,
                    planType = PlanType.MAINTENANCE,
                    selectedAnchor = baseAnchor,
                ),
                noCalendarRuns,
                emptySet(),
            )

        assertEquals(20 * METERS_PER_MILE, form.computedCurrentVolume)
        assertEquals(0, form.projectedFigures?.plannedRuns)
        assertEquals(null, form.projectedFigures?.projectedAnchor)
        val note = projectedStartingNote(assertNotNull(form.projectedFigures), METERS_PER_MILE, "mi")
        assertTrue(note.contains("No remaining planned runs are on the calendar"))
        assertTrue(note.contains(start.format(Dates.dayMonthYear)))
        assertFalse(note.contains("Projected longest recent run"))
    }

    @Test
    fun projectedCalendarSpansExcludeRestrictedWeeksFromHistoryAndQualityProgress() {
        val highWeek =
            events.map { event ->
                if (event.id in 51L..53L) {
                    event.copy(
                        distanceM = 10 * METERS_PER_MILE,
                        doc =
                            WorkoutDoc(
                                listOf(
                                    LeafStep(
                                        "easy",
                                        null,
                                        10 * METERS_PER_MILE,
                                        DistanceUnit.MI,
                                        null,
                                        StepIntensity.ACTIVE,
                                    ),
                                ),
                            ),
                    )
                } else {
                    event
                }
            }
        val injuredWeek =
            com.runningcoach.domain
                .mondayOnOrBefore(today)
                .plus(6, DateTimeUnit.WEEK)
        val injured =
            CalendarSpan(
                eventId = 92,
                kind = SpanKind.INJURED,
                first = injuredWeek,
                last = injuredWeek.plus(6, DateTimeUnit.DAY),
                name = "Injured",
                note = null,
                availability = Availability.UNAVAILABLE,
            )
        val inputs = loaded.copy(calendarEvents = highWeek, spans = listOf(injured))
        val form =
            GeneratorDefaults.refresh(
                GeneratorState(
                    today = today,
                    startDate = start,
                    planType = PlanType.MAINTENANCE,
                    selectedAnchor = baseAnchor,
                ),
                inputs,
                emptySet(),
            )

        assertEquals(20 * METERS_PER_MILE, form.projectedFigures?.basis?.currentVolume!!, 0.001)
        assertTrue(form.projectedFigures?.basis?.recentInjury == true)
        assertEquals(5, form.projectedFigures?.qualityWeeks)
        assertEquals(baseAnchor, form.selectedAnchor, "five usable quality weeks do not justify a VDOT rise")
    }

    @Test
    fun projectionIncludesAppliedMovedAndLooseRunsButNotOtherFoldersOrRecordedDeletions() {
        val moved = events.first().copy(planFolderId = null, planWorkoutId = null)
        val unrelated = events[2].copy(planFolderId = 99)
        val loose = events[3].copy(id = 77, planFolderId = null, planWorkoutId = null)
        val record =
            PlanRecord(
                folderId = 12,
                ownerId = "owner",
                athleteId = "athlete",
                method = MethodId.DANIELS.name,
                deletedWorkouts =
                    mapOf(
                        1L to DeletedWorkoutRecord(today.toString(), "athlete", 1, DeletionState.EVENT_REMOVED),
                    ),
            )
        val inputs =
            loaded.copy(
                calendarEvents =
                    events
                        .filterNot { it.id in setOf(moved.id, unrelated.id, loose.id) }
                        .plus(moved)
                        .plus(unrelated)
                        .plus(loose),
                appliedRecord = record,
                appliedMovedEvents = mapOf(moved.id to moved.id),
            )
        val form = GeneratorState(today = today, startDate = start, selectedAnchor = baseAnchor)

        val projection = assertNotNull(GeneratorDefaults.projectedFigures(form, inputs))

        assertEquals(23, projection.plannedRuns)
    }
}
