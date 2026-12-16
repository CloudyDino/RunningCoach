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
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.web.BrowserSession
import com.runningcoach.web.initializeTimeZones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserDashboardHolderTest {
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
    fun pendingHistoryDoesNotBlockDashboardReads() =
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
                    val independentDashboard = dashboard(client, reads, now, preferences)
                    assertTrue(!independentDashboard.localRecordMissing)
                    assertNotNull(independentDashboard.plan?.planWeek)
                    assertTrue(records.finishScoped(requireNotNull(records.load()).revision, intent))
                    val overlapping =
                        BrowserScopedWriteIntent("overlap", "synthetic", listOf(PreferenceResources.athlete(RUNNER)), "synthetic")
                    assertTrue(records.beginScoped(requireNotNull(records.load()).revision, overlapping))
                    val blocked = dashboard(client, reads, now, preferences)
                    assertTrue(blocked.localRecordMissing)
                    assertTrue(blocked.recent.isNotEmpty())
                    assertEquals(1, requireNotNull(records.load()).scoped.size)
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
                    val dashboard = dashboard(client, reads, now)
                    // The Today card says the plan couldn't be read; the page states no error of its own, as on the desktop.
                    assertTrue(dashboard.planUnavailable)
                    assertNull(dashboard.plan)
                    assertNull(dashboard.error)
                    assertNull(dashboard.ceilingM)
                    assertTrue(dashboard.recent.isNotEmpty())
                    assertTrue(dashboard.wellness.isNotEmpty())
                    assertNotNull(dashboard.fitness)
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
