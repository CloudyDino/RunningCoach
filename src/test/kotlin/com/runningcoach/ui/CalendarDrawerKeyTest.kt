package com.runningcoach.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Esc on the calendar's overlaid drawer, sent as a key press to the screen (SPEC AC 112). */
class CalendarDrawerKeyTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `only Esc going down closes the drawer`() {
        assertTrue(dismissesDrawer(Key.Escape, KeyEventType.KeyDown))
        assertFalse(dismissesDrawer(Key.Escape, KeyEventType.KeyUp))
        assertFalse(dismissesDrawer(Key.Enter, KeyEventType.KeyDown))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `Esc on the overlaid drawer clears the calendar selection (SPEC AC 112)`() {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":8,"athlete_id":"$OWNER","name":"Monday plan","start_date_local":"2027-03-01T00:00:00"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = """[{"id":81,"folder_id":8,"day":3,"name":"Easy"}]""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/events",
            body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","plan_workout_id":81}]""",
        )
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {})
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val loaded =
                runBlocking {
                    holder.state.first { s ->
                        !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } }
                    }
                }
            holder.select(loaded.weeks.flatMap { w -> w.days.flatMap { it.entries } }.single())
            runComposeUiTest {
                setContent {
                    // Below the Wide width the drawer overlays the grid.
                    CompositionLocalProvider(LocalWindowWidth provides 960.dp) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
                    }
                }
                waitForIdle()
                assertNotNull(holder.state.value.selection)

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()

                assertNull(holder.state.value.selection)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private companion object {
        const val OWNER = "i900001"
    }
}
