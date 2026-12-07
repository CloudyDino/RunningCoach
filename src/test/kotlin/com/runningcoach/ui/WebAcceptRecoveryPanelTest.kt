package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class WebAcceptRecoveryPanelTest {
    @Test
    fun `pending accept names athlete and workout before release`() =
        runComposeUiTest {
            val released = mutableListOf<String>()
            var checks = 0
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    WebAcceptRecoveryPanel(
                        WebAcceptRecoveryState(pending = listOf(PendingWebAccept("id", "athlete", "Easy run"))),
                        false,
                        { "Runner" },
                        { checks++ },
                        { released.add(it) },
                    )
                }
            }
            onNodeWithText("Runner").assertExists()
            onNodeWithText("Easy run").assertExists()
            onNodeWithText("Check this workout in intervals.icu. The earlier request could still arrive after release.").assertExists()
            assertEquals(emptyList(), released)
            onNodeWithText("Check again").performClick()
            assertEquals(1, checks)
            assertEquals(emptyList(), released)
            onNodeWithText("I've checked intervals.icu — release").performClick()
            assertEquals(listOf("id"), released)
        }
}
