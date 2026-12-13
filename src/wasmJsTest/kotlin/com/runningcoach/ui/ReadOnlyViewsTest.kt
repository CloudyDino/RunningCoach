package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.preferenceReadResources
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.AppliedPlan
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.web.BrowserSession
import com.runningcoach.web.initializeTimeZones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ReadOnlyViewsTest {
    @Test
    fun calendarKeepsMatchingLocalDeletionsAndMethodWhenFoldersCannotBeRead() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.script("GET", "/athlete/$COACH/folders", behavior = Faults.forbidden())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val record =
                        PlanRecord(
                            PLAN_FOLDER,
                            COACH,
                            RUNNER,
                            "SINGLES",
                            deletedWorkouts = mapOf(5004L to DeletedWorkoutRecord("2026-12-07", RUNNER, 6004L, DeletionState.COMPLETE)),
                        )
                    val views = ReadOnlyViews(reads, { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to record)) }, now)
                    val (_, calendar) = views.calendar(RUNNER, null)
                    assertEquals(com.runningcoach.domain.MethodId.SINGLES, calendar.methods[PLAN_FOLDER])
                    assertTrue(!calendar.awayUnreadable)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .none { it.workout?.id == 5004L },
                    )
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun calendarLabelsKeptPriorPlanWorkoutsWithoutMakingThemPlanWorkouts() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val requestedStart = TODAY.plus(1, DateTimeUnit.WEEK)
                upstream.edit { state ->
                    val appliedFolder =
                        state.folders
                            .getValue(COACH)
                            .getValue(OTHER_FOLDER)
                            .copy(type = "PLAN", startDateLocal = "${requestedStart}T00:00:00")
                    state
                        .withFolder(COACH, appliedFolder)
                        .withAppliedPlan(RUNNER, AppliedPlan(OTHER_FOLDER, requestedStart.toString()))
                }
                val record =
                    PlanRecord(
                        folderId = OTHER_FOLDER,
                        ownerId = COACH,
                        athleteId = RUNNER,
                        method = "DANIELS",
                        requestedStartDate = requestedStart.toString(),
                    )
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val views =
                        ReadOnlyViews(
                            reads,
                            { _, _ -> AppPreferences(ownerAthleteId = COACH, plans = mapOf("$OTHER_FOLDER" to record)) },
                            now,
                        )
                    val (_, calendar) = views.calendar(RUNNER, null)
                    val kept =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .single { it.event?.id == 6_004L }

                    assertEquals("From Synthetic 10K plan · Easy 8 km", kept.title)
                    assertNull(kept.workout)
                    assertTrue(!kept.notApplied)
                } finally {
                    client.close()
                }
            }
        }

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
                    val view = dashboard(client, reads, now)
                    assertTrue(view.localRecordMissing)
                    val plan = assertNotNull(view.plan)
                    assertNotNull(plan.planWeek)
                    assertTrue(plan.pacesEstimated)
                    assertNotNull(plan.season)
                    assertTrue(plan.plannedWeeks.isNotEmpty())
                    val local = record.copy(pacesEstimated = false)
                    val localView = dashboard(client, reads, now) { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to local)) }
                    assertTrue(!localView.localRecordMissing)
                    assertTrue(localView.plan?.pacesEstimated == true)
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
                    val preferences =
                        DashboardPreferences { athlete, folder ->
                            try {
                                store.load(COACH, preferenceReadResources(athlete, COACH, folder))?.preferences
                            } catch (_: BrowserPendingWriteException) {
                                null
                            }
                        }
                    val views = ReadOnlyViews(reads, { athlete, folder -> preferences.load(athlete, folder) }, now)
                    val independentDashboard = dashboard(client, reads, now, preferences)
                    assertTrue(!independentDashboard.localRecordMissing)
                    assertNotNull(independentDashboard.plan?.planWeek)
                    val (_, independentCalendar) = views.calendar(RUNNER, null)
                    assertTrue(!independentCalendar.awayUnreadable)
                    assertTrue(records.finishScoped(requireNotNull(records.load()).revision, intent))
                    val overlapping =
                        BrowserScopedWriteIntent("overlap", "synthetic", listOf(PreferenceResources.athlete(RUNNER)), "synthetic")
                    assertTrue(records.beginScoped(requireNotNull(records.load()).revision, overlapping))
                    val blocked = dashboard(client, reads, now, preferences)
                    assertTrue(blocked.localRecordMissing)
                    assertTrue(blocked.recent.isNotEmpty())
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
                    val dashboard = dashboard(client, reads, now)
                    assertTrue(dashboard.localRecordMissing)
                    assertEquals(TODAY, dashboard.today)
                    assertEquals(PLAN_FOLDER, dashboard.plan?.planId)
                    assertTrue(dashboard.recent.isNotEmpty())
                    assertTrue(dashboard.wellness.isNotEmpty())
                    assertTrue(dashboard.plan?.thisWeek?.isNotEmpty() == true)
                    // Without the plan's details, its workouts give the planned figures with the desktop's defaults: walks count.
                    val plan = assertNotNull(dashboard.plan)
                    assertNotNull(plan.planWeek, "missing history plan week")
                    assertNotNull(plan.season, "missing history season")
                    assertEquals(PLANNED_WEEKS_AHEAD, plan.plannedWeeks.size, "missing history planned weeks")
                    assertTrue(plan.thisWeek.any { it.plannedDistanceM == 9000.0 }, "missing history entry distances")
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
                            .any { it.plannedDistanceM == 9000.0 },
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
                    val recorded = dashboard(client, reads, now) { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to record)) }
                    assertTrue(!recorded.localRecordMissing, "history is present")
                    assertNotNull(recorded.plan?.planWeek)
                    assertTrue(recorded.plan?.pacesEstimated == true, "history estimated pace")
                    assertTrue(
                        recorded.plan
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
    fun calendarIgnoresPlanDetailsForForeignRecordsAndFolders() =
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
                    val valid =
                        PlanRecord(
                            folderId = PLAN_FOLDER,
                            ownerId = COACH,
                            athleteId = RUNNER,
                            method = "SINGLES",
                            walksCounted = false,
                            pacesEstimated = true,
                            volumeCeilingSeconds = 3600.0,
                            volumeCeilingSecondsConfigured = true,
                        )
                    var local = valid

                    suspend fun assertFallback() {
                        val views = ReadOnlyViews(reads, { _, _ -> AppPreferences(plans = mapOf("$PLAN_FOLDER" to local)) }, now)
                        val (_, calendar) = views.calendar(RUNNER, null)
                        assertNull(calendar.methods[PLAN_FOLDER])
                        val entries =
                            calendar.weeks
                                .flatMap { it.days }
                                .flatMap { it.entries }
                        assertTrue(entries.any { it.plannedDistanceM == 9000.0 })
                    }

                    val foreignRecords =
                        listOf(
                            valid.copy(ownerId = "i900099"),
                            valid.copy(athleteId = "i900099"),
                            valid.copy(folderId = PLAN_FOLDER + 1),
                        )
                    for (foreignRecord in foreignRecords) {
                        local = foreignRecord
                        assertFallback()
                    }

                    local = valid
                    upstream.edit { state ->
                        val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                        state.withFolder(COACH, folder.copy(athleteId = "i900099"))
                    }
                    assertFallback()

                    upstream.edit { state -> state.copy(folders = state.folders + (COACH to emptyMap())) }
                    assertFallback()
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
                    val dashboard = dashboard(client, reads, now)
                    // The Today card says the plan couldn't be read; the page states no error of its own, as on the desktop.
                    assertTrue(dashboard.planUnavailable)
                    assertNull(dashboard.plan)
                    assertNull(dashboard.error)
                    assertNull(dashboard.ceilingM)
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

    /** [RUNNER]'s Dashboard as the shared holder loads it in a browser session on [reads], with [preferences] this device's. */
    private suspend fun WriteHarness.dashboard(
        client: IntervalsClient,
        reads: AthleteReads,
        now: () -> Instant,
        preferences: DashboardPreferences = DashboardPreferences { _, _ -> null },
    ): DashboardState {
        reads.select(RUNNER)
        val scope = CoroutineScope(currentCoroutineContext() + Job())
        try {
            val session = BrowserSession(client, reads, BrowserPreferencesStore(databaseName), now)
            val holder = DashboardHolder(session, scope, preferences, emptyFlow(), { readLoadErrorText(it) }, {})
            holder.refresh().join()
            return holder.state.value
        } finally {
            scope.cancel()
        }
    }
}
