package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.PlanType
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals

/** The Suggestions screen's goal row as composed (SPEC AC 83): only a plan with a race has a race goal to set. */
class GoalRowUiTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-18T12:00:00Z"), ZoneOffset.UTC)

    /** Runs [block] with a Suggestions holder for an athlete whose intervals.icu answers nothing. */
    private fun withHolder(block: (SuggestionsHolder) -> Unit) {
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {})
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val verify = VerificationRunner(session)
            block(
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        AnalysisService(session),
                        AcceptService(session, verify),
                        ThresholdWriter(session),
                        testPlanDetailsWriter(session),
                        RevisionService(session, PlanWriter(session, verify)),
                    ),
                    scope,
                    DesktopAcceptPolicy,
                    com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                ),
            )
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @ParameterizedTest(name = "{0}")
    @EnumSource(PlanType::class)
    fun `a plan with no goal offers to set one only when it has a race`(type: PlanType) =
        withHolder { holder ->
            runComposeUiTest {
                val record = PlanRecord(FOLDER_ID, OWNER, OWNER, "DANIELS", planType = type.name)
                setContent { RunningCoachTheme(ThemeMode.DARK) { GoalRow(record, holder::setGoal) } }

                for (text in listOf(NO_GOAL, "Set goal")) {
                    val node = onNodeWithText(text)
                    if (type.hasRace) node.assertExists() else node.assertDoesNotExist()
                }
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @ParameterizedTest(name = "{0}")
    @EnumSource(PlanType::class)
    fun `a plan with a saved goal shows it and offers to edit it only when it has a race (TEST-3)`(type: PlanType) =
        withHolder { holder ->
            runComposeUiTest {
                val record = PlanRecord(FOLDER_ID, OWNER, OWNER, "DANIELS", planType = type.name, goalTimeSec = GOAL_SEC)
                setContent { RunningCoachTheme(ThemeMode.DARK) { GoalRow(record, holder::setGoal) } }

                for (text in listOf("Race goal", "1:45:00", "Edit goal")) {
                    val node = onNodeWithText(text)
                    if (type.hasRace) node.assertExists() else node.assertDoesNotExist()
                }
                onNodeWithText(NO_GOAL).assertDoesNotExist()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `QA-23 the goal row says a layoff moves the goal only once one has`() =
        withHolder { holder ->
            runComposeUiTest {
                val plain = PlanRecord(FOLDER_ID, OWNER, OWNER, "DANIELS", planType = PlanType.RACE.name, goalTimeSec = GOAL_SEC)
                var record by mutableStateOf(plain)
                setContent { RunningCoachTheme(ThemeMode.DARK) { GoalRow(record, holder::setGoal) } }

                onNodeWithText(LAYOFF_LINE).assertDoesNotExist()
                record = plain.copy(goalBeforeLayoff = GoalBeforeLayoffRecord("2027-03-01", GOAL_SEC - 60))
                onNodeWithText(LAYOFF_LINE).assertExists()
            }
        }

    @Test
    fun `QA-9 an empty list with no plan says no plan is applied, never that a plan passes`() {
        assertEquals("No plan is applied. Create one on the Plan page, and its suggestions show here.", noSuggestionsText(false))
        assertEquals("The plan passes every rule for the runs and wellness on record.", noSuggestionsText(true))
    }

    private companion object {
        const val LAYOFF_LINE = "A layoff moves the goal, never the pace bands."
        const val GOAL_SEC = 6300
        const val OWNER = "i100001"
        const val FOLDER_ID = 7L
        const val NO_GOAL = "No race goal is set for this plan."
    }
}
