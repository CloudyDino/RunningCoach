package com.runningcoach.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.domain.MISSING
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.BottomSheet
import com.runningcoach.ui.components.CLOSE_SHEET
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The phone design system at 360×640 (PLAN phase 3): the review sheet as a full-screen [AdaptiveSheet] whose every way
 * out but Apply declines, with Apply and Cancel always in view; and a table as a list of two-line rows.
 */
@OptIn(ExperimentalTestApi::class)
class PhoneDesignUiTest {
    private val info = ReplaceInfo("Spring Half", REPLACED, LocalDate(2026, 12, 8))
    private val review =
        ReplaceReview(
            athleteName = "Alex Rivera",
            adds = AddedWorkouts(ADDED, LocalDate(2026, 12, 8), LocalDate(2027, 3, 21)),
        )

    private fun ComposeUiTest.phone(content: @Composable () -> Unit) =
        setContent {
            RunningCoachTheme(ThemeMode.DARK) {
                val size = DpSize(WIDTH.dp, HEIGHT.dp)
                CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width) { content() }
            }
        }

    private fun ComposeUiTest.reviewSheet(
        onConfirm: () -> Unit,
        onDecline: () -> Unit,
    ) = phone { ReplacePlanDialog(info, NEW_PLAN_REPLACES, onConfirm, onDecline, review) }

    private fun ComposeUiTest.bounds(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot

    @Test
    fun `on a phone the review sheet fills the window with Apply and Cancel stacked in view, and Cancel declines`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var confirmed = 0
            var declined = 0
            reviewSheet({ confirmed++ }, { declined++ })

            val window = Rect(0f, 0f, WIDTH * density.density, HEIGHT * density.density)
            val apply = bounds(applyLabel(review))
            val cancel = bounds("Cancel")
            listOf(
                apply,
                cancel,
            ).forEach { assertTrue(window.contains(it.topLeft) && window.contains(it.bottomRight - SLACK), "$it in $window") }
            assertTrue(cancel.top >= apply.bottom, "Cancel under Apply: $apply, $cancel")
            assertTrue(apply.height >= MIN_TARGET * density.density, "Apply is a whole touch target: $apply")
            onNodeWithContentDescription(CLOSE_SHEET).assertIsDisplayed()

            onNodeWithText("Cancel").performClick()
            assertEquals(1 to 0, declined to confirmed)
        }

    @Test
    fun `on a phone the review sheet's close button declines without confirming`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var confirmed = 0
            var declined = 0
            reviewSheet({ confirmed++ }, { declined++ })

            onNodeWithContentDescription(CLOSE_SHEET).performClick()
            assertEquals(1 to 0, declined to confirmed)
        }

    @Test
    fun `on a phone Apply confirms once and declines nothing`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var confirmed = 0
            var declined = 0
            reviewSheet({ confirmed++ }, { declined++ })

            onNodeWithText(applyLabel(review)).performClick()
            assertEquals(0 to 1, declined to confirmed)
        }

    @Test
    fun `as a list a table shows each row as its name over the other cells but missing ones, and rows stay clickable`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            val clicked = mutableListOf<Int>()
            phone {
                DataTable(
                    listOf(
                        TableColumn("Date", CellKind.LABEL, 1f),
                        TableColumn("Run", CellKind.TEXT, 2f),
                        TableColumn("", CellKind.TAG),
                        TableColumn("Distance", CellKind.NUMERIC, 1f),
                        TableColumn("Pace", CellKind.NUMERIC, 1f),
                    ),
                    listOf(
                        listOf("Sat 5 Dec", "Morning long run by the river", "Race", "21.1 km", "5:02 /km"),
                        listOf("Thu 3 Dec", "Threshold intervals", "", "10.0 km", MISSING),
                    ),
                    onRowClick = { clicked += it },
                    list = true,
                )
            }

            onNodeWithText("Morning long run by the river").assertIsDisplayed()
            onNodeWithText("Sat 5 Dec · 21.1 km · 5:02 /km").assertIsDisplayed()
            onNodeWithText("Thu 3 Dec · 10.0 km").assertIsDisplayed()
            onNodeWithText("Race").assertIsDisplayed()
            assertTrue(onAllNodes(hasText("Distance")).fetchSemanticsNodes().isEmpty(), "no column heads")
            val name = onNodeWithText("Morning long run by the river", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val details = onNodeWithText("Sat 5 Dec · 21.1 km · 5:02 /km", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(details.top >= name.bottom, "the details are under the name: $name, $details")

            onNodeWithText("Threshold intervals").performClick()
            assertEquals(listOf(1), clicked)
        }

    @Test
    fun `a tap on a bottom sheet's text or the gaps between its parts keeps it open, and only the scrim dismisses it`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var dismissed = 0
            phone {
                BottomSheet({ dismissed++ }) {
                    Text("First day")
                    Spacer(Modifier.height(GAP.dp))
                    Text("Last day")
                }
            }

            val first = bounds("First day")
            val last = bounds("Last day")
            val sheet = onNode(hasAnyDescendant(hasText("First day")) and isRoot())
            sheet.performTouchInput { click(first.center) }
            // Between the two parts, where the sheet draws nothing to tap.
            sheet.performTouchInput { click(Offset(last.center.x, (first.bottom + last.top) / 2)) }
            sheet.performTouchInput { click(Offset(last.right + GAP, last.center.y)) }
            waitForIdle()
            assertEquals(0, dismissed, "the sheet stays open")
            // Nothing but the sheet's own controls is a button: the sheet is not one dismiss button holding its text.
            assertTrue(onAllNodes(hasClickAction() and hasAnyDescendant(hasText("First day"))).fetchSemanticsNodes().isEmpty())

            sheet.performTouchInput { click(Offset(first.center.x, GAP.toFloat())) }
            waitForIdle()
            assertEquals(1, dismissed, "the scrim above the sheet dismisses it")
        }

    @Test
    fun `no sheet exposes an unnamed button to a screen reader, its scrim included, and the scrim still dismisses it`() {
        val sheets: Map<String, @Composable (() -> Unit) -> Unit> =
            mapOf(
                "the athlete sheet" to { dismiss ->
                    AvatarSheet(
                        listOf(SheetAthlete("i1", "Alex Rivera", "1 of 5 runs this week", attention = false, flag = false)),
                        "i1",
                        { MaterialTheme.colorScheme.primary },
                        SheetStatus(ConnectionStatus.CONNECTED, null),
                        {},
                        {},
                        {},
                        {},
                        {},
                        dismiss,
                    )
                },
                "the Calendar's sheet" to { dismiss ->
                    CalendarDetailSheet({ Text("Sat 5 Dec · Easy run") }, dismiss)
                },
                "the phone menu" to { dismiss ->
                    AppMenu(expanded = true, onDismiss = dismiss, header = "Plan") { MenuRow("Spring Half", {}) }
                },
            )
        for ((name, sheet) in sheets) {
            runDesktopComposeUiTest(WIDTH, HEIGHT) {
                var dismissed = 0
                phone { sheet { dismissed++ } }
                waitForIdle()

                val named = hasText("", substring = true) or SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)
                val unnamed = onAllNodes(hasClickAction() and !named).fetchSemanticsNodes()
                assertTrue(unnamed.isEmpty(), "$name: unnamed buttons at ${unnamed.map { it.boundsInRoot }}")

                onAllNodes(isRoot()).onLast().performTouchInput { click(Offset(centerX, GAP.toFloat())) }
                waitForIdle()
                assertEquals(1, dismissed, "$name: a tap on the scrim dismisses it")
            }
        }
    }

    private companion object {
        const val WIDTH = 360
        const val HEIGHT = 640
        const val MIN_TARGET = 44
        const val REPLACED = 61
        const val ADDED = 77
        val SLACK = Offset(0.5f, 0.5f)
        const val GAP = 40
    }
}
