package com.runningcoach.web

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.AppGeneratorSession
import com.runningcoach.ui.GENERATOR_TIME_ZONE_REQUIRED
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserGeneratorSetupTest {
    @Test
    fun profileZoneEnablesGeneratorAndAnalysisWhenPlanZoneIsMissing() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state
                        .withAthlete(state.athletes.getValue(RUNNER).copy(timezone = "America/Chicago"))
                        .withAppliedPlan(RUNNER, null)
                }
                upstream.script(
                    "GET",
                    "/athlete/$RUNNER/training-plan",
                    times = Int.MAX_VALUE,
                    behavior =
                        UpstreamBehavior {
                            val response = proceed()
                            val plan = IntervalsJson.parseToJsonElement(response.body).jsonObject
                            response.copy(body = JsonObject(plan + ("timezone" to JsonNull)).toString())
                        },
                )
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T04:30:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    assertTrue(setup.state.value.needsHistory)
                    setup.confirm(RUNNER, null)
                    assertTrue(setup.state.value.ready)
                    val plan = session.verificationTrainingPlan(RUNNER)
                    assertEquals("America/Chicago", plan.timezone)
                    assertEquals(LocalDate(2026, 12, 6), AppGeneratorSession(session, { "error" }, {}).generatorToday(plan))
                    assertEquals(LocalDate(2026, 12, 6), AnalysisService(session).analyse(null, null).today)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun missingTimeZoneBlocksGeneratorWithoutWrites() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state.withAthlete(state.athletes.getValue(RUNNER).copy(timezone = null))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    assertFalse(setup.state.value.ready)
                    assertEquals(GENERATOR_TIME_ZONE_REQUIRED, setup.state.value.error)
                    assertFailsWith<IllegalArgumentException> { AnalysisService(session).analyse(null, null) }
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun secondTabAdoptsExistingHistoryWhenNoPlanIsApplied() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { it.withAppliedPlan(RUNNER, null) }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val first = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    val second = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    first.refresh(RUNNER)
                    second.refresh(RUNNER)
                    first.confirm(RUNNER, null)
                    second.confirm(RUNNER, null)
                    assertTrue(first.state.value.ready)
                    assertTrue(second.state.value.ready)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun externalRecordUpgradesWhenSharedDetailsAppear() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    setup.confirm(RUNNER, MethodId.DANIELS)
                    val shared =
                        PlanRecord(
                            PLAN_FOLDER,
                            COACH,
                            RUNNER,
                            "DANIELS",
                            raceDate = "2027-03-01",
                            raceDistanceMeters = 10000.0,
                            requestedStartDate = "2026-12-07",
                            runsPerWeek = 4,
                            basis = ProgressionBasisRecord(currentVolume = 20.0),
                            walksCounted = false,
                        )
                    upstream.edit { state ->
                        val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                        state.withFolder(COACH, folder.copy(description = PlanDetailsBlock.descriptionFor(shared, null)))
                    }
                    setup.refresh(RUNNER)
                    assertTrue(setup.state.value.ready)
                    assertEquals(
                        shared.copy(browserHistoryStartedOn = "2026-12-07"),
                        requireNotNull(store.load(COACH)).preferences.plans["$PLAN_FOLDER"],
                    )
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun failedRefreshCannotReuseAStaleHistoryConfirmation() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    assertTrue(setup.state.value.needsHistory)
                    withStorageUnavailable { setup.refresh(RUNNER) }
                    assertFalse(setup.state.value.ready)
                    assertFalse(setup.state.value.needsHistory)
                    assertTrue(setup.state.value.error != null)
                    setup.confirm(RUNNER, MethodId.DANIELS)
                    assertNull(store.load(COACH))
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun existingPlanNeedsExplicitHistoryAndMethod() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    assertTrue(setup.state.value.needsHistory)
                    assertTrue(setup.state.value.needsMethod)
                    assertFalse(setup.state.value.ready)
                    setup.confirm(RUNNER, null)
                    assertNull(store.load(COACH))
                    setup.confirm(RUNNER, MethodId.DANIELS)
                    assertTrue(setup.state.value.ready)
                    val record = requireNotNull(store.load(COACH)).preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(PlanOrigin.EXTERNAL, record.origin)
                    assertEquals("DANIELS", record.method)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun noPlanHistoryRequiresConfirmationAndRechecksAppliedPlan() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val original = upstream.state.trainingPlans[RUNNER]
                upstream.edit { it.withAppliedPlan(RUNNER, null) }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    assertTrue(setup.state.value.needsHistory)
                    assertNull(store.load(COACH))
                    upstream.edit { it.withAppliedPlan(RUNNER, original) }
                    setup.confirm(RUNNER, null)
                    assertFalse(setup.state.value.ready)
                    assertNull(store.load(COACH))
                    assertTrue(
                        setup.state.value.error
                            .orEmpty()
                            .contains("applied plan changed"),
                    )
                    upstream.edit { it.withAppliedPlan(RUNNER, null) }
                    setup.refresh(RUNNER)
                    setup.confirm(RUNNER, null)
                    assertTrue(setup.state.value.ready)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }
}
