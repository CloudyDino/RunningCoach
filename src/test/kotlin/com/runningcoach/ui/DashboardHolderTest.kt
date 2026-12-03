package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.Zone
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

    @Test
    fun `the dashboard reads the applied plan around today for this week, the next days and the planned weeks`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan":{"id":7,"name":"Synthetic plan"}}""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":8000,"paired_event_id":501}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body =
                    """[{"id":71,"folder_id":7,"day":0,"name":"Easy","workout_doc":{"steps":""" +
                        """[{"text":"easy","distance":8000,"pace":{"start":530,"end":580,"units":"secs/mi"}}]}}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":501,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy","plan_workout_id":71},
                     {"id":502,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Easy","plan_workout_id":71},
                     {"id":503,"category":"WORKOUT","start_date_local":"2027-03-09T00:00:00","name":"Easy","plan_workout_id":71}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNull(state.error)
            val plan = assertNotNull(state.plan)
            assertEquals("Synthetic plan", plan.planName)
            assertEquals(2, plan.plannedThisWeek)
            assertEquals(1, plan.doneThisWeek)
            assertEquals(listOf(LocalDate.of(2027, 3, 4), LocalDate.of(2027, 3, 9)), plan.upcoming.map { it.date })
            assertEquals(LocalDate.of(2027, 3, 8) to 8000.0, plan.plannedWeeks.first())
            assertEquals(PLANNED_WEEKS_AHEAD, plan.plannedWeeks.size)
            assertEquals(PaceBand(530.0, 580.0), plan.paces[Zone.E])
            val events = server.requests.last { it.path == "/athlete/$OWNER/events" }.query
            // A year before this week's Monday, so a span begun earlier is seen.
            assertEquals("2026-03-01", events["oldest"])
            assertEquals("2027-04-04", events["newest"])
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `a plan that cannot be read leaves the plan context empty without failing the dashboard`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.Forbidden, "{}")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertNull(holder.state.value.error)
            assertNull(holder.state.value.plan)
            assertTrue(holder.state.value.planUnavailable)
            assertEquals(LocalDate.of(2027, 3, 3), holder.state.value.today)
            session.close()
        }

    @Test
    fun `with no plan applied the context is still read, says so, and counts only workouts as planned runs`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":601,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Hand-made tempo"},
                     {"id":602,"category":"NOTE","start_date_local":"2027-03-04T00:00:00","name":"Physio"},
                     {"id":603,"category":"SICK","start_date_local":"2027-03-02T00:00:00","name":"Cold"}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertFalse(state.planUnavailable)
            val plan = assertNotNull(state.plan)
            assertNull(plan.planId)
            assertEquals(1, plan.plannedThisWeek)
            assertEquals(listOf(601L), plan.upcoming.map { it.event?.id })
            // Yesterday's one-day SICK event no longer covers today.
            assertNull(plan.activeSpan)
            assertTrue(server.requests.none { it.path.endsWith("/workouts") })
            session.close()
        }

    @Test
    fun `an INJURED span covering today, begun before this week, leads the week line over a SICK one (§0b AC 39)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            // The SICK span is listed first and began first; of the two INJURED spans the later one to start leads.
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":702,"category":"SICK","start_date_local":"2027-02-20T00:00:00",
                      "end_date_local":"2027-03-06T00:00:00","name":"Cold"},
                     {"id":701,"category":"INJURED","start_date_local":"2027-02-22T00:00:00",
                      "end_date_local":"2027-03-06T00:00:00","name":"Calf strain"},
                     {"id":704,"category":"INJURED","start_date_local":"2027-02-24T00:00:00",
                      "end_date_local":"2027-03-05T00:00:00","name":"Achilles"},
                     {"id":703,"category":"INJURED","start_date_local":"2027-02-26T00:00:00",
                      "end_date_local":"2027-03-03T00:00:00","name":"Old knee"}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertEquals(704L, state.plan?.activeSpan?.eventId)
            assertEquals("Injured since Wed 24 Feb. No runs yet this week.", state.weekProgress.sentence(Units.MILES))
            session.close()
        }

    @Test
    fun `a SICK event for today alone, with no end date, leads the week line (§0b AC 39)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":705,"category":"SICK","start_date_local":"2027-03-03T00:00:00","name":"Cold"}]""",
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertEquals("Sick since Wed 3 Mar. No runs yet this week.", state.weekProgress.sentence(Units.MILES))
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
    }
}
