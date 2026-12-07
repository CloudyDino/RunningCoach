package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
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

/**
 * Settings → Time off and injuries (availability SPEC AC 59–75): the owner's span events on a synthetic intervals.icu
 * calendar, their away periods and injury reports, today Tue 8 Dec 2026.
 */
class TimeOffHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2026-12-08T08:00:00Z"), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    private val trip = AwayPeriodRecord("2026-12-07", "2026-12-08", "LIMITED", maxMinutes = 45, note = "Trip")
    private val calf = InjuryReportRecord("2026-12-07", "Calf")
    private val knee = InjuryReportRecord("2026-11-01", "Knee", resolvedOn = "2026-11-05")

    // The owner's events as intervals.icu holds them, and whether reading them fails.
    private val events =
        mutableListOf(
            """{"id":11,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00",""" +
                """"name":"Flu","description":"Fever","training_availability":"UNAVAILABLE"}""",
            """{"id":12,"category":"INJURED","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00",""" +
                """"name":"Injured","training_availability":"LIMITED","max_training_time":2700}""",
            """{"id":13,"category":"HOLIDAY","start_date_local":"2027-01-10T00:00:00","end_date_local":"2027-01-13T00:00:00",""" +
                """"name":"Lisbon","training_availability":"NORMAL"}""",
            // A workout, and a holiday further ahead than the list reads, are not listed.
            """{"id":14,"category":"WORKOUT","start_date_local":"2026-12-09T00:00:00","name":"Easy"}""",
            """{"id":15,"category":"HOLIDAY","start_date_local":"2029-06-01T00:00:00","name":"Far"}""",
        )
    private var failReads = false

    init {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
        server.on(HttpMethod.Get, "/athlete/$OWNER/events") {
            if (failReads) respondJson("{}", HttpStatusCode.Forbidden) else respondJson(events.joinToString(",", "[", "]"))
        }
        server.on(HttpMethod.Put, "/athlete/$OWNER/events/\\d+") { request ->
            val body = request.bodyText()
            events[0] = events[0].replace("\"Fever\"", "\"Better\"")
            respondJson(body.replaceFirst("{", """{"id":11,"""))
        }
        server.on(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+") {
            events.removeAt(0)
            respondJson("{}")
        }
    }

    /** How many times the holder told the other consumers of a change. */
    private var changes = 0

    private suspend fun TestScope.holder(
        away: List<AwayPeriodRecord> = listOf(trip),
        reports: List<InjuryReportRecord> = listOf(calf, knee),
    ): Pair<AthleteSession, TimeOffHolder> {
        store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(injuryReports = reports, awayPeriods = away))))
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val holder = TimeOffHolder(session, backgroundScope) { changes++ }
        testScheduler.runCurrent()
        holder.load().join()
        holder.away.load().join()
        return session to holder
    }

    private fun TimeOffHolder.rows() = timeOffRows(state.value.events, away.state.value.rows, state.value.reports)

    private fun stored() = store.load().settings(OWNER)

    @Test
    fun `AC 59 to 62 one list of span events in the window, away periods and injury reports, latest first, in type order`() =
        runTest {
            val (session, holder) = holder()

            assertEquals(
                listOf(
                    listOf("Holiday", "Sun 10 Jan 2027 – Tue 12 Jan 2027", "intervals.icu", "Available", null),
                    listOf("Injured", "Mon 7 Dec 2026", "intervals.icu", "Limited · ≤ 45 min", null),
                    listOf("Sick", "Mon 7 Dec 2026 – Wed 9 Dec 2026", "intervals.icu", "Unavailable", "Fever"),
                    listOf("Away", "Mon 7 Dec 2026 – Tue 8 Dec 2026", "This app", "Limited · ≤ 45 min", "Trip"),
                    listOf("Injury report", "Since Mon 7 Dec 2026", "This app", "Open", "Calf"),
                    listOf("Injury report", "Sun 1 Nov 2026 – Thu 5 Nov 2026", "This app", "Resolved Thu 5 Nov 2026", "Knee"),
                ),
                holder.rows().map { listOf(it.type, it.dates, it.source, it.status, it.note) },
            )
            assertNull(holder.state.value.eventsError)
            session.close()
        }

    @Test
    fun `AC 74 events that cannot be read leave the app's rows listed and say why`() =
        runTest {
            failReads = true
            val (session, holder) = holder()

            assertEquals(listOf("Away", "Injury report", "Injury report"), holder.rows().map { it.type })
            assertTrue(
                holder.state.value.eventsError
                    .orEmpty()
                    .startsWith(AvailabilityService.COULD_NOT_READ),
            )
            session.close()
        }

    @Test
    fun `OAuth revoked sign in guidance remains intact in time off`() =
        runTest {
            val server = FakeIntervalsServer()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", HttpStatusCode.Unauthorized, "{}")
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val client = IntervalsClient(server.engine, ApiCredentials("synthetic-token", true), IntervalsClient.BASE_URL, {}, {})
            val session = AthleteSession(client, OWNER, listOf(OWNER), services)
            val holder = TimeOffHolder(session, backgroundScope)
            holder.load().join()

            assertEquals(
                "Couldn't read intervals.icu: Your sign-in expired or was revoked. Disconnect in Settings → Account, then sign in again.",
                holder.state.value.eventsError,
            )
            session.close()
        }

    @Test
    fun `OAuth coached athlete opt in guidance remains intact in time off`() =
        runTest {
            val athlete = "i900002"
            val server = FakeIntervalsServer()
            server.onJson(HttpMethod.Get, "/athlete/$athlete/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$athlete/events", HttpStatusCode.Forbidden, "{}")
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val client = IntervalsClient(server.engine, ApiCredentials("synthetic-token", true), IntervalsClient.BASE_URL, {}, {})
            val session = AthleteSession(client, OWNER, listOf(OWNER, athlete), services) { if (it == athlete) "Alex" else it }
            session.select(athlete)
            val holder = TimeOffHolder(session, backgroundScope)
            holder.load().join()

            assertEquals(
                "Couldn't read intervals.icu: Alex hasn't allowed apps used by their coach to see their data. " +
                    "They can turn it on in intervals.icu Settings → Apps.",
                holder.state.value.eventsError,
            )
            session.close()
        }

    @Test
    fun `AC 64 and 75 a span event row's Edit and Delete go through the span editor, and the list follows`() =
        runTest {
            val (session, holder) = holder()
            val sick = holder.rows().single { it.type == "Sick" }

            holder.edit(sick)
            assertEquals(
                11L,
                holder.spans.state.value.editor
                    ?.shown
                    ?.eventId,
            )
            holder.spans.setNote("Better")
            holder.spans.save()!!.join()
            holder.state.first { s -> s.events.any { it.note == "Better" } }
            assertEquals(1, changes)

            holder.delete(holder.rows().single { it.type == "Sick" })
            assertEquals(
                11L,
                holder.spans.state.value.removal
                    ?.span
                    ?.eventId,
            )
            holder.spans.confirmRemoval()!!.join()
            holder.state.first { s -> s.events.none { it.eventId == 11L } }
            assertEquals(2, changes)
            assertEquals(listOf("PUT", "DELETE"), server.writes().map { it.method })
            session.close()
        }

    @Test
    fun `AC 65 and 66 an away row's Edit opens its form, and its Delete asks, then removes only it beside an identical one`() =
        runTest {
            val (session, holder) = holder(away = listOf(trip, trip))
            val (first, second) = holder.rows().filter { it.type == "Away" }

            holder.edit(first)
            assertEquals(
                0,
                holder.away.state.value.draft
                    ?.index,
            )
            holder.delete(second)
            assertNull(holder.away.state.value.draft, "one form or confirmation at a time")
            assertEquals("Delete Away, Mon 7 Dec 2026 – Tue 8 Dec 2026? This can't be undone.", removalQuestion(second.type, second.dates))
            holder.confirmRemoval().join()
            holder.away.state.first { it.rows.size == 1 }

            assertEquals(listOf(trip.copy(id = null)), stored().awayPeriods.map { it.copy(id = null) })
            assertNull(holder.state.value.removal)
            assertEquals(1, changes)
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 70 and 71 an injury report's form checks its dates and saves only that report`() =
        runTest {
            val (session, holder) = holder(reports = listOf(calf, calf))
            val second = holder.rows().filter { it.type == "Injury report" }[1]

            holder.edit(second)
            assertEquals(InjuryReportDraft(1, LocalDate.of(2026, 12, 7).toKotlinLocalDate(), "Calf", null), holder.state.value.report)
            holder.setReportStart(LocalDate.of(2026, 12, 9).toKotlinLocalDate())
            holder.saveReport().join()
            assertEquals(TimeOffHolder.START_AFTER_TODAY, holder.state.value.fieldErrors[TimeOffHolder.FIELD_START])
            holder.setReportStart(LocalDate.of(2026, 12, 3).toKotlinLocalDate())
            holder.setReportResolved(LocalDate.of(2026, 12, 9).toKotlinLocalDate())
            holder.saveReport().join()
            assertEquals(TimeOffHolder.RESOLVED_AFTER_TODAY, holder.state.value.fieldErrors[TimeOffHolder.FIELD_RESOLVED])
            holder.setReportResolved(LocalDate.of(2026, 12, 2).toKotlinLocalDate())
            holder.saveReport().join()
            assertEquals(TimeOffHolder.RESOLVED_BEFORE_START, holder.state.value.fieldErrors[TimeOffHolder.FIELD_RESOLVED])
            assertEquals(listOf(calf, calf), stored().injuryReports)
            assertEquals(0, changes)

            holder.setReportResolved(LocalDate.of(2026, 12, 8).toKotlinLocalDate())
            holder.setReportNote(" Calf, better ")
            holder.saveReport().join()

            assertEquals(listOf(calf, InjuryReportRecord("2026-12-03", "Calf, better", "2026-12-08")), stored().injuryReports)
            assertNull(holder.state.value.report)
            assertEquals(1, changes)
            session.close()
        }

    @Test
    fun `AC 72 an injury report's Delete asks, then removes only it beside an identical one`() =
        runTest {
            val (session, holder) = holder(reports = listOf(calf, calf))
            val first = holder.rows().first { it.type == "Injury report" }

            holder.delete(first)
            assertEquals("Delete Injury report, Since Mon 7 Dec 2026? This can't be undone.", removalQuestion(first.type, first.dates))
            holder.closeAll()
            assertEquals(listOf(calf, calf), stored().injuryReports)
            holder.delete(first)
            holder.confirmRemoval().join()

            assertEquals(listOf(calf), stored().injuryReports)
            assertEquals(listOf(calf), holder.state.value.reports)
            assertEquals(1, changes)
            session.close()
        }

    @Test
    fun `COR-1 an event gone from intervals icu before its Delete or Save says so on the list after the list reads again`() =
        runTest {
            val (session, holder) = holder()

            holder.delete(holder.rows().single { it.type == "Sick" })
            events.removeAt(0)
            holder.spans.confirmRemoval()!!.join()
            testScheduler.advanceUntilIdle()
            assertEquals(SPAN_GONE, holder.state.value.notice)
            assertNull(holder.spans.state.value.removal)

            // The same through Edit and Save.
            events.add(0, events.first().replace("\"id\":12", "\"id\":16").replace("INJURED", "SICK"))
            holder.load().join()
            holder.edit(holder.rows().first { it.type == "Sick" })
            assertNull(holder.state.value.notice)
            events.removeAt(0)
            holder.spans.save()!!.join()
            testScheduler.advanceUntilIdle()
            assertEquals(SPAN_GONE, holder.state.value.notice)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `COR-6 preferences that cannot be read leave intervals icu's entries listed and editable, each error on its own`() =
        runTest {
            val (session, holder) = holder()
            dir.resolve("preferences.json").toFile().writeText("{ not json")

            holder.load().join()
            holder.away.load().join()

            assertEquals(
                listOf("Holiday", "Injured", "Sick"),
                holder.rows().map { it.type }.filter { it != "Injury report" && it != "Away" },
            )
            assertTrue(holder.state.value.reportsError != null)
            assertNull(holder.state.value.eventsError)
            assertTrue(holder.away.state.value.error != null)
            session.close()
        }

    @Test
    fun `COR-8 an unreadable intervals icu is named once in the list's line`() =
        runTest {
            failReads = true
            val (session, holder) = holder()

            assertEquals(
                "Couldn't read intervals.icu: it refused the API key (HTTP 403). Check it in Settings, then refresh.",
                holder.state.value.eventsError,
            )
            session.close()
        }

    @Test
    fun `SEC-4 a confirmation opened before another delete was stored removes the entry it names, never the one now in its place`() =
        runTest {
            val ski = AwayPeriodRecord("2027-01-04", "2027-01-08", note = "Ski")
            val camp = AwayPeriodRecord("2027-02-01", "2027-02-03", note = "Camp")
            val shin = InjuryReportRecord("2026-10-01", "Shin", resolvedOn = "2026-10-09")
            val (session, holder) = holder(away = listOf(trip, ski, camp), reports = listOf(calf, knee, shin))
            val before = holder.rows()

            holder.delete(before.single { it.note == "Trip" })
            holder.confirmRemoval().join()
            holder.delete(before.single { it.note == "Calf" })
            holder.confirmRemoval().join()
            // Opened on the list as it was, each now one place earlier in the stored list.
            holder.delete(before.single { it.note == "Ski" })
            holder.confirmRemoval().join()
            holder.delete(before.single { it.note == "Knee" })
            holder.confirmRemoval().join()

            assertEquals(listOf("Camp"), stored().awayPeriods.map { it.note })
            assertEquals(listOf(shin), stored().injuryReports)

            // A report changed since its row was read is neither removed nor saved over.
            store.updateAthlete(OWNER) { it.copy(injuryReports = listOf(shin.copy(note = "Shin, better"))) }
            holder.delete(before.single { it.note == "Shin" })
            holder.confirmRemoval().join()
            assertEquals(TimeOffHolder.REPORT_CHANGED, holder.state.value.error)
            assertEquals(listOf(shin.copy(note = "Shin, better")), stored().injuryReports)
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
    }
}
