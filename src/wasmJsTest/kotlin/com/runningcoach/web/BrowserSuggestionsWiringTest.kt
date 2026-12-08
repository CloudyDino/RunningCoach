package com.runningcoach.web

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.browserAcceptService
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.acceptPreferences
import com.runningcoach.testing.acceptReview
import com.runningcoach.testing.acceptUpstream
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.WebSuggestionsHolder
import com.runningcoach.ui.WebSuggestionsSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserSuggestionsWiringTest {
    @Test
    fun reviewedWorkoutUsesTheJournaledBrowserService() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserCalendarSession(client, reads, store) { Instant.parse("2026-12-07T18:00:00Z") }
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(BrowserAcceptSession(calendar), journal)
                    val recovery = BrowserAcceptRecoveryController(COACH, store, service)
                    val record = BrowserRecordPresence(databaseName, COACH)
                    val threshold = BrowserThreshold(calendar, { reads.athleteIds }, { reads.selectedAthleteId.value }, journal, record)
                    val real = BrowserSuggestionsSession(calendar, AnalysisService(calendar), service, threshold) { "Read failed" }
                    val review = acceptReview(calendar)
                    val session =
                        object : WebSuggestionsSession by real {
                            override suspend fun analyse() = real.analyse().copy(suggestions = listOf(review.suggestion))
                        }
                    val holder = WebSuggestionsHolder(session, scope) { recovery.refresh() }
                    holder.load().join()
                    assertIs<com.runningcoach.app.AnalysisContext>(holder.state.value.context, holder.state.value.error)
                    assertIs<com.runningcoach.app.AcceptContext>(
                        holder.state.value.context
                            ?.accept,
                    )
                    assertTrue(upstream.writes().isEmpty())
                    holder.accept(review.suggestion)
                    val state = withTimeout(10_000) { holder.state.first { !it.writing && (it.result != null || it.error != null) } }
                    assertIs<AcceptResult.Success>(state.result)
                    assertTrue(journal.pending().isEmpty())
                    assertTrue(upstream.writes().isNotEmpty())
                } finally {
                    client.close()
                }
            }
        }
}
