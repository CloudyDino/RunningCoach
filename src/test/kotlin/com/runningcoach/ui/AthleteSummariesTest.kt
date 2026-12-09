package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AthleteSummariesTest {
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

    /** The owner missed Monday's workout and has Thursday's to go; another athlete ran Tuesday's one workout. */
    private fun weeks() {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/events",
            body =
                """
                [{"id":801,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Easy"},
                 {"id":802,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Easy"}]
                """.trimIndent(),
        )
        server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = "{}")
        server.onJson(HttpMethod.Get, "/athlete/$OTHER/training-plan", body = """{"training_plan_id":9}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OTHER/activities",
            body = """[{"id":"o1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":5000,"paired_event_id":901}]""",
        )
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OTHER/events",
            body = """[{"id":901,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$FAILING/training-plan", HttpStatusCode.Forbidden, "{}")
    }

    @Test
    fun `the switcher summarises each athlete's week and flags missed runs and pending writable suggestions (SPEC AC 101, 102)`() =
        runTest {
            weeks()
            val session = session(COACHED, OTHER, FAILING)
            val holder = athleteSummaries(session, backgroundScope, MutableStateFlow(mapOf(COACHED to 1)), {})

            holder.load().join()
            val summaries = holder.summaries.first { it.size == 3 }

            // The selected owner's week is read as every other athlete's is.
            assertEquals(AthleteSummary("Missed 1 of 2 · 0 done", flagged = true, missedRuns = true), summaries[OWNER])
            assertEquals(AthleteSummary("No plan applied", flagged = true), summaries[COACHED])
            assertEquals(AthleteSummary("On track · 1 of 1", flagged = false), summaries[OTHER])
            assertNull(summaries[FAILING])
            assertTrue(othersFlagged(summaries, OTHER))
            // One read per athlete, from the span lookback before Monday through Sunday, as the Dashboard reads spans.
            assertEquals(1, server.requests.count { it.path == "/athlete/$OTHER/events" })
            val week = server.requests.last { it.path == "/athlete/$OTHER/events" }.query
            assertEquals("2026-03-01", week["oldest"])
            assertEquals("2027-03-07", week["newest"])
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `an illness that began before Monday excuses this week's days it covers in the switcher`() =
        runTest {
            // Sick Thu 25 Feb to Tue 2 Mar; plan 5, replaced by plan 7, had Mon and Tue workouts not run; plan 7's Thu
            // workout is to come. The server answers by start date, as intervals.icu does.
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            val sick = """{"id":800,"category":"SICK","start_date_local":"2027-02-25T00:00:00","end_date_local":"2027-03-03T00:00:00"}"""
            val events =
                listOf(
                    LocalDate.of(2027, 2, 25) to sick,
                    LocalDate.of(2027, 3, 1) to workoutEvent(801, "2027-03-01", 5),
                    LocalDate.of(2027, 3, 2) to workoutEvent(802, "2027-03-02", 5),
                    LocalDate.of(2027, 3, 4) to workoutEvent(803, "2027-03-04", 7),
                )
            server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                val range = LocalDate.parse(request.url.parameters["oldest"])..LocalDate.parse(request.url.parameters["newest"])
                respondJson(events.filter { it.first in range }.joinToString(",", "[", "]") { it.second })
            }
            val session = session()
            val holder = athleteSummaries(session, backgroundScope, MutableStateFlow(emptyMap()), {})

            holder.load().join()

            assertEquals(AthleteSummary("0 of 1 runs this week", flagged = false), holder.summaries.first { OWNER in it }.getValue(OWNER))
            assertEquals(1, server.requests.count { it.path == "/athlete/$OWNER/events" })
            session.close()
        }

    @Test
    fun `an athlete removed from the list loses their summary, so their flag no longer reaches the trigger`() =
        runTest {
            weeks()
            val session = session(COACHED, OTHER)
            val holder = athleteSummaries(session, backgroundScope, MutableStateFlow(mapOf(COACHED to 1)), {})
            holder.load().join()
            holder.summaries.first { it.size == 3 }
            // The selected owner sees the coached athlete's pending suggestion flag the trigger.
            assertTrue(othersFlagged(holder.summaries.value, OWNER))

            session.setCoached(listOf(OTHER))
            val left = holder.summaries.first { COACHED !in it }

            assertEquals(setOf(OWNER, OTHER), left.keys)
            assertFalse(othersFlagged(left, OWNER))
            holder.load().join()
            assertEquals(setOf(OWNER, OTHER), holder.summaries.value.keys)
            session.close()
        }

    private fun workoutEvent(
        id: Long,
        date: String,
        folder: Long,
    ) = """{"id":$id,"category":"WORKOUT","start_date_local":"${date}T00:00:00","name":"Easy","plan_folder_id":$folder}"""

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
        const val FAILING = "i900004"
    }
}
