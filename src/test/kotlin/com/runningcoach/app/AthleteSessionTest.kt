package com.runningcoach.app

import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.testClient
import com.runningcoach.ui.ConnectHolder
import com.runningcoach.ui.DashboardHolder
import io.ktor.http.HttpMethod
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun `shared athlete dates match Java clocks across zones and transitions`() {
        val instants =
            listOf(
                java.time.Instant.parse("2026-03-08T06:59:59Z"),
                java.time.Instant.parse("2026-03-08T07:00:00Z"),
                java.time.Instant.parse("2026-11-01T06:00:00Z"),
            )
        val zones = listOf("UTC", "America/New_York", "Pacific/Auckland", "+05:30", null, "Not/AZone", "")
        for (instant in instants) {
            val fixed = Clock.fixed(instant, chicago)
            for (name in zones) {
                val zone =
                    try {
                        name?.let(ZoneId::of) ?: chicago
                    } catch (e: java.time.DateTimeException) {
                        chicago
                    }
                assertEquals(LocalDate.now(fixed.withZone(zone)), todayFor(name, fixed), "$instant $name")
            }
        }
    }

    @Test
    fun `AC 76 the switcher lists the owner then every coached id with none repeated`() =
        runTest {
            listOf(OWNER, COACHED, OTHER).forEach { server.onJson(HttpMethod.Get, "/athlete/$it", body = """{"id":"$it"}""") }
            val services = services()
            services.prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED, OTHER, COACHED, OWNER)))
            val holder = ConnectHolder(services, this)
            holder.onApiKey(TEST_API_KEY)
            holder.onOwnId(OWNER)

            holder.save().join()

            val session = assertNotNull(holder.state.value.session)
            assertEquals(listOf(OWNER, COACHED, OTHER), session.athleteIds)
            session.close()
        }

    @Test
    fun `AC 76 a restored connection lists the owner then the saved coached ids with none repeated`() =
        runTest {
            val services = services()
            services.prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED, OWNER, OTHER, COACHED)))
            services.secretStore.write(API_KEY_ACCOUNT, TEST_API_KEY)
            val holder = ConnectHolder(services, this)

            holder.restore().join()

            val session = assertNotNull(holder.state.value.session)
            assertEquals(listOf(OWNER, COACHED, OTHER), session.athleteIds)
            assertEquals(OWNER, session.selectedAthleteId.value)
            session.close()
        }

    @Test
    fun `AC 76 a session rejects an id list that repeats an id or does not start with the owner`() {
        val repeated = assertFailsWith<IllegalArgumentException> { session(COACHED, COACHED) }
        assertTrue("repeat" in repeated.message.orEmpty(), repeated.message)
        assertFailsWith<IllegalArgumentException> {
            AthleteSession(testClient(server), OWNER, listOf(COACHED, OWNER), services())
        }
        val session = session(COACHED)
        assertFailsWith<IllegalArgumentException> { session.select(OTHER) }
        assertEquals(OWNER, session.selectedAthleteId.value)
        session.close()
    }

    @Test
    fun `AC 77 the dashboard reloads with the coached id after the athlete is switched`() =
        runTest {
            listOf(OWNER, COACHED).forEach { id ->
                server.onJson(HttpMethod.Get, "/athlete/$id/training-plan", body = "{}")
                server.onJson(HttpMethod.Get, "/athlete/$id/wellness", body = "[]")
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/events", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$COACHED/activities",
                body = """[{"id":"c1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":5000}]""",
            )
            val session = session(COACHED)
            val holder = DashboardHolder(session, backgroundScope)
            holder.refresh().join()
            val ownerRequests = server.requests.size

            session.select(COACHED)
            // Loading clears only after the plan context's events read, the last request of the reload.
            val reloaded = holder.state.first { it.recent.isNotEmpty() && !it.loading }

            assertEquals(listOf("c1"), reloaded.recent.map { it.id })
            assertNull(reloaded.error)
            val after = server.requests.drop(ownerRequests).map { it.path }
            // The plan context's events read is athlete-scoped too; the applied plan "{}" has no folder to read.
            assertEquals(
                setOf(
                    "/athlete/$COACHED",
                    "/athlete/$COACHED/training-plan",
                    "/athlete/$COACHED/activities",
                    "/athlete/$COACHED/wellness",
                    "/athlete/$COACHED/events",
                ),
                after.toSet(),
            )
            session.close()
        }

    @Test
    fun `desktop refuses to write a library folder without an athlete id`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"name":"Unowned","type":"FOLDER"}]""",
            )
            val session = session()

            val folders = session.ownerFolders()
            assertNull(folders.single().athleteId)
            assertNull(session.sharedPlanRead(7, OWNER))
            assertTrue(server.requests.none { it.path.endsWith("/workouts") })

            session.close()
        }

    @Test
    fun `analysis injury-event reads use the requested athlete instead of the selected athlete`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":11,"category":"INJURED","start_date_local":"2027-03-02T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$COACHED/events",
                body = """[{"id":22,"category":"SICK","start_date_local":"2027-03-02T00:00:00"}]""",
            )
            val session = session(COACHED)
            val from = kotlinx.datetime.LocalDate(2027, 3, 1)
            val to = kotlinx.datetime.LocalDate(2027, 3, 4)
            try {
                session.select(COACHED)
                assertEquals(listOf(11L), session.analysisInjuryEvents(from, to, OWNER).map { it.id })
                assertEquals(listOf(22L), session.analysisInjuryEvents(from, to, COACHED).map { it.id })
                session.select(OWNER)
                assertEquals(listOf(22L), session.analysisInjuryEvents(from, to, COACHED).map { it.id })
                assertEquals(
                    listOf("/athlete/$OWNER/events", "/athlete/$COACHED/events", "/athlete/$COACHED/events"),
                    server.requests.map { it.path },
                )
            } finally {
                session.close()
            }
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
            session.reads.activities(from.toKotlinLocalDate(), to.toKotlinLocalDate(), withIntervalsFor = setOf("a1"))
            session.reads.wellness(from.toKotlinLocalDate(), to.toKotlinLocalDate())
            session.reads.events(from.toKotlinLocalDate(), to.toKotlinLocalDate())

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

            assertEquals(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), session.today())
            assertEquals(LocalDate.of(2027, 3, 4), todayFor("Pacific/Auckland", clock))
            session.close()
        }

    @Test
    fun `profile timezone takes precedence over system timezone when the plan has none`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":null}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER","timezone":"Pacific/Auckland"}""")
            val session = session()
            val plan = session.trainingPlan()

            assertEquals(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), session.today(plan))
            assertEquals(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), session.athleteToday(plan))
            assertEquals(LocalDate.of(2027, 3, 4).toKotlinLocalDate(), session.today())
            session.close()
        }

    @Test
    fun `AC 79 an absent or invalid timezone falls back to the system clock zone`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            val session = session()

            assertEquals(LocalDate.of(2027, 3, 3).toKotlinLocalDate(), session.today())
            assertEquals(LocalDate.of(2027, 3, 3), todayFor(null, clock))
            assertEquals(LocalDate.of(2027, 3, 3), todayFor("Not/AZone", clock))
            assertEquals(LocalDate.of(2027, 3, 3), todayFor("", clock))
            session.close()
        }

    @Test
    fun `replacing the coached athletes keeps the owner first and moves a removed selection back to the owner`() =
        runTest {
            val services = services()
            services.prefs.save(AppPreferences(ownerAthleteId = OWNER, coachedAthleteIds = listOf(COACHED)))
            services.secretStore.write(API_KEY_ACCOUNT, TEST_API_KEY)
            val holder = ConnectHolder(services, this)
            holder.restore().join()
            val session = assertNotNull(holder.state.value.session)
            session.select(COACHED)

            session.setCoached(listOf(OTHER, OWNER, OTHER))

            assertEquals(listOf(OWNER, OTHER), session.athleteIds)
            assertEquals(listOf(OWNER, OTHER), session.athletes.value)
            assertEquals(OWNER, session.selectedAthleteId.value)
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
    }
}
