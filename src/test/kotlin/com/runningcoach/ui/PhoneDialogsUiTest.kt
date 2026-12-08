package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The write-safety dialogs at phone sizes (R1, P3): the review sheet's Apply and Cancel never squeeze each other, and
 * share a row while they fit; the date picker in a phone's window keeps every day column, OK and Cancel inside it.
 */
@OptIn(ExperimentalTestApi::class)
class PhoneDialogsUiTest {
    private val info = ReplaceInfo("Spring Half", REPLACED, LocalDate(2026, 12, 8))
    private val review = ReplaceReview(adds = AddedWorkouts(ADDED, LocalDate(2026, 12, 8), LocalDate(2027, 3, 21)))

    /** December 2026's day [day] in the picker's grid, read as "Tuesday, 1 December 2026" (today's starts "Today, "). */
    private fun dayCell(day: Int) =
        SemanticsMatcher("day $day of December 2026") { node ->
            node.config
                .getOrNull(SemanticsProperties.Text)
                .orEmpty()
                .any { it.text.matches(Regex("""(.+, )?$day December 2026""")) }
        }

    /** [text]'s bounds in its window: dialogs are roots of their own, the size of the window. */
    private fun ComposeUiTest.bounds(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot

    @Test
    fun `R1 on a 320 px phone the review sheet stacks Cancel under Apply, both whole, and Cancel declines without confirming`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT) {
            var confirmed = 0
            var declined = 0
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    Box(
                        Modifier.width(SHEET_ON_PHONE),
                    ) { ReplaceReviewSheet(info, NEW_PLAN_REPLACES, review, { confirmed++ }, { declined++ }) }
                }
            }
            val apply = bounds(applyLabel(review))
            val cancel = bounds("Cancel")

            assertTrue(cancel.top >= apply.bottom, "Cancel wraps under Apply: $apply, $cancel")
            assertTrue(cancel.width >= MIN_TARGET && apply.width >= MIN_TARGET, "neither is squeezed: $apply, $cancel")
            onNodeWithText("Cancel").performClick()
            assertEquals(1 to 0, declined to confirmed)
        }

    @Test
    fun `R1 with room for both the review sheet keeps Apply and Cancel on one row`() =
        runDesktopComposeUiTest(DESKTOP_WIDTH, DESKTOP_HEIGHT) {
            setContent { RunningCoachTheme(ThemeMode.DARK) { ReplaceReviewSheet(info, NEW_PLAN_REPLACES, review, {}, {}) } }

            assertEquals(bounds(applyLabel(review)).top, bounds("Cancel").top)
        }

    @Test
    fun `P3 in a 320 by 568 window the date picker shows every day of the month with OK and Cancel inside the window`() =
        runDesktopComposeUiTest(PHONE_WIDTH, PHONE_HEIGHT) {
            setContent { RunningCoachTheme(ThemeMode.DARK) { DateField("First day", LocalDate(2026, 12, 17), {}, { true }) } }
            onNodeWithContentDescription("Pick a date").performClick()
            waitForIdle()

            val window = Rect(0f, 0f, PHONE_WIDTH.toFloat(), PHONE_HEIGHT.toFloat())
            listOf("OK", "Cancel").forEach { label ->
                val button = bounds(label)
                assertTrue(
                    button.left >= window.left && button.right <= window.right && button.bottom <= window.bottom,
                    "$label in $window: $button",
                )
            }
            (1..31).forEach { day ->
                val cell = onNode(dayCell(day)).fetchSemanticsNode().boundsInRoot
                assertTrue(cell.left >= window.left && cell.right <= window.right, "day $day in $window: $cell")
            }
        }

    @Test
    fun `P3 in a landscape phone window the date picker scrolls, its weekday row clear of the first week, OK and Cancel inside`() =
        runDesktopComposeUiTest(LANDSCAPE_WIDTH, LANDSCAPE_HEIGHT) {
            setContent { RunningCoachTheme(ThemeMode.DARK) { DateField("First day", LocalDate(2026, 12, 17), {}, { true }) } }
            onNodeWithContentDescription("Pick a date").performClick()
            waitForIdle()

            val window = Rect(0f, 0f, LANDSCAPE_WIDTH.toFloat(), LANDSCAPE_HEIGHT.toFloat())
            listOf("OK", "Cancel").forEach { label ->
                val button = bounds(label)
                assertTrue(button.top >= window.top && button.bottom <= window.bottom, "$label in $window: $button")
            }
            val weekdays = onNode(hasContentDescription("Monday")).fetchSemanticsNode().boundsInRoot
            val firstWeek = onNode(dayCell(1)).fetchSemanticsNode().boundsInRoot
            assertTrue(weekdays.bottom <= firstWeek.top, "the weekday row $weekdays above the first week $firstWeek")
        }

    private companion object {
        const val PHONE_WIDTH = 320
        const val PHONE_HEIGHT = 568
        const val LANDSCAPE_WIDTH = 844
        const val LANDSCAPE_HEIGHT = 390
        const val DESKTOP_WIDTH = 1000
        const val DESKTOP_HEIGHT = 760

        /** The sheet's width on a 320 px phone, inside its dialog's padding. */
        val SHEET_ON_PHONE = 272.dp
        const val MIN_TARGET = 44f
        const val REPLACED = 61
        const val ADDED = 77
    }
}
