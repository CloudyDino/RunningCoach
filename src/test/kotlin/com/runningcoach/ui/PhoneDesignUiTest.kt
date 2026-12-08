package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.MISSING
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

    private companion object {
        const val WIDTH = 360
        const val HEIGHT = 640
        const val MIN_TARGET = 44
        const val REPLACED = 61
        const val ADDED = 77
        val SLACK = Offset(0.5f, 0.5f)
    }
}
