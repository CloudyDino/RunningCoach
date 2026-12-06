package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.WrittenObject
import com.runningcoach.domain.VerificationReport
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import org.junit.jupiter.api.Test

/** An Accept's receipt offers the calendar only when the Accept wrote the workout's calendar event (accept-inplace COR-2). */
@OptIn(ExperimentalTestApi::class)
class AcceptReceiptUiTest {
    private val workout = WrittenObject(WrittenObject.WORKOUT, "1")

    @Test
    fun `a folder-only Accept's receipt names the folder and offers no View in Calendar`() =
        runComposeUiTest {
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    AcceptResultView(AcceptResult.Success(listOf(workout), VerificationReport(emptyList())), "Alex Rivera") {}
                }
            }
            onNodeWithText(FOLDER_ONLY_HEADLINE).assertExists()
            onAllNodesWithText("View in Calendar").assertCountEquals(0)
        }

    @Test
    fun `an Accept that wrote the workout's event names the calendar and offers View in Calendar`() =
        runComposeUiTest {
            val written = listOf(workout, WrittenObject(WrittenObject.EVENT, "9"))
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    AcceptResultView(AcceptResult.Success(written, VerificationReport(emptyList())), "Alex Rivera") {}
                }
            }
            onNodeWithText(appliedHeadline("Alex Rivera")).assertExists()
            onNodeWithText("View in Calendar").assertExists()
        }
}
