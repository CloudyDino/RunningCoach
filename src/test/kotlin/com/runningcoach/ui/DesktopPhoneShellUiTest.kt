package com.runningcoach.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The desktop app's own shell in a phone-sized window (360×640): the same shared phone frame and Calendar agenda as the
 * browser's, chosen by the window's class and not by the platform. The desktop's minimum window never gets this narrow
 * today, but nothing ties these layouts to the web.
 */
@OptIn(ExperimentalTestApi::class)
class DesktopPhoneShellUiTest {
    @TempDir
    lateinit var dir: Path

    private val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun ComposeUiTest.awaitText(text: String) =
        waitUntil(timeoutMillis = TIMEOUT_MS) {
            onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

    @Test
    fun `the desktop shell at phone size has the bottom bar, the avatar sheet and the Calendar agenda`() {
        val calendar = MoveCalendar(dir)
        calendar.store.update { it.copy(ownerAthleteId = OWNER) }
        val secrets = InMemorySecretStore().apply { entries[API_KEY_ACCOUNT] = TEST_API_KEY }
        val services = AppServices({ calendar.server.engine }, secrets, calendar.store, calendar.clock, {}, {})
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            setContent { App(services, AppTab.CALENDAR) }

            waitUntil(timeoutMillis = TIMEOUT_MS) { onAllNodes(tab).fetchSemanticsNodes().size == PhoneTabs.size }
            assertTrue(onAllNodes(tab and hasText(AppTab.SETTINGS.title)).fetchSemanticsNodes().isEmpty(), "Settings is not a tab")
            onNode(tab and hasText(AppTab.CALENDAR.title)).assertIsSelected()
            val bar = onAllNodes(tab).fetchSemanticsNodes()
            assertTrue(bar.all { it.boundsInRoot.bottom >= (HEIGHT - 1) * density.density - 1 }, "the tabs form a bar at the bottom")

            // The agenda: each week's header, then its days one by one, with no month grid's weekday heads.
            awaitText("1–7 MAR")
            assertTrue(onAllNodes(hasText("WED"), useUnmergedTree = true).fetchSemanticsNodes().size > 1, "a row per day")

            onNodeWithContentDescription(AVATAR_LABEL).performClick()
            listOf(AppTab.SETTINGS.title, "Time off").forEach { awaitText(it) }
            // The desktop app is installed, so the sheet offers no download.
            assertEquals(0, onAllNodes(hasText(DOWNLOAD_LABEL)).fetchSemanticsNodes().size)
            onNode(hasText(AppTab.SETTINGS.title) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .performClick()
            awaitText("Time off and injuries")
            onNode(hasText("Time off and injuries", substring = true)).assertIsDisplayed()
        }
    }

    private companion object {
        const val WIDTH = 360
        const val HEIGHT = 640
        const val TIMEOUT_MS = 30_000L
    }
}
