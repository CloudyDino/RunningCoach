package com.runningcoach.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset

/**
 * The drawer's preview of a calendar workout's move in Compose (DOMAIN "Moving and deleting calendar workouts"): its week
 * lines read in the athlete's unit, as the app provides it. Synthetic athletes only.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarLooseUiTest {
    @TempDir
    lateinit var dir: Path

    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val tuesday = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)

    @Test
    fun `T4 the preview's week lines read in kilometres or miles as the athlete's unit says`() {
        preview(Units.KILOMETRES, "Week of Mon 8 Mar: 8.0 km → 0.0 km", "Week of Mon 15 Mar: 0.0 km → 8.0 km")
        preview(Units.MILES, "Week of Mon 8 Mar: 5.0 mi → 0.0 mi", "Week of Mon 15 Mar: 0.0 mi → 5.0 mi")
    }

    /** The docked drawer in [units] showing the 8 km loose run's move a week on, with each of [lines]. */
    private fun preview(
        units: Units,
        vararg lines: String,
    ) {
        val server = FakeIntervalsServer()
        val calendar = LooseCalendar(server, OWNER, today)
        calendar.event.distanceM = 8000.0
        val store = PreferencesStore(Files.createTempDirectory(dir, units.name).resolve("preferences.json"))
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to calendar.settings)) }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, calendarWorkoutEdits = true)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = CalendarHolder(session, scope)
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } }
                    holder.select(
                        holder.state.value.weeks
                            .flatMap { w -> w.days.flatMap { it.entries } }
                            .single { it.event?.id == LooseCalendar.EVENT_ID },
                    )
                    holder.state.first { it.loose?.status != null }
                    holder.chooseLooseDate(tuesday.plusWeeks(1))?.join()
                }
            }
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalWindowWidth provides WIDTH.dp, LocalUnits provides units) {
                        RunningCoachTheme(ThemeMode.DARK) { CalendarScreen(holder) }
                    }
                }
                waitForIdle()
                lines.forEach { onNodeWithText(it).assertExists(it) }
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private companion object {
        const val OWNER = "i10"
        const val WIDTH = 1440
        const val TIMEOUT_MS = 10_000L
    }
}
