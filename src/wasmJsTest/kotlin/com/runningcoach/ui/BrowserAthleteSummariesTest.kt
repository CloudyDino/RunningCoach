package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.web.initializeTimeZones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The web athlete switcher's week lines and flags, read as the desktop reads them. */
class BrowserAthleteSummariesTest {
    @Test
    fun eachAthletesWeekIsReadAndAWritableSuggestionFlagsThem() =
        runHarnessTest {
            initializeTimeZones()
            val scope = CoroutineScope(coroutineContext + Job())
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    val pending = MutableStateFlow(emptyMap<String, Int>())
                    val summaries =
                        AthleteSummaries(scope, { reads.athleteIds }, reads.athletes, pending, reads::weekProgress, {})
                    val read = withTimeout(10_000) { summaries.summaries.first { it.keys == setOf(COACH, RUNNER) } }
                    // The coach has no plan applied; the runner's week is their plan's.
                    assertEquals(athleteSummary(null, 0), read.getValue(COACH))
                    assertEquals(athleteSummary(reads.weekProgress(RUNNER), 0), read.getValue(RUNNER))
                    assertTrue(read.getValue(RUNNER).subtitle.isNotBlank())
                    assertFalse(othersFlagged(read, COACH))
                    pending.value = mapOf(RUNNER to 1)
                    val flagged = withTimeout(10_000) { summaries.summaries.first { it[RUNNER]?.flagged == true } }
                    assertTrue(othersFlagged(flagged, COACH))
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }
}
