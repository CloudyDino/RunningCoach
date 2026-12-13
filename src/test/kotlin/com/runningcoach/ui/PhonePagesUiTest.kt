package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.CLOSE_SHEET
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pages at a phone's size (360×640), on any platform: the plan builder's folding sections and its action bar pinned at
 * the page's foot (PLAN phase 5), and a confirmation as a full-screen sheet whose ✕ declines.
 */
@OptIn(ExperimentalTestApi::class)
class PhonePagesUiTest {
    /** The plan builder's actions, recording what is pressed and doing nothing else. */
    private class Pressed {
        val names = mutableListOf<String>()
        val actions =
            Proxy.newProxyInstance(GeneratorActions::class.java.classLoader, arrayOf(GeneratorActions::class.java)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "Pressed"
                    else -> {
                        names += method.name
                        if (method.returnType == Job::class.java) Job().apply { complete() } else null
                    }
                }
            } as GeneratorActions
    }

    private fun ComposeUiTest.phone(content: @androidx.compose.runtime.Composable () -> Unit) =
        setContent {
            val size = DpSize(WIDTH.dp, HEIGHT.dp)
            RunningCoachTheme(ThemeMode.DARK) {
                CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width, content = content)
            }
        }

    @Test
    fun `the plan builder keeps Create and apply pinned in view, its form in folding sections`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            val pressed = Pressed()
            val state =
                GeneratorState(
                    name = "Spring plan",
                    fieldErrors = mapOf(GeneratorFields.CURRENT_VOLUME to "Enter a volume."),
                    formErrors = FormErrors(submitted = true),
                )
            phone {
                Page("New plan", footer = planActionBar(state, pressed.actions)) {
                    FormCard(state, pressed.actions)
                    PreviewCard(state, pressed.actions, "Alex Rivera")
                }
            }

            // Once, in the bar at the foot: not also in the preview card.
            val create = onAllNodes(hasText("Create and apply")).fetchSemanticsNodes()
            assertEquals(1, create.size)
            assertTrue(create.single().boundsInRoot.bottom <= HEIGHT * density.density, "in view without scrolling")
            onNodeWithText("Create and apply").performClick()
            assertEquals(listOf("createAndApply"), pressed.names)

            // Basics is open; Availability folds until its row is tapped; Volume holds an error, so it stays open.
            onNodeWithText("Plan type").assertExists()
            assertTrue(onAllNodes(hasText("Runs per week and available days")).fetchSemanticsNodes().isEmpty())
            onNodeWithText("Availability").performScrollTo().performClick()
            onNodeWithText("Runs per week and available days").assertExists()
            onNodeWithText("Current weekly volume").assertExists()

            // The hard efforts open as a full-screen list, closed by Done.
            onNodeWithText("None ticked").performScrollTo().performClick()
            onNodeWithText("Done").assertIsDisplayed()
            onNodeWithText("Done").performClick()
            assertTrue(onAllNodes(hasText("Done")).fetchSemanticsNodes().isEmpty())
        }

    @Test
    fun clickingProjectedFitnessAnchorCallsTheHolderSelectionAction() =
        runDesktopComposeUiTest(1200, 1800) {
            val pressed = Pressed()
            val date = kotlinx.datetime.LocalDate(2026, 12, 12)
            val start = kotlinx.datetime.LocalDate(2026, 12, 14)
            val base = AnchorCandidate(AnchorSource.RACE, date, FIVE_K_M, Vdot.raceTimeSec(40.0, FIVE_K_M), "race")
            val projected = AnchorCandidate(AnchorSource.RACE, date, FIVE_K_M, Vdot.raceTimeSec(41.0, FIVE_K_M), null)
            val state =
                GeneratorState(
                    today = date,
                    startDate = start,
                    selectedAnchor = base,
                    baseAnchor = base,
                    candidates = listOf(base),
                    projectedFigures =
                        ProjectedStartingFigures(
                            startDate = start,
                            coverageThrough = kotlinx.datetime.LocalDate(2026, 12, 13),
                            plannedRuns = 24,
                            qualityWeeks = 6,
                            coverageWeeks = 6,
                            usesProjection = true,
                            basis =
                                ProgressionBasis(
                                    currentVolume = 20 * METERS_PER_MILE,
                                    recentLongestRun = 5 * METERS_PER_MILE,
                                ),
                            pattern = null,
                            readiness = null,
                            projectedAnchor = projected,
                        ),
                )
            val size = DpSize(1200.dp, 1800.dp)
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width) {
                        Column { FormCard(state, pressed.actions) }
                    }
                }
            }

            onNodeWithText("Projected fitness anchor").assertExists().performClick()

            assertEquals(listOf("selectAnchor"), pressed.names)
        }

    @Test
    fun dashboardPacesCardNamesTheFuturePlanStart() =
        runDesktopComposeUiTest(900, 600) {
            val start = kotlinx.datetime.LocalDate(2026, 12, 14)
            val plan =
                PlanContext(
                    planId = 7,
                    planName = "Future plan",
                    thisWeek = emptyList(),
                    upcoming = emptyList(),
                    plannedWeeks = emptyList(),
                    paces = mapOf(Zone.T to PaceBand(500.0, 520.0)),
                    pacesStartDate = start,
                    pacesBeforeStart = true,
                )
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    PacesCard(plan)
                }
            }

            onNodeWithText("Paces from Mon 14 Dec 2026").assertIsDisplayed()
        }

    @Test
    fun `a confirmation is a full-screen sheet with both buttons in view, and its close declines`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var confirmed = 0
            var declined = 0
            phone {
                Text("Behind")
                ConfirmDialog("Set threshold", "Set the threshold pace to 4:05 /km?", "Set", { confirmed++ }, { declined++ })
            }

            onNodeWithText("Set").assertIsDisplayed()
            onNodeWithText("Cancel").assertIsDisplayed()
            onNodeWithContentDescription(CLOSE_SHEET).performClick()
            assertEquals(0, confirmed)
            assertEquals(1, declined)
        }

    private companion object {
        const val WIDTH = 360
        const val HEIGHT = 640
    }
}
