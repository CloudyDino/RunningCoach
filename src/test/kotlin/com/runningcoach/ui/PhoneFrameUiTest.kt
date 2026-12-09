package com.runningcoach.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.components.Input
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The phone frame at 360×640 (PLAN phase 2): a bottom bar of four tabs switches pages, and the athlete avatar in each
 * page's top bar opens the athlete sheet, the only way to Settings, with the links and connection status the desktop's
 * footer holds.
 */
@OptIn(ExperimentalTestApi::class)
class PhoneFrameUiTest {
    private val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun ComposeUiTest.phoneShell(
        onSettings: () -> Unit = {},
        onSelect: (String) -> Unit = {},
        shell: @Composable (@Composable () -> Unit) -> Unit = { it() },
        body: @Composable (AppTab) -> Unit = { Text("Body of ${it.title}") },
    ) = setContent {
        RunningCoachTheme(ThemeMode.DARK) {
            val size = DpSize(WIDTH.dp, HEIGHT.dp)
            CompositionLocalProvider(LocalWindowSize provides size, LocalWindowWidth provides size.width) {
                var shown by remember { mutableStateOf(AppTab.DASHBOARD) }
                shell {
                    PhoneFrame(
                        WindowClass.of(size),
                        shown,
                        {
                            if (it == AppTab.SETTINGS) onSettings()
                            shown = it
                        },
                        SUGGESTIONS,
                        listOf(
                            SheetAthlete("i1", "Alex Rivera", "You · 1 of 5 runs this week", attention = false, flag = false),
                            SheetAthlete("i2", "Jordan Kim", "2 missed this week", attention = true, flag = true),
                        ),
                        "i1",
                        SheetStatus(ConnectionStatus.CONNECTED, null),
                        enabled = true,
                        onSheetOpen = {},
                        onSelectAthlete = onSelect,
                        links = FrameLinks({}, {}),
                        note = null,
                    ) { Page(shown.title, context = "Alex Rivera") { body(shown) } }
                }
            }
        }
    }

    @Test
    fun `the bottom bar holds four tabs and switches the page, with no Settings tab and nothing of the rail`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            phoneShell()

            val tabs = onAllNodes(tab).fetchSemanticsNodes()
            assertEquals(PhoneTabs.size, tabs.size, "four tabs")
            assertTrue(onAllNodes(tab and hasText("Settings")).fetchSemanticsNodes().isEmpty(), "Settings is not a tab")
            onNode(tab and hasText("Dashboard")).assertIsSelected()
            tabs.forEach { assertTrue(it.boundsInRoot.height >= MIN_BAR * density.density, "each tab is at least 56 dp tall") }
            assertTrue(tabs.all { it.boundsInRoot.bottom >= (HEIGHT - 1) * density.density - 1 }, "the bar sits at the bottom")

