package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.preferenceReadResources
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.web.initializeTimeZones
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ReadOnlyViewsTest {
    @Test
    fun folderDetailsShowPlanFactsWithoutClaimingLocalHistory() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        folderId = PLAN_FOLDER,
                        ownerId = COACH,
                        athleteId = RUNNER,
                        method = "DANIELS",
                        requestedStartDate = "2026-12-07",
                        walksCounted = false,
                        pacesEstimated = true,
                    )
                upstream.edit { state ->
                    val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                    state.withFolder(COACH, folder.copy(description = PlanDetailsBlock.descriptionFor(record, null)))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val view = ReadOnlyViews(reads, { _, _ -> null }, now).dashboard(RUNNER)
                    assertTrue(view.historyMissing)
                    val plan = assertNotNull(view.state.plan)
                    assertNotNull(plan.planWeek)
                    assertTrue(plan.pacesEstimated)
                    assertNotNull(plan.season)
                    assertTrue(plan.plannedWeeks.isEmpty())
                    assertTrue(plan.thisWeek.all { it.plannedDistanceM == null })
                    val local = record.copy(pacesEstimated = false)
                    val localView =
                        ReadOnlyViews(
                            reads,
                            { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to local)) },
                            now,
                        ).dashboard(RUNNER)
                    assertTrue(!localView.historyMissing)
                    assertTrue(localView.state.plan?.pacesEstimated == false)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun pendingHistoryDoesNotBlockReadOnlyViews() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        folderId = PLAN_FOLDER,
                        ownerId = COACH,
                        athleteId = RUNNER,
                        method = "synthetic",
                        requestedStartDate = "2026-12-07",
                    )
                seedPreferences(AppPreferences(ownerAthleteId = COACH, plans = mapOf("$PLAN_FOLDER" to record)))
                val records = BrowserRecordStore(databaseName)
                val intent = BrowserScopedWriteIntent("pending", "synthetic", listOf(PreferenceResources.athlete(COACH)), "synthetic")
                assertTrue(records.beginScoped(requireNotNull(records.load()).revision, intent))
                val store = tab("reader").store
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val views =
                        ReadOnlyViews(
                            reads,
                            { athlete, folder ->
                                try {
                                    store.load(COACH, preferenceReadResources(athlete, COACH, folder))?.preferences
                                } catch (_: BrowserPendingWriteException) {
                                    null
                                }
                            },
                            now,
                        )
                    val independentDashboard = views.dashboard(RUNNER)
                    assertTrue(!independentDashboard.historyMissing)
                    assertNotNull(independentDashboard.state.plan?.planWeek)
                    val (_, independentCalendar) = views.calendar(RUNNER, null)
                    assertTrue(!independentCalendar.awayUnreadable)
                    assertTrue(records.finishScoped(requireNotNull(records.load()).revision, intent))
                    val overlapping =
                        BrowserScopedWriteIntent("overlap", "synthetic", listOf(PreferenceResources.athlete(RUNNER)), "synthetic")
                    assertTrue(records.beginScoped(requireNotNull(records.load()).revision, overlapping))
                    val dashboard = views.dashboard(RUNNER)
                    assertTrue(dashboard.historyMissing)
                    assertTrue(dashboard.state.recent.isNotEmpty())
                    val (_, calendar) = views.calendar(RUNNER, null)
                    assertTrue(calendar.awayUnreadable)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .isNotEmpty(),
                    )
                    assertEquals(1, requireNotNull(records.load()).scoped.size)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun rendersSyntheticDashboardAndCalendarWithoutWriting() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    val workout = state.workoutsOf(COACH, PLAN_FOLDER).first { it.id == 5004L }
                    state.withWorkout(
                        COACH,
                        workout.copy(
                            workoutDoc =
                                WorkoutDocDto(
                                    steps = listOf(StepDto(text = "Easy", distance = 8000.0), StepDto(text = "Walk", distance = 1000.0)),
                                ),
                        ),
                    )
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val views = ReadOnlyViews(reads, { _, _ -> null }, now)
                    val view = views.dashboard(RUNNER)
                    val dashboard = view.state
                    assertEquals("Synthetic Runner", view.athleteName)
                    assertTrue(view.historyMissing)
                    assertEquals(TODAY, dashboard.today)
                    assertEquals(PLAN_FOLDER, dashboard.plan?.planId)
                    assertTrue(dashboard.recent.isNotEmpty())
                    assertTrue(dashboard.wellness.isNotEmpty())
                    assertTrue(dashboard.plan?.thisWeek?.isNotEmpty() == true)
                    val plan = assertNotNull(dashboard.plan)
                    assertNull(plan.planWeek)
                    assertNull(plan.season, "missing history season")
                    assertTrue(plan.weekSplits.isEmpty(), "missing history week splits")
                    assertNull(dashboard.ceilingM, "missing history ceiling")
                    assertTrue(plan.paces.isEmpty(), "missing history paces")
                    assertTrue(plan.plannedWeeks.isEmpty(), "missing history planned weeks")
                    assertTrue(plan.thisWeek.all { it.plannedDistanceM == null }, "missing history entry distances")
                    val (_, calendar) = views.calendar(RUNNER, null)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .isNotEmpty(),
                    )
                    assertTrue(calendar.awayUnreadable)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .all { it.plannedDistanceM == null },
                        "missing history calendar distances",
                    )
                    val record =
                        PlanRecord(
                            folderId = PLAN_FOLDER,
                            ownerId = COACH,
                            athleteId = RUNNER,
                            method = "synthetic",
                            requestedStartDate = "2026-12-07",
                            walksCounted = false,
                            pacesEstimated = true,
                        )
                    val withHistory = ReadOnlyViews(reads, { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to record)) }, now)
                    val recorded = withHistory.dashboard(RUNNER)
                    assertTrue(!recorded.historyMissing, "history is present")
                    assertNotNull(recorded.state.plan?.planWeek)
                    assertTrue(recorded.state.plan?.pacesEstimated == true, "history estimated pace")
                    assertTrue(
                        recorded.state.plan
                            ?.thisWeek
                            ?.any { it.plannedDistanceM == 8000.0 } == true,
                        "history planned distances",
                    )
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun calendarDetailHasTheStructuredStepsDesktopShows() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val doc =
                    WorkoutDocDto(steps = listOf(StepDto(text = "Easy", distance = 8000.0), StepDto(text = "Walk", distance = 1000.0)))
                val looseDoc = WorkoutDocDto(steps = listOf(StepDto(text = "Easy", distance = 5000.0)))
                upstream.edit { state ->
                    val workout = state.workoutsOf(COACH, PLAN_FOLDER).first { it.id == 5004L }
                    state.withWorkout(COACH, workout.copy(workoutDoc = doc)).withEvent(
                        RUNNER,
                        EventDto(
                            7_001L,
                            "WORKOUT",
                            "2026-12-09T00:00:00",
                            name = "Unlinked easy",
                            description = "- 5km Z2 Pace",
                            type = "Run",
                            workoutDoc = looseDoc,
                        ),
                    )
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val (_, calendar) = ReadOnlyViews(reads, { _, _ -> null }, now).calendar(RUNNER, null)
                    val entries = calendar.weeks.flatMap { it.days }.flatMap { it.entries }
                    val planned = entries.single { it.workout?.id == 5004L }
                    assertEquals(listOf("8 km Easy", "1 km Walk"), stepRows(detailDoc(planned), Units.KILOMETRES).map { it.label })
                    val loose = entries.single { it.event?.id == 7_001L }
                    assertNull(loose.workout)
                    assertEquals(listOf("5 km Easy"), stepRows(detailDoc(loose), Units.KILOMETRES).map { it.label })
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun folderFailureKeepsOtherReadsVisible() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.script("GET", "/athlete/$COACH/workouts", times = 2, behavior = Faults.forbidden())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val views = ReadOnlyViews(reads, { _, _ -> null }, now)
                    val dashboard = views.dashboard(RUNNER).state
                    assertTrue(dashboard.planUnavailable)
                    assertNull(dashboard.plan)
                    assertNotNull(dashboard.error)
                    assertTrue(dashboard.recent.isNotEmpty())
                    assertTrue(dashboard.wellness.isNotEmpty())
                    assertNotNull(dashboard.fitness)
                    val (_, calendar) = views.calendar(RUNNER, null)
                    assertNotNull(calendar.error)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .isNotEmpty(),
                    )
                } finally {
                    client.close()
                }
            }
        }
}
