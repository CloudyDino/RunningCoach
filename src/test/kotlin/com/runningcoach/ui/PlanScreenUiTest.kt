package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.VerificationRunner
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

    /** A gate fixed at [state] that records each method confirmed. */
    private class FixedGate(
        state: PlanHistoryGateState,
        override val partialHistory: Boolean = true,
    ) : PlanHistoryGate {
        val confirmed = mutableListOf<MethodId?>()
        override val state: StateFlow<PlanHistoryGateState> = MutableStateFlow(state)

        override suspend fun refresh(athleteId: String) = Unit

        override suspend fun confirm(
            athleteId: String,
            method: MethodId?,
        ) {
            confirmed += method
        }
    }

    @Test
    fun `an outside plan needs a method before this device starts keeping its history, and nothing is read meanwhile`() {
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
        val gate = FixedGate(PlanHistoryGateState(OWNER, needsHistory = true, needsMethod = true, folderId = 1))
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
                onNodeWithText("Continue").assertIsNotEnabled()
                onNodeWithText("Norwegian Singles").performClick()
                onNodeWithText("Selected: Norwegian Singles").assertExists()
                onNodeWithText("Continue").performClick()
                waitUntil { gate.confirmed.isNotEmpty() }
                assertEquals(listOf<MethodId?>(MethodId.SINGLES), gate.confirmed)
                // Neither the plan builder nor Realign reads the athlete before their history is ready (C-G3, C-G13).
                assertEquals(emptyList(), bed.server.requests.map { it.path })
            }
        } finally {
            scope.cancel()
            session.close()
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
                waitForIdle()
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
