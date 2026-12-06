package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RunActivity
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

/** The plan builder's collapsed hard-efforts list and its Show all affordance (SPEC AC 113). */
class HardEffortsUiTest {
    private val today = LocalDate.of(2026, 6, 15)
    private val anchor = AnchorCandidate(AnchorSource.RACE, today.minusDays(3).toKotlinLocalDate(), FIVE_K_M, 1500.0, "race")

    private fun run(
        id: String,
        name: String,
    ): RunActivity {
        val distance = 5.0 * METERS_PER_MILE
        val time = 5_000
        return RunActivity(
            id = id,
            startDateLocal = today.minusDays(1).atTime(7, 0).toKotlinLocalDateTime(),
            type = "Run",
            distanceM = distance,
            movingTimeSec = time,
            elapsedTimeSec = time,
            race = false,
            pairedEventId = null,
            name = name,
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `Show all expands to every run and the collapse button restores only likely efforts`() {
        val tempo = run("tempo", "Morning Tempo Run")
        val ordinary = run("ordinary", "Morning Run")
        val state = GeneratorState(recentRuns = listOf(tempo, ordinary), selectedAnchor = anchor)

        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { HardEfforts(state) {} } }

            onNodeWithText("Morning Tempo Run").assertExists()
            onNodeWithText("Morning Run").assertDoesNotExist()
            onNodeWithText("Show all 2 runs").performClick()
            waitForIdle()
            onNodeWithText("Morning Run").assertExists()

            onNodeWithText("Show likely races and workouts").performClick()
            waitForIdle()
            onNodeWithText("Morning Tempo Run").assertExists()
            onNodeWithText("Morning Run").assertDoesNotExist()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `an empty collapsed list explains the filter and an empty unanchored list expands automatically`() {
        val first = run("first", "Morning Run")
        val second = run("second", "Evening Jog")
        val anchored = GeneratorState(recentRuns = listOf(first, second), selectedAnchor = anchor)

        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { HardEfforts(anchored) {} } }

            onNodeWithText("No races or workouts found — Show all 2 runs to pick one").assertExists()
            onNodeWithText("Show all 2 runs").assertExists()
        }

        val unanchored = anchored.copy(selectedAnchor = null)
        assertEquals(0, unanchored.hardEffortRows.shown.size)
        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { HardEfforts(unanchored) {} } }

            onNodeWithText("Morning Run").assertExists()
            onNodeWithText("Evening Jog").assertExists()
            onNodeWithText("Show likely races and workouts").assertExists()
            onNodeWithText("Show all 2 runs").assertDoesNotExist()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `QA-1 with paces only estimated from the easy runs the empty list still expands, so a run can be ticked`() {
        val first = run("first", "Morning Run")
        val second = run("second", "Evening Jog")
        // A slow estimate, whose marathon band no run reaches, so no run is a likely effort.
        val estimate = AnchorCandidate(AnchorSource.EASY_RUNS, today.toKotlinLocalDate(), FIVE_K_M, 2400.0, null)
        val estimated = GeneratorState(recentRuns = listOf(first, second), selectedAnchor = estimate)
        assertEquals(0, estimated.hardEffortRows.shown.size)

        runComposeUiTest {
            setContent { RunningCoachTheme(ThemeMode.DARK) { HardEfforts(estimated) {} } }

            onNodeWithText("Morning Run").assertExists()
            onNodeWithText("Evening Jog").assertExists()
            onNodeWithText("Show all 2 runs").assertDoesNotExist()
        }
    }
}
