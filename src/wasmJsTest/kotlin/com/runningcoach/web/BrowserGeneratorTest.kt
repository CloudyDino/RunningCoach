package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.CreateResult
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.SharedGeneratorHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class BrowserGeneratorTest {
    @Test
    fun createsPreviewedPlanAfterHistoryConfirmation() =
        runHarnessTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    setup.confirm(RUNNER, MethodId.DANIELS)
                    assertTrue(setup.state.value.ready, "Browser history not ready: ${setup.state.value}")
                    val holder =
                        SharedGeneratorHolder(
                            BrowserGeneratorSession(session, reads, { "Load failed" }, {}),
                            browserPlanWriting(session, databaseName).writer,
                            scope,
                            Dispatchers.Default,
                        )
                    holder.load().join()
                    holder.setName("Browser test plan")
                    holder.setRaceDate(LocalDate(2027, 3, 6))
                    holder.setCeilingIn("100000", 1.0).join()
                    withTimeout(10.seconds) { holder.state.first { it.preview != null } }
                    assertTrue(upstream.writes().isEmpty(), "Preview unexpectedly wrote")
                    holder.createOnly().join()
                    assertIs<CreateResult.Success>(holder.state.value.result)
                    assertTrue(upstream.writes().isNotEmpty(), "Create-only sent no writes")
                    assertTrue(browserPlanWriting(session, databaseName).pending(RUNNER).isEmpty(), "Create-only left a pending write")
                    val previousWrites = upstream.writes().size
                    holder.setName("Browser replacement plan")
                    withTimeout(10.seconds) { holder.state.first { it.preview?.spec?.name == "Browser replacement plan" } }
                    holder.createAndApply().join()
                    assertNotNull(holder.state.value.replacePrompt)
                    assertTrue(upstream.writes().size == previousWrites, "Replacement wrote before confirmation")
                    holder.confirmReplace().join()
                    assertIs<CreateResult.Success>(holder.state.value.result)
                    assertTrue(upstream.writes().size > previousWrites, "Replacement sent no writes")
                    assertTrue(browserPlanWriting(session, databaseName).pending(RUNNER).isEmpty(), "Replacement left a pending write")
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }
}
