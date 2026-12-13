package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class GeneratorInputsUiTest {
    @Test
    fun `runs-per-week stepper disables boundary buttons accessibly`() =
        runComposeUiTest {
            val bounds = PlanRequestValidator.RUNS_PER_WEEK
            var value by mutableIntStateOf(bounds.first)
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    Stepper(value, bounds.first, bounds.last) { value = it }
                }
            }

            val fewer = onNodeWithContentDescription("Fewer runs per week")
            val more = onNodeWithContentDescription("More runs per week")
            fewer.assertIsNotEnabled()
            more.assertIsEnabled()

            value = bounds.last
            waitForIdle()

            fewer.assertIsEnabled()
            more.assertIsNotEnabled()
        }
}
