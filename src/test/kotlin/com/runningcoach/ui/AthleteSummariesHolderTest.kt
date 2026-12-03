package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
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
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AthleteSummariesHolderTest {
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
            val holder = AthleteSummariesHolder(session, backgroundScope, MutableStateFlow(mapOf(COACHED to 1)))

            holder.load().join()
            val summaries = holder.summaries.first { it.size == 3 }

            // The selected owner's week is read as every other athlete's is.
            assertEquals(AthleteSummary("Missed 1 of 2 · 0 done", flagged = true, missedRuns = true), summaries[OWNER])
            assertEquals(AthleteSummary("No plan applied", flagged = true), summaries[COACHED])
            assertEquals(AthleteSummary("On track · 1 of 1", flagged = false), summaries[OTHER])
            assertNull(summaries[FAILING])
            assertTrue(othersFlagged(summaries, OTHER))
            val week = server.requests.last { it.path == "/athlete/$OTHER/events" }.query
            assertEquals("2027-03-01", week["oldest"])
            assertEquals("2027-03-07", week["newest"])
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `an athlete removed from the list loses their summary, so their flag no longer reaches the trigger`() =
        runTest {
            weeks()
            val session = session(COACHED, OTHER)
            val holder = AthleteSummariesHolder(session, backgroundScope, MutableStateFlow(mapOf(COACHED to 1)))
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

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
        const val FAILING = "i900004"
    }
}
