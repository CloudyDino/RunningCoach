package com.runningcoach.ui

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class WebSuggestionsUiTest {
    @Test
    fun `workout edit shows both versions before accepting`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val suggestion =
                Suggestion(
                    "1",
                    "Reduce volume",
                    "Source",
                    1,
                    date,
                    null,
                    true,
                    WorkoutSnapshot("Run", null, "Before workout"),
                    WorkoutSnapshot("Run", null, "After workout"),
                    null,
                    null,
                    "workout",
                    SuggestionAction.WorkoutEdit,
                )
            val context = AcceptContext(1, DanielsMethod(), null, 1, 0, date, emptyList())
            var writes = 0
            val session =
                object : WebSuggestionsSession {
                    override val athleteId = "runner"
                    override val selectionEpoch = 0L

                    override suspend fun analyse() =
                        AnalysisContext(emptyList(), 1, true, listOf(suggestion), context, true, null, today = date)

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                    ): AcceptResult {
                        writes++
                        return AcceptResult.Stale
                    }

                    override suspend fun threshold(
                        athleteId: String,
                        action: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected threshold write")

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            setContent {
                val scope = rememberCoroutineScope()
                val holder = remember { WebSuggestionsHolder(session, scope) {} }
                RunningCoachTheme(ThemeMode.DARK) {
                    WebSuggestionsPage(holder, WebGeneratorSetupState("runner", ready = true), "runner", false, 0, {}, {})
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(
                    androidx.compose.ui.test
                        .hasText("Accept"),
                ).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Before workout").assertExists()
            onNodeWithText("After workout").assertExists()
            assertEquals(0, writes)
            onNodeWithText("Accept").performClick()
            waitUntil(timeoutMillis = 5_000) { writes == 1 }
        }

    @Test
    fun `threshold is written only after confirmation`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val action = SuggestionAction.WriteThreshold(1, 400.0, AnchorCandidate(AnchorSource.MANUAL, date, 5000.0, 1200.0, null), null)
            val suggestion =
                Suggestion("threshold", "Threshold recommendation", "Source", null, null, null, true, null, null, null, null, "t", action)
            var writes = 0
            val session =
                object : WebSuggestionsSession {
                    override val athleteId = "runner"
                    override val selectionEpoch = 0L

                    override suspend fun analyse() =
                        AnalysisContext(emptyList(), null, true, listOf(suggestion), null, true, null, today = date)

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                    ): AcceptResult = error("Unexpected workout write")

                    override suspend fun threshold(
                        athleteId: String,
                        action: SuggestionAction.WriteThreshold,
                    ): AcceptResult {
                        writes++
                        return AcceptResult.Stale
                    }

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            setContent {
                val scope = rememberCoroutineScope()
                val holder = remember { WebSuggestionsHolder(session, scope) {} }
                RunningCoachTheme(ThemeMode.DARK) {
                    WebSuggestionsPage(holder, WebGeneratorSetupState("runner", ready = true), "runner", false, 0, {}, {})
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(
                    androidx.compose.ui.test
                        .hasText("Accept"),
                ).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Accept").performClick()
            onNodeWithText("Change the Run threshold pace?").assertExists()
            assertEquals(0, writes)
            onNodeWithText("Change threshold").performClick()
            waitUntil(timeoutMillis = 5_000) { writes == 1 }
        }
}
