package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * What an Away or Realign card shows of its Apply as composed (SPEC AC 69, 146): the one line of what it rewrites, the
 * note once the calendar changed since, or, when the calendar couldn't be read, the line saying so; nothing unread.
 */
class ApplyRewritesUiTest {
    private val info = ReplaceInfo("Spring 10K", 12, LocalDate.of(2027, 3, 11).toKotlinLocalDate())
    private val read = ReplaceRead(OWNER, CreateResult.NeedsReplaceConfirmation(info, ReplaceToken(7, listOf(1L))))

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the card shows what Apply rewrites, the note once the calendar changed, or that it couldn't read it`() {
        val line = applyRewritesText(info, "Alex Rivera")
        runComposeUiTest {
            var shown: ReplaceRead? by mutableStateOf(null)
            setContent { RunningCoachTheme(ThemeMode.DARK) { ApplyRewrites(shown, "Alex Rivera") } }

            onNodeWithText(line).assertDoesNotExist()
            onNodeWithText(REPLACE_UNREAD).assertDoesNotExist()

            shown = read
            waitForIdle()
            onNodeWithText(line).assertExists()
            onNodeWithText(CALENDAR_CHANGED).assertDoesNotExist()

            shown = read.copy(changed = true)
            waitForIdle()
            onNodeWithText(line).assertExists()
            onNodeWithText(CALENDAR_CHANGED).assertExists()

            shown = ReplaceRead(OWNER, null)
            waitForIdle()
            onNodeWithText(REPLACE_UNREAD).assertExists()
            onNodeWithText(line).assertDoesNotExist()
        }
    }

    private companion object {
        const val OWNER = "i1"
    }
}