            onNode(tab and hasText("Calendar")).performClick()
            onNodeWithText("Body of Calendar").assertIsDisplayed()
            onNode(tab and hasText("Calendar")).assertIsSelected()
            onNode(tab and hasText("Suggestions")).performClick()
            onNodeWithText("Body of Suggestions").assertIsDisplayed()
        }

    @Test
    fun `the avatar opens the athlete sheet, which lists Settings, the footer's links and the connection, and leads to Settings`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            var settings = 0
            phoneShell(onSettings = { settings++ })

            onNodeWithContentDescription(AVATAR_LABEL).performClick()
            listOf("Jordan Kim", "Settings", "Time off", DOWNLOAD_LABEL, PRIVACY_LABEL, "Connected to intervals.icu").forEach {
                onNodeWithText(it).assertIsDisplayed()
            }
            onNodeWithText("Settings").performClick()
            assertEquals(1, settings)
            assertTrue(onAllNodes(hasText("Jordan Kim")).fetchSemanticsNodes().isEmpty(), "the sheet closes")
        }

    @Test
    fun `choosing another athlete in the sheet switches to them and closes it`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            val chosen = mutableListOf<String>()
            phoneShell(onSelect = { chosen += it })

            onNodeWithContentDescription(AVATAR_LABEL).performClick()
            onNodeWithText("Jordan Kim").performClick()
            assertEquals(listOf("i2"), chosen)
            assertTrue(onAllNodes(hasText("Settings")).fetchSemanticsNodes().isEmpty(), "the sheet closes")
        }

    @Test
    fun `typing T into a field in the phone frame keeps the desktop's single-key shortcuts quiet`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            // As the desktop app's shell: its own count of focused fields, read by its key handler for the Calendar's T.
            val shellFocus = TextFocus()
            val keys = mutableListOf<Shortcut?>()
            phoneShell(
                shell = { frame ->
                    CompositionLocalProvider(LocalTextFocus provides shellFocus) {
                        val handler =
                            Modifier.onPreviewKeyEvent {
                                if (it.type == KeyEventType.KeyDown) keys += shortcutFor(it.toPress(), AppTab.CALENDAR, shellFocus.focused)
                                false
                            }
                        Box(Modifier.fillMaxSize().then(handler)) { frame() }
                    }
                },
                body = {
                    var text by remember { mutableStateOf("") }
                    Input(text, { text = it }, Modifier.testTag(FIELD))
                },
            )

            onNodeWithTag(FIELD).performClick()
            waitForIdle()
            onNodeWithTag(FIELD).performKeyInput { pressKey(Key.T) }
            waitForIdle()
            assertTrue(keys.isNotEmpty(), "the shell's handler saw the key")
            assertTrue(Shortcut.Today !in keys, "T typed into the field is not the Today shortcut")
            assertTrue(shellFocus.focused, "the shell hears of the frame's focused field")
        }

    @Test
    fun `the bottom bar gives way while a field has focus and is back once focus moves on`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            val shellFocus = TextFocus()
            phoneShell(
                shell = { frame -> CompositionLocalProvider(LocalTextFocus provides shellFocus) { frame() } },
                body = {
                    var text by remember { mutableStateOf("") }
                    Column {
                        Input(text, { text = it }, Modifier.testTag(FIELD))
                        Box(Modifier.size(BOX.dp).testTag(OTHER).focusable())
                    }
                },
            )

            onNodeWithTag(FIELD).performClick()
            waitForIdle()
            assertTrue(onAllNodes(tab).fetchSemanticsNodes().isEmpty(), "no bar while typing")
            onNodeWithTag(OTHER).requestFocus()
            waitForIdle()
            assertEquals(PhoneTabs.size, onAllNodes(tab).fetchSemanticsNodes().size, "the bar is back")
            assertFalse(shellFocus.focused, "the shell hears the field let go")
        }

    @Test
    fun `the keyboard shortening a window never makes it short, while a phone held sideways is`() {
        val upright = DpSize(WIDTH.dp, KEYBOARD_UP.dp)
        assertFalse(WindowClass.of(upright).short, "taller than wide")
        val unfolded = DpSize(UNFOLDED.dp, KEYBOARD_UP.dp)
        val withoutKeyboard = WindowClass.of(unfolded, keyboardResize = (KEYBOARD_DOWN - KEYBOARD_UP).dp)
        assertFalse(withoutKeyboard.short, "its height counted without the keyboard")
        assertTrue(WindowClass.of(unfolded).short)
        assertTrue(WindowClass.of(DpSize(SIDEWAYS_WIDTH.dp, SIDEWAYS_HEIGHT.dp)).short, "held sideways")
    }

    private companion object {
        const val FIELD = "field"
        const val OTHER = "other"
        const val BOX = 40
        const val UNFOLDED = 540
        const val KEYBOARD_DOWN = 740
        const val KEYBOARD_UP = 380
        const val SIDEWAYS_WIDTH = 844
        const val SIDEWAYS_HEIGHT = 390
        const val WIDTH = 360
        const val HEIGHT = 640
        const val SUGGESTIONS = 3
        const val MIN_BAR = 56
    }
}
