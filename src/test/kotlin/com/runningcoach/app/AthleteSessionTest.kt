package com.runningcoach.app

import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.testClient
import com.runningcoach.ui.ConnectHolder
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AthleteSessionTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val chicago = ZoneId.of("America/Chicago")

    // 2027-03-03 23:30 in Chicago is already 2027-03-04 in Auckland.
    private val clock = Clock.fixed(ZonedDateTime.of(2027, 3, 3, 23, 30, 0, 0, chicago).toInstant(), chicago)

    private fun services() =
        AppServices({
            server.engine
        }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {})

    private fun session(vararg coached: String) = AthleteSession(testClient(server), OWNER, listOf(OWNER, *coached), services())

    @Test
    fun `AC 76 the switcher lists the owner then every coached id with none repeated`() =
        runTest {
            listOf(OWNER, COACHED, OTHER).forEach { server.onJson(HttpMethod.Get, "/athlete/$it", body = """{"id":"$it"}""") }
            val holder = ConnectHolder(services(), this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(OWNER)
            holder.onCoachedIds("$COACHED, $OTHER $COACHED,$OWNER")

            holder.save().join()

            val session = assertNotNull(holder.state.value.session)
            assertEquals(listOf(OWNER, COACHED, OTHER), session.athleteIds)
            session.close()
        }

    @Test
    fun `AC 77 after selecting a coached athlete every athlete-scoped GET path carries the coached id`() =
        runTest {
            val base = "/athlete/$COACHED"
            server.onJson(HttpMethod.Get, base, body = """{"id":"$COACHED"}""")
            server.onJson(HttpMethod.Get, "$base/training-plan", body = """{"timezone":"Pacific/Auckland"}""")
            server.onJson(
                HttpMethod.Get,
                "$base/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run"}]""",
            )
            server.onJson(HttpMethod.Get, "$base/activities/a1", body = """[{"id":"a1","icu_intervals":[]}]""")
            server.onJson(HttpMethod.Get, "$base/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "$base/events", body = "[]")
            val session = session(COACHED)
            val from = LocalDate.of(2027, 2, 1)
            val to = LocalDate.of(2027, 3, 3)

            session.select(COACHED)
            session.athlete()
            session.trainingPlan()
            session.today()
            session.activities(from, to, withIntervalsFor = setOf("a1"))
            session.wellness(from, to)
            session.events(from, to)

            val paths = server.requests.map { it.path }
            listOf(base, "$base/training-plan", "$base/activities", "$base/activities/a1", "$base/wellness", "$base/events")
                .forEach { assertTrue(it in paths, "missing GET $it in $paths") }
            assertTrue(paths.all { it == base || it.startsWith("$base/") }, "$paths")
            session.close()
        }

    @Test
    fun `AC 79 today is the date in the training-plan timezone`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"Pacific/Auckland"}""")
            val session = session()

            assertEquals(LocalDate.of(2027, 3, 4), session.today())
            assertEquals(LocalDate.of(2027, 3, 4), todayFor("Pacific/Auckland", clock))
            session.close()
        }

    @Test
    fun `AC 79 an absent or invalid timezone falls back to the system clock zone`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            val session = session()

            assertEquals(LocalDate.of(2027, 3, 3), session.today())
            assertEquals(LocalDate.of(2027, 3, 3), todayFor(null, clock))
            assertEquals(LocalDate.of(2027, 3, 3), todayFor("Not/AZone", clock))
            assertEquals(LocalDate.of(2027, 3, 3), todayFor("", clock))
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
    }
}
