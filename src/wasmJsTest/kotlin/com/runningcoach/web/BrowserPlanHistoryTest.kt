package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

class BrowserPlanHistoryTest {
    @Test
    fun planWriteSessionUsesTheAthletesCompletedRuns() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state.withActivities(
                        RUNNER,
                        ActivityDto(
                            id = "today-run",
                            startDateLocal = "2026-12-07T07:00:00",
                            type = "Run",
                            distance = 5000.0,
                            movingTime = 1800,
                        ),
                    )
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName))
                    assertEquals(LocalDate(2026, 12, 8), session.planFirstChangeableDay(LocalDate(2026, 12, 7), RUNNER))
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun externalHistoryUpgradesWhenSharedDetailsAppear() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val history = BrowserPlanHistory(BrowserCalendarSession(client, reads, store, now), store)
                    assertEquals(BrowserPlanHistoryResult.Started, history.start(RUNNER, PLAN_FOLDER, MethodId.DANIELS))
                    val snapshot = requireNotNull(store.load(COACH))
                    val external = snapshot.preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(PlanOrigin.EXTERNAL, external.origin)
                    val changed = external.copy(movedWorkouts = mapOf(12L to "2026-12-09"))
                    assertEquals(true, store.replace(snapshot, snapshot.preferences.copy(plans = mapOf("$PLAN_FOLDER" to changed))))
                    var attempts = 0
                    val viewPreferences =
                        BrowserViewPreferences(store, COACH) { athlete, folder ->
                            attempts++
                            if (attempts == 1) error("synthetic read failure")
                            history.start(athlete, folder)
                        }
                    val retained = requireNotNull(viewPreferences.load(RUNNER, PLAN_FOLDER))
                    assertEquals(changed, retained.plans["$PLAN_FOLDER"])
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

                    val upgraded = requireNotNull(viewPreferences.load(RUNNER, PLAN_FOLDER)).plans.getValue("$PLAN_FOLDER")
                    assertEquals(shared.copy(movedWorkouts = changed.movedWorkouts, browserHistoryStartedOn = "2026-12-07"), upgraded)
                    assertEquals(2, attempts)
                    assertEquals(emptyList(), upstream.writes())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun createsPartialHistoryOnlyForCompleteIdentityMatchedDetails() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val history = BrowserPlanHistory(BrowserCalendarSession(client, reads, store, now), store)
                    assertIs<BrowserPlanHistoryResult.Refused>(history.start(RUNNER, PLAN_FOLDER))
                    assertNull(store.load(COACH))
                    val record =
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

                    suspend fun describe(plan: PlanRecord) {
                        upstream.edit { state ->
                            val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                            state.withFolder(COACH, folder.copy(description = PlanDetailsBlock.descriptionFor(plan, null)))
                        }
                    }
                    describe(record.copy(basis = null))
                    assertIs<BrowserPlanHistoryResult.Refused>(history.start(RUNNER, PLAN_FOLDER))
                    assertNull(store.load(COACH))
                    describe(record)
                    upstream.edit { state ->
                        val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                        state.withFolder(COACH, folder.copy(athleteId = "foreign-owner"))
                    }
                    assertIs<BrowserPlanHistoryResult.Refused>(history.start(RUNNER, PLAN_FOLDER))
                    assertNull(store.load(COACH))
                    upstream.edit { state ->
                        val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                        state.withFolder(COACH, folder.copy(athleteId = COACH))
                    }
                    assertEquals(BrowserPlanHistoryResult.Started, history.start(RUNNER, PLAN_FOLDER))
                    val stored = requireNotNull(store.load(COACH)).preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(record.copy(browserHistoryStartedOn = "2026-12-07"), stored)
                    assertEquals(BrowserPlanHistoryResult.Existing, history.start(RUNNER, PLAN_FOLDER))
                    assertEquals(emptyList(), upstream.writes())
                } finally {
                    client.close()
                }
            }
        }
}
