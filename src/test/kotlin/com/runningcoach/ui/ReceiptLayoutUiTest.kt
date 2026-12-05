package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.runningcoach.app.CreateResult
import com.runningcoach.domain.VerificationReport
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * QA-30: a success receipt in the taller pane of an equal-height split, as the Plan page shows it beside a shorter
 * form, keeps its headline and its View in Calendar button: the pane is never held below the receipt's height.
 */
class ReceiptLayoutUiTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a receipt in the taller pane of an equal-height split shows its headline and its button`() =
        runComposeUiTest {
            val report = VerificationReport(emptyList())
            val created = CreateResult.Success(1, listOf(1L, 2L), applied = true, report = report, folderName = "10K")
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    Column(Modifier.width(1200.dp).verticalScroll(rememberScrollState())) {
                        Split(false, 5f, 6f, { Column(Modifier.height(10.dp)) {} }, {
                            CreateResultView(created, "Alex Rivera", null) {}
                        })
                    }
                }
            }
            for (text in listOf(appliedHeadline("Alex Rivera"), "View in Calendar")) {
                val bounds = onNodeWithText(text).getBoundsInRoot()
                assertTrue(bounds.width > 0.dp && bounds.height > 0.dp, "$text: $bounds")
            }
        }
}
