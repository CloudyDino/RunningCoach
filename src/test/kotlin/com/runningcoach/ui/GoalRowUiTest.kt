package com.runningcoach.ui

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
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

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
                    session,
                    AnalysisService(session),
                    AcceptService(session, verify),
                    scope,
                    ThresholdWriter(session),
                    RevisionService(session, PlanWriter(session, verify)),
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
                setContent { RunningCoachTheme(ThemeMode.DARK) { GoalRow(record, holder) } }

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
                setContent { RunningCoachTheme(ThemeMode.DARK) { GoalRow(record, holder) } }

                for (text in listOf("Race goal", "1:45:00", "Edit goal")) {
                    val node = onNodeWithText(text)
                    if (type.hasRace) node.assertExists() else node.assertDoesNotExist()
                }
                onNodeWithText(NO_GOAL).assertDoesNotExist()
            }
        }

    private companion object {
        const val GOAL_SEC = 6300
        const val OWNER = "i100001"
        const val FOLDER_ID = 7L
        const val NO_GOAL = "No race goal is set for this plan."
    }
}
