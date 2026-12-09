package com.runningcoach.ui

import com.runningcoach.app.AnalysisContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SuggestionsSummaryTest {
    private fun context() = AnalysisContext(emptyList(), 1, true, emptyList(), null, true, null, today = LocalDate(2026, 12, 7))

    @Test
    fun aSupersededLoadIsCancelledAndOnlyTheCurrentAthleteIsShown() =
        runTest {
            val started = mutableListOf<String>()
            val cancelled = mutableListOf<String>()
            val results = mapOf("a" to CompletableDeferred<AnalysisContext>(), "b" to CompletableDeferred())
            val summary =
                SuggestionsSummary(backgroundScope, { athlete ->
                    started += athlete
                    try {
                        results.getValue(athlete).await()
                    } catch (e: CancellationException) {
                        cancelled += athlete
                        throw e
                    }
                }, { it.message.orEmpty() })

            val first = summary.load("a")
            runCurrent()
            val second = summary.load("b")
            runCurrent()

            assertTrue(first.isCancelled)
            assertEquals(listOf("a"), cancelled)
            assertEquals(listOf("a", "b"), started)
            val shown = context()
            results.getValue("b").complete(shown)
            runCurrent()
            assertFalse(second.isCancelled)
            assertEquals("b", summary.state.value.athleteId)
            assertEquals(shown, summary.state.value.suggestions.context)
        }

    @Test
    fun thePagesAnalysisReplacesTheLoadStillRunning() =
        runTest {
            val pending = CompletableDeferred<AnalysisContext>()
            val summary = SuggestionsSummary(backgroundScope, { pending.await() }, { it.message.orEmpty() })
            val load = summary.load("a")
            runCurrent()

            val fromPage = context()
            summary.show("a", fromPage)
            runCurrent()
            pending.complete(context().copy(folderId = 2))
            runCurrent()

            assertTrue(load.isCancelled)
            assertEquals(fromPage, summary.state.value.suggestions.context)
            assertFalse(summary.state.value.suggestions.loading)
        }

    @Test
    fun followingThePageKeepsTheLastAnalysisWhileTheNextRunsThenShowsItsOutcome() =
        runTest {
            val pending = CompletableDeferred<AnalysisContext>()
            val summary = SuggestionsSummary(backgroundScope, { pending.await() }, { it.message.orEmpty() })
            val first = context()
            summary.show("a", first)

            val load = summary.load("a")
            runCurrent()
            summary.follow("a", SuggestionsState(loading = true))
            assertTrue(load.isCancelled)
            assertTrue(summary.state.value.suggestions.loading)
            assertEquals(first, summary.state.value.suggestions.context)

            summary.follow("b", SuggestionsState(loading = true))
            assertEquals("b", summary.state.value.athleteId)
            assertEquals(null, summary.state.value.suggestions.context)

            summary.follow("b", SuggestionsState(error = "Could not analyse"))
            assertEquals(SuggestionsState(error = "Could not analyse"), summary.state.value.suggestions)

            val second = context().copy(folderId = 2)
            summary.follow("b", SuggestionsState(context = second, selectedFolderId = 2))
            assertEquals(SuggestionsState(context = second), summary.state.value.suggestions)
            assertEquals(mapOf("a" to 0, "b" to 0), summary.pendingWritable.value)
        }
}
