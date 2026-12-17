package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AcceptResult
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The browser's list of time off and threshold writes still in doubt: each by athlete with the warning that the earlier
 * request could still arrive, Check again and the explicit release, only for the selected athlete when checks need it.
 */
@OptIn(ExperimentalTestApi::class)
class PendingWritesPanelUiTest {
    private val create = PendingWrite("c1", "i1", "Adding Holiday, Fri 15 Jan 2027", create = true)
    private val change = PendingWrite("c2", "i2", "Deleting Sick, Mon 7 Dec 2026")

    @Test
    fun `threshold check and release both refresh the page afterwards`() =
        runComposeUiTest {
            val pending = PendingWrite("t1", "i1", "Run threshold pace")
            val calls = mutableListOf<String>()
            val threshold =
                object : ThresholdWriteRecovery {
                    override val state = MutableStateFlow(PendingWritesState(listOf(pending)))

                    override suspend fun refresh() = Unit

                    override suspend fun check(write: PendingWrite) {
                        calls += "check"
                    }

                    override suspend fun release(write: PendingWrite) {
                        calls += "release"
                    }

                    override suspend fun write(
                        athleteId: String,
                        action: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected write")
                }
            setContent {
                val scope = rememberCoroutineScope()
                RunningCoachTheme(ThemeMode.LIGHT) {
                    ThresholdRecoveryPanel(threshold.state.value, false, { "Runner" }, threshold, scope, "i1") {
                        calls += "refresh"
                    }
                }
            }
            onNodeWithText("Check again").performClick()
            waitUntil(timeoutMillis = 5_000) { calls.size == 2 }
            onNodeWithText("I've checked intervals.icu — release").performClick()
            waitUntil(timeoutMillis = 5_000) { calls.size == 4 }
            assertEquals(listOf("check", "refresh", "release", "refresh"), calls)
        }

    @Test
    fun `lists each athlete's writes with the warning and acts only on the selected athlete's`() =
        runComposeUiTest {
            val checked = mutableListOf<PendingWrite>()
            val released = mutableListOf<PendingWrite>()
            var state by mutableStateOf(PendingWritesState(listOf(create, change)))
            setContent {
                RunningCoachTheme(ThemeMode.LIGHT) {
                    Column {
                        PendingWritesPanel(
                            PENDING_SPAN_WRITES,
                            state,
                            locked = false,
                            athleteName = { if (it == "i1") "Runner" else "Other" },
                            onCheck = { checked += it },
                            onRelease = { released += it },
                            selected = "i1",
                            selectedOnly = true,
                        )
                    }
                }
            }
            onNodeWithText(PENDING_SPAN_WRITES).assertExists()
            onNodeWithText("Runner").assertExists()
            onNodeWithText("Other").assertExists()
            onNodeWithText(create.label).assertExists()
            onNodeWithText(change.label).assertExists()
            assertEquals(2, onAllNodesWithText(COULD_STILL_ARRIVE).fetchSemanticsNodes().size)
            onNodeWithText("Switch to this athlete to check it.").assertExists()

            val checks = onAllNodesWithText("Check again")
            val releases = onAllNodesWithText("I've checked intervals.icu — release")
            checks[0].assertIsEnabled().performClick()
            releases[0].assertIsEnabled().performClick()
            checks[1].assertIsNotEnabled()
            releases[1].assertIsNotEnabled()
            assertEquals(listOf(create), checked)
            assertEquals(listOf(create), released)

            runOnIdle { state = state.copy(busy = true) }
            onAllNodesWithText("Check again")[0].assertIsNotEnabled()
            runOnIdle { state = PendingWritesState(message = "Found in intervals.icu as sent; it's settled.") }
            onNodeWithText("Found in intervals.icu as sent; it's settled.").assertExists()
            onNodeWithText(PENDING_SPAN_WRITES).assertDoesNotExist()
        }

    @Test
    fun `shows a threshold change's pace in the display unit`() =
        runComposeUiTest {
            val pending = PendingWrite("t1", "i1", "Run threshold pace", paceSecPerMi = 400.0)
            setContent {
                RunningCoachTheme(ThemeMode.LIGHT) {
                    Column {
                        PendingWritesPanel(PENDING_THRESHOLD_WRITES, PendingWritesState(listOf(pending)), false, { "Runner" }, {}, {})
                    }
                }
            }
            onNodeWithText("Run threshold pace → ${Units.MILES.pace(400.0)}").assertExists()
            onNodeWithText("Check again").assertIsEnabled()
        }
}
