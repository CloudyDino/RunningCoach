package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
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
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class ReadOnlyViewsTest {
    @Test
    fun rendersSyntheticDashboardAndCalendarWithoutWriting() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    val views = ReadOnlyViews(reads, { null }, now)
                    val view = views.dashboard(RUNNER)
                    val dashboard = view.state
                    assertEquals("Synthetic Runner", view.athleteName)
                    assertTrue(view.historyMissing)
                    assertEquals(TODAY, dashboard.today)
                    assertEquals(PLAN_FOLDER, dashboard.plan?.planId)
                    assertTrue(dashboard.recent.isNotEmpty())
                    assertTrue(dashboard.wellness.isNotEmpty())
                    assertTrue(dashboard.plan?.thisWeek?.isNotEmpty() == true)
                    val (_, calendar) = views.calendar(RUNNER, null)
                    assertTrue(
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .isNotEmpty(),
                    )
                    assertTrue(calendar.awayUnreadable)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }
}
