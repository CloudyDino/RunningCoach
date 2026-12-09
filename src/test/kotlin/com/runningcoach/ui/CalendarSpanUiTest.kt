package com.runningcoach.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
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

/**
 * A Limited span's cap as the calendar shows it (SPEC AC 22): a day cell cuts the bar's label short, so the span's
 * detail names its availability and hovering the bar shows the whole label.
 */
class CalendarSpanUiTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a Limited span's detail names its cap and hovering its bar shows the whole label`() {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
        val store = PreferencesStore(dir.resolve("preferences.json"))
        val away = AwayPeriodRecord("2027-03-09", "2027-03-11", "LIMITED", maxMinutes = 30, note = "Conference")
        store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(awayPeriods = listOf(away)))))
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {})
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testCalendarHolder(session, scope)
            val loaded = runBlocking { holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.spans.isNotEmpty() } } } }
            val label = "Away · Conference · Limited ≤ 30 min"
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides 960.dp) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
                    }
                }
                waitForIdle()
                // The bar carries its label on its first day only; nothing else on the screen names the cap yet.
                onAllNodesWithText(label).assertCountEquals(1)
                onNodeWithText(AVAILABILITY).assertDoesNotExist()

                onAllNodesWithText(label).onFirst().performMouseInput { moveTo(center) }
                mainClock.advanceTimeBy(TOOLTIP_WAIT_MS)
                waitForIdle()

                onAllNodesWithText(label).assertCountEquals(2)

                holder.select(CalendarSelection.Span(loaded.weeks.flatMap { w -> w.days.flatMap { it.spans } }.first()))
                waitForIdle()

                onNodeWithText(AVAILABILITY).assertExists()
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private companion object {
        const val OWNER = "i900001"

        /** The detail's availability line for a Limited span capped at 30 minutes. */
        const val AVAILABILITY = "Limited · ≤ 30 min"

        /** Past the tooltip's 400 ms delay. */
        const val TOOLTIP_WAIT_MS = 1_000L
    }
}
