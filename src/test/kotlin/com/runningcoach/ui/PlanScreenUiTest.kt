package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.app.VerificationRunner
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The plan builder's screen, the same on every platform, over a gate and the plan recovery a device gives it. */
@OptIn(ExperimentalTestApi::class)
class PlanScreenUiTest {
    @TempDir
    lateinit var dir: Path

    /** A gate at [state] that records each method confirmed and, as the browser's does, is then ready. */
    private class FixedGate(
        state: PlanHistoryGateState,
        override val partialHistory: Boolean = true,
    ) : PlanHistoryGate {
        val confirmed = mutableListOf<MethodId?>()
        private val mutable = MutableStateFlow(state)
        override val state: StateFlow<PlanHistoryGateState> = mutable

        override suspend fun refresh(athleteId: String) = Unit

        override suspend fun confirm(
            athleteId: String,
            method: MethodId?,
        ) {
            confirmed += method
            mutable.value = PlanHistoryGateState(athleteId, ready = true)
        }
    }

    /** Lets any request the screen or its holders started, on their own threads, arrive. */
    private fun ComposeUiTest.settle() {
        Thread.sleep(SETTLE_MS)
        waitForIdle()
    }

    @Test
    fun `an outside plan needs a method before this device keeps its history, and nothing is read until it does`() {
        val bed = GeneratorTestbed(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = FixedGate(PlanHistoryGateState(OWNER, needsHistory = true, needsMethod = true, folderId = 1))
        val (session, holder) = bed.gatedHolder(scope, Dispatchers.Default, gate.state.map { it.athleteId.takeIf { _ -> it.ready } })
        val realign =
            RealignHolder(
                session,
                AnalysisService(session),
                RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                scope,
                Dispatchers.Default,
            )
        try {
            runComposeUiTest {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        PlanScreen(
                            holder,
                            gate,
                            NoPlanRecovery,
                            realign,
                            session.selectedAthleteId,
                            { it },
                            LockState(emptyList()),
                            scope,
                            {},
                        )
                    }
                }
                settle()
                // Neither the plan builder nor Realign reads the athlete before their history is ready (C-G3, C-G13).
                assertEquals(emptyList(), bed.server.requests.map { it.path })

                onNodeWithText("Continue").assertIsNotEnabled()
                onNodeWithText("Norwegian Singles").performClick()
                onNodeWithText("Selected: Norwegian Singles").assertExists()
                onNodeWithText("Continue").performClick()
                waitUntil(timeoutMillis = 10_000) { bed.server.requests.any { it.path == "/athlete/$OWNER/training-plan" } }

                assertEquals(listOf<MethodId?>(MethodId.SINGLES), gate.confirmed)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun `the plan builder's error shows above Realign's card, and the history note wraps rather than being cut to one line`() {
        val bed = GeneratorTestbed(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Nothing is served: the load fails, with the builder's error.
        val (session, holder) = bed.gatedHolder(scope, Dispatchers.Default, flowOf(OWNER))
        val realign =
            RealignHolder(
                session,
                AnalysisService(session),
                RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                scope,
                Dispatchers.Default,
            )
        try {
            runComposeUiTest {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        PlanScreen(
                            holder,
                            AlwaysReadyPlanHistoryGate,
                            NoPlanRecovery,
                            realign,
                            session.selectedAthleteId,
                            { it },
                            LockState(emptyList()),
                            scope,
                            {},
                        )
                    }
                }
                waitUntil(timeoutMillis = 10_000) { holder.state.value.error != null }
                realign.open()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Realign the plan").fetchSemanticsNodes().isNotEmpty() }
                waitForIdle()

                // Realign's own read failed the same way, inside its card: the builder's is the highest.
                val error = onAllNodesWithText(holder.state.value.error!!).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
                val card = onNodeWithText("Realign the plan").fetchSemanticsNode().boundsInRoot.top
                assertTrue(error < card, "error at $error, card at $card")
                val note = onNodeWithText("Uses $LOOKBACK_WEEKS weeks of history").fetchSemanticsNode()
                val layout = mutableListOf<TextLayoutResult>()
                note.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
                // Laid out to wrap as the desktop always did, not cut to one line.
                assertEquals(Int.MAX_VALUE, layout.single().layoutInput.maxLines)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun `while a save holds the lock, the plan screen's replace review disables Apply, and enables it after`() {
        runComposeUiTest {
            var locked by mutableStateOf(true)
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    PlanReplacePrompt(ReplaceInfo("Old plan", 3, null), ReplaceReview(), locked, {}, {})
                }
            }
            val apply = onAllNodes(hasText("Apply", substring = true) and hasClickAction()).onFirst()
            onNodeWithText("Cancel").assertIsEnabled()
            apply.assertIsNotEnabled()

            locked = false

            apply.assertIsEnabled()
        }
    }

    @Test
    fun `C-G13 C-G14 a change made elsewhere reads again whether the applied plan can be realigned`() {
        val bed = GeneratorTestbed(dir)
        val (session, holder) = bed.holder(TestScope())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val realign =
            RealignHolder(
                session,
                AnalysisService(session),
                RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                scope,
                Dispatchers.Default,
            )

        fun reads() = bed.server.requests.count { it.path == "/athlete/$OWNER/training-plan" }
        try {
            runComposeUiTest {
                var changes by mutableIntStateOf(0)
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        PlanScreen(
                            holder,
                            AlwaysReadyPlanHistoryGate,
                            NoPlanRecovery,
                            realign,
                            session.selectedAthleteId,
                            { it },
                            LockState(emptyList()),
                            scope,
                            {},
                            changes,
                        )
                    }
                }
                waitUntil(timeoutMillis = 10_000) { reads() > 0 }
                settle()
                val first = reads()

                changes++

                waitUntil(timeoutMillis = 10_000) { reads() > first }
                assertTrue(reads() > first)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }
}

private const val SETTLE_MS = 500L
