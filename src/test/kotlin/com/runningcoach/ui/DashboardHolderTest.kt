package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)
    private val today = LocalDate.of(2027, 3, 3)

    private fun session() =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER),
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {}),
        )

    @Test
    fun `AC 78 the dashboard queries today minus 12 weeks through today and lists activities newest first`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """
                    [{"id":"a1","start_date_local":"2027-02-10T07:00:00","type":"Run","distance":8000},
                     {"id":"a3","start_date_local":"2027-03-02T18:00:00","type":"Run","distance":5000},
                     {"id":"a2","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":6000}]
                    """.trimIndent(),
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val query = server.requests.last { it.path == "/athlete/$OWNER/activities" }.query
            assertEquals(today.minusWeeks(12).toString(), query["oldest"])
            assertEquals("2026-12-09", query["oldest"])
            assertEquals(today.toString(), query["newest"])
            val state = holder.state.value
            assertNull(state.error)
            assertEquals(listOf("a3", "a2", "a1"), state.recent.map { it.id })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 80 the calendar exposes the applied plan id and a Wednesday-start folder is misaligned`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body =
                    """
                    [{"id":7,"name":"Wednesday plan","start_date_local":"2027-03-03T00:00:00"},
                     {"id":8,"name":"Monday plan","start_date_local":"2027-03-01T00:00:00"}]
                    """.trimIndent(),
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body = """[{"id":71,"folder_id":7,"day":0,"name":"Easy"},{"id":81,"folder_id":8,"day":0,"name":"Easy"}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session()
            val holder = CalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val applied = holder.state.value
            assertNull(applied.error)
            assertEquals(7L, applied.appliedPlanId)
            assertEquals(7L, applied.selectedFolderId)
            val misaligned = assertIs<FolderCalendar.Misaligned>(applied.calendar)
            assertTrue("WEDNESDAY" in misaligned.error, misaligned.error)

            holder.selectFolder(8).join()

            val monday = holder.state.value
            assertEquals(7L, monday.appliedPlanId)
            assertEquals(8L, monday.selectedFolderId)
            val aligned = assertIs<FolderCalendar.Aligned>(monday.calendar)
            assertEquals(listOf(LocalDate.of(2027, 3, 1)), aligned.dated.map { it.second })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
    }
}
