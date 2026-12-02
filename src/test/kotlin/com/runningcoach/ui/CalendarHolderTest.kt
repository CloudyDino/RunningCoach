package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.EventState
import com.runningcoach.domain.FolderCalendar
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
import java.time.YearMonth
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)

    private fun session(vararg coached: String) =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER, *coached),
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {}),
        )

    private fun ownerFolders() {
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body =
                """
                [{"id":7,"name":"Wednesday plan","start_date_local":"2027-03-03T00:00:00"},
                 {"id":8,"name":"Monday plan","start_date_local":"2027-03-01T00:00:00"},
                 {"id":9,"name":"Other Monday plan","start_date_local":"2027-03-01T00:00:00"}]
                """.trimIndent(),
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = """[{"id":81,"folder_id":8,"day":0,"name":"Easy"}]""")
    }

    @Test
    fun `AC 80 the calendar exposes the applied plan id and a Wednesday-start folder is misaligned`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            ownerFolders()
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

    @Test
    fun `switching athlete reloads the calendar on the new athlete's applied plan`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            listOf(OWNER, COACHED).forEach { id ->
                server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = "[]")
                server.onJson(HttpMethod.Get, "/athlete/$id/events", body = "[]")
            }
            val session = session(COACHED)
            val holder = CalendarHolder(session, backgroundScope)
            holder.refresh().join()
            holder.selectFolder(9).join()
            val ownerRequests = server.requests.size

            session.select(COACHED)
            val reloaded = holder.state.first { it.appliedPlanId == 8L && !it.loading }

            assertNull(reloaded.error)
            assertEquals(8L, reloaded.selectedFolderId)
            val athletePaths =
                server.requests
                    .drop(ownerRequests)
                    .map { it.path }
                    .filterNot { it.startsWith("/athlete/$OWNER/") }
            assertEquals(
                setOf("/athlete/$COACHED/training-plan", "/athlete/$COACHED/activities", "/athlete/$COACHED/events"),
                athletePaths.toSet(),
            )
            session.close()
        }

    @Test
    fun `a failed reload after an athlete switch shows none of the previous athlete's calendar`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", HttpStatusCode.Forbidden, "{}")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            val session = session(COACHED)
            val holder = CalendarHolder(session, backgroundScope)
            holder.refresh().join()
            assertEquals(1, holder.state.value.events.size)

            session.select(COACHED)
            val failed = holder.state.first { it.error != null }

            assertNull(failed.appliedPlanId)
            assertNull(failed.selectedFolderId)
            assertNull(failed.calendar)
            assertTrue(failed.events.isEmpty())
            assertEquals(3, failed.folders.size)
            session.close()
        }

    @Test
    fun `an activity run after the last planned date still completes its paired workout`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","paired_event_id":501}]""",
            )
            val session = session()
            val holder = CalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val query = server.requests.last { it.path == "/athlete/$OWNER/activities" }.query
            assertEquals("2027-03-01", query["oldest"])
            assertEquals("2027-03-03", query["newest"])
            assertEquals(
                listOf(EventState.COMPLETED),
                holder.state.value.events
                    .map { it.state },
            )
            session.close()
        }

    @Test
    fun `the month grid reads the events and runs over its weeks and steps between months`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Easy","plan_workout_id":81}]""",
            )
            val session = session()
            val holder = CalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val march = holder.state.value
            assertEquals(YearMonth.of(2027, 3), march.month)
            assertEquals(5, march.weeks.size)
            val chip =
                march.weeks
                    .first()
                    .days
                    .first()
                    .entries
                    .single()
            assertEquals(EntryState.MISSED, chip.state)
            assertEquals(81L, chip.workout?.id)
            assertTrue(
                server.requests.any {
                    it.path == "/athlete/$OWNER/events" &&
                        it.query["oldest"] == "2027-03-01" &&
                        it.query["newest"] == "2027-04-04"
                },
            )

            holder.stepMonth(1).join()

            assertEquals(YearMonth.of(2027, 4), holder.state.value.month)
            assertTrue(
                server.requests.any {
                    it.path == "/athlete/$OWNER/events" &&
                        it.query["oldest"] == "2027-03-29" &&
                        it.query["newest"] == "2027-05-02"
                },
            )
            // A month that starts after today has no runs to read.
            assertTrue(server.requests.none { it.path == "/athlete/$OWNER/activities" && it.query["oldest"] == "2027-03-29" })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
    }
}
