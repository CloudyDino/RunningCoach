package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

class BrowserPlanHistoryTest {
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
