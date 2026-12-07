package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.test.TestScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class WebGeneratorUiTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `outside plan requires a method before confirming browser history`() {
        val (session, holder) = GeneratorTestbed(dir).holder(TestScope())
        val confirmed = mutableListOf<MethodId?>()
        try {
            runComposeUiTest {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        WebGenerator(
                            holder,
                            WebGeneratorSetupState("athlete", needsHistory = true, needsMethod = true, folderId = 1),
                            WebPlanRecoveryState(),
                            "athlete",
                            "Athlete",
                            { it },
                            false,
                            { _, _, _ -> },
                            { _, _ -> },
                            { confirmed.add(it) },
                            {},
                            {},
                        )
                    }
                }
                onNodeWithText("Continue").assertIsNotEnabled()
                onNodeWithText("Norwegian Singles").performClick()
                onNodeWithText("Selected: Norwegian Singles").assertExists()
                onNodeWithText("Continue").performClick()
                assertEquals(listOf<MethodId?>(MethodId.SINGLES), confirmed)
            }
        } finally {
            session.close()
        }
    }
}
