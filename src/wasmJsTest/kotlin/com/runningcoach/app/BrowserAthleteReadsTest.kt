package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.web.initializeTimeZones
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserAthleteReadsTest {
    @Test
    fun readsSyntheticDataWithoutWriting() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), {
                            Instant.parse("2026-12-07T18:00:00Z")
                        }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val plan = reads.trainingPlan()
                    assertEquals(TODAY, reads.today(plan))
                    assertEquals(PLAN_FOLDER, plan.trainingPlanId)
                    assertTrue(reads.activities(TODAY.minus(28, DateTimeUnit.DAY), TODAY).isNotEmpty())
                    assertTrue(reads.wellness(TODAY.minus(14, DateTimeUnit.DAY), TODAY).isNotEmpty())
                    assertTrue(reads.eventsOverlapping(TODAY, TODAY.plus(30, DateTimeUnit.DAY)).isNotEmpty())
                    assertTrue(reads.ownerFolders().any { it.id == PLAN_FOLDER })
                    assertTrue(reads.folderWorkouts(PLAN_FOLDER).isNotEmpty())
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }
}
