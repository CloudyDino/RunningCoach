package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)
    private val today = LocalDate.of(2027, 3, 3)

    private fun session(vararg coached: String) =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER, *coached),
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
    fun `a failed reload after an athlete switch shows none of the previous athlete's data`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":5000}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", HttpStatusCode.Forbidden, "{}")
            val session = session(COACHED)
            val holder = DashboardHolder(session, backgroundScope)
            holder.refresh().join()
            assertEquals(
                listOf("a1"),
                holder.state.value.recent
                    .map { it.id },
            )

            session.select(COACHED)
            val failed = holder.state.first { it.error != null }

            assertTrue(failed.recent.isEmpty())
            assertTrue(failed.weeks.isEmpty())
            assertTrue(failed.wellness.isEmpty())
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
    }
}
