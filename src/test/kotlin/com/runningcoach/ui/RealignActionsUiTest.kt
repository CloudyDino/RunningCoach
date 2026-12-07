package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.LaterRaceNote
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Realign actions as composed (SPEC AC 77, 226, 227): the Plan screen's, enabled or disabled with its tooltip, and
 * an Away card's, shown only when the card offers it.
 */
class RealignActionsUiTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-18T12:00:00Z"), ZoneOffset.UTC)

    /** Runs [block] with a Realign holder for an athlete whose intervals.icu answers nothing. */
    private fun withHolder(block: (RealignHolder) -> Unit) {
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {})
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val writer = PlanWriter(session, VerificationRunner(session))
            block(RealignHolder(session, AnalysisService(session), RevisionService(session, writer), scope, Dispatchers.Default))
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `AC 227 the disabled Plan screen action shows its tooltip on hover`() =
        withHolder { holder ->
            runComposeUiTest {
                setContent { RunningCoachTheme(ThemeMode.DARK) { RealignAction(holder, RealignState(enabled = false)) } }

                onNodeWithText("Realign").assertIsNotEnabled()
                onNodeWithText(RealignHolder.DISABLED_TOOLTIP).assertDoesNotExist()
                onNodeWithText("Realign").performMouseInput { moveTo(center) }
                mainClock.advanceTimeBy(TOOLTIP_WAIT_MS)
                waitForIdle()

                onNodeWithText(RealignHolder.DISABLED_TOOLTIP).assertExists()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `AC 226 the enabled Plan screen action opens the card`() =
        withHolder { holder ->
            runComposeUiTest {
                setContent { RunningCoachTheme(ThemeMode.DARK) { RealignAction(holder, RealignState(enabled = true)) } }

                onNodeWithText("Realign").assertIsEnabled().performClick()
                waitForIdle()

                assertTrue(holder.state.value.open)
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the card says a Race plan rebuilds its taper for the race, which realignment recomputes (COR-7)`() =
        withHolder { holder ->
            runComposeUiTest {
                setContent { RunningCoachTheme(ThemeMode.DARK) { RealignCard(holder) } }

                // QA-26: one line; with no proposal yet the card names no plan type. A Race plan's says the taper is rebuilt.
                onNodeWithText(realignText(false)).assertExists()
                assertTrue("rebuilding its taper" in realignText(true))
                onNodeWithText("keeps its race and taper", substring = true).assertDoesNotExist()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `AC 77 an Away card offering Realign shows the action, which opens the card, and one that does not shows none`() {
        var opened = false
        val offered = away(realignOffered = true)
        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { AwayCardBody(offered, awayRealignAction(offered) { opened = true }) } }

            onNodeWithText("Realign").performClick()
            waitForIdle()

            assertTrue(opened)
        }
        val plain = away(realignOffered = false)
        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { AwayCardBody(plain, awayRealignAction(plain) { opened = false }) } }

            onNodeWithText("Realign").assertDoesNotExist()
        }
        assertTrue(opened)
        assertFalse(awayRealignAction(plain) {} != null)
    }

    /** An Away card whose return runs into the taper, offering Realign when [realignOffered]. */
    private fun away(realignOffered: Boolean): Suggestion {
        val stretch = DateStretch(LocalDate.of(2027, 4, 5), LocalDate.of(2027, 4, 18))
        return Suggestion(
            ruleId = RuleIds.AWAY,
            reason = "Away 5–18 Apr",
            citation = "",
            targetWorkoutId = null,
            targetDate = null,
            groupId = null,
            writable = true,
            before = null,
            after = null,
            currentValue = null,
            proposedValue = null,
            fingerprint = "away",
            action =
                SuggestionAction.ReviseForAway(
                    stretch,
                    emptyList(),
                    null,
                    LaterRaceNote(LocalDate.of(2027, 7, 3).toKotlinLocalDate()),
                    realignOffered = realignOffered,
                ),
            planDiff = listOf(PlanDiffLine("Mon 5 Apr", "Easy 5.0 mi", null)),
        )
    }

    private companion object {
        const val OWNER = "i900001"
        const val TOOLTIP_WAIT_MS = 1_000L
    }
}
