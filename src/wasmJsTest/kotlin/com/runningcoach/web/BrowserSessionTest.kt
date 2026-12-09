package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Instant

class BrowserSessionTest {
    @Test
    fun usesSelectedAthleteAndRefusesUnknownZoneAndMissingHistory() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T04:30:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val session = BrowserSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    reads.select(RUNNER)
                    val plan = session.verificationTrainingPlan(RUNNER)
                    assertEquals(LocalDate(2026, 12, 6), session.verificationToday(plan))
                    assertNull(session.analysisAthleteToday(plan.copy(timezone = null)))
                    assertFailsWith<IllegalArgumentException> { session.verificationToday(plan.copy(timezone = null)) }
                    assertEquals(RUNNER, session.analysisAthlete().id)
                    assertEquals(RUNNER, session.selectedAthleteId.value)
                    assertFailsWith<PreferencesAccessException> { session.verificationPreferences.preferences.load() }
                    assertEquals(emptyList(), upstream.writes())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun theSessionGraphGivesEveryWriteServiceItsBrowserRecovery() {
        val recoveries = BrowserWriteRecoveries(COACH)

        assertEquals(emptyList(), recoveries.forServices.absent())
        // The pending lists read the very recoveries the services write through.
        assertSame(recoveries.spanCreate, recoveries.forServices.spanCreate)
        assertSame(recoveries.spanChange, recoveries.forServices.spanChange)
        assertSame(recoveries.threshold, recoveries.forServices.threshold)
        // A recovery left out is named, so the check above would catch it.
        assertEquals(listOf("planDetails"), recoveries.forServices.copy(planDetails = null).absent())
    }
}
