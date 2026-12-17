package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.SpanKind
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.RepoFiles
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
    private var failNextCreate = false
    private var failNextUpdate = false

    // The owner's timezone in intervals.icu.
    private var timezone = "UTC"

    init {
        server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") { respondJson("""{"timezone":"$timezone"}""") }
        server.on(HttpMethod.Get, "/athlete/$OWNER/events") {
            if (failReads) respondJson("{}", HttpStatusCode.Forbidden) else respondJson(events.joinToString(",", "[", "]"))
        }
        server.on(HttpMethod.Post, "/athlete/$OWNER/events") { request ->
            if (failNextCreate) {
                failNextCreate = false
                return@on respondJson("{}", HttpStatusCode.Forbidden)
            }
            val body = request.bodyText()
            val event = body.replaceFirst("{", """{"id":16,""")
            events += event
            respondJson(event)
        }
        server.on(HttpMethod.Put, "/athlete/$OWNER/events/\\d+") { request ->
            val id =
                request.url.encodedPath
                    .substringAfterLast('/')
                    .toLong()
            if (failNextUpdate) {
                failNextUpdate = false
                return@on respondJson("{}", HttpStatusCode.Forbidden)
            }
            val index = events.indexOfFirst { Regex(""""id":$id[,}]""").containsMatchIn(it) }
            val before = Json.parseToJsonElement(events[index]).jsonObject
            val update = Json.parseToJsonElement(request.bodyText()).jsonObject
            val next = JsonObject(before + update + ("id" to JsonPrimitive(id)))
            events[index] = Json.encodeToString(JsonObject.serializer(), next)
            respondJson(events[index])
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
        athleteIds: List<String> = listOf(OWNER),
    ): Pair<AthleteSession, TimeOffHolder> {
        store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(injuryReports = reports, awayPeriods = away))))
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        val session = AthleteSession(testClient(server), OWNER, athleteIds, services)
        val holder = testTimeOffHolder(session, backgroundScope) { changes++ }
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
    fun `the time off list keeps a full year and reads only marked older injury reports`() =
        runTest {
            val today = LocalDate.of(2026, 12, 8)
            val old = today.minusDays(400)
            val recent = today.minusDays(200)
            events +=
                listOf(
                    """{"id":51,"category":"INJURED","start_date_local":"${old}T00:00:00","end_date_local":"${old.plusDays(
                        2,
                    )}T00:00:00","name":"Old report","external_id":"${InjuryCalendarReport.activeId("old") }"}""",
                    """{"id":52,"category":"SICK","start_date_local":"${old}T00:00:00","end_date_local":"${old.plusDays(
                        2,
                    )}T00:00:00","name":"Unmarked old illness"}""",
                    """{"id":53,"category":"HOLIDAY","start_date_local":"${recent}T00:00:00","end_date_local":"${recent.plusDays(
                        2,
                    )}T00:00:00","name":"Recent holiday"}""",
                )
            val (session, holder) = holder(away = emptyList(), reports = emptyList())
            val listedIds =
                holder.state.value.events
                    .map { it.eventId }
            val requests = server.requests.filter { it.path == "/athlete/$OWNER/events" }
            val ordinary = requests.single { it.query["category"] == null }
            val markedReports = requests.single { it.query["category"] == "INJURED,SICK" }

            assertTrue(51L in listedIds, "Old tagged reports remain visible")
            assertFalse(52L in listedIds, "Old unmarked SICK events are not fetched into the list")
            assertTrue(53L in listedIds, "Ordinary time off from within the last year remains visible")
            assertEquals(
                today.minusDays(TimeOffHolder.EVENTS_BACK_DAYS).minusDays(EventSpans.READ_LOOKBACK_DAYS).toString(),
                ordinary.query["oldest"],
            )
            assertEquals(today.plusDays(TimeOffHolder.DAYS_AHEAD).toString(), ordinary.query["newest"])
            assertEquals(today.minusDays(InjuryCalendarReport.MAX_REPORT_AGE_DAYS).toString(), markedReports.query["oldest"])
            assertEquals(today.toString(), markedReports.query["newest"])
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
    fun `the desktop's Time off, as the app builds it, logs an unexpected load failure's kind alone`() =
        runTest {
            val server = FakeIntervalsServer()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":1,"category":"SICK","start_date_local":"not a date"}]""",
            )
            val logged = mutableListOf<String>()
            val services =
                AppServices(
                    { server.engine },
                    InMemorySecretStore(),
                    store,
                    clock,
                    {},
                    { logged += it },
                    StandardTestDispatcher(testScheduler),
                )
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            val graph = SessionGraph(session, WriteRecoveries())

            TimeOffHolder(
                DesktopTimeOffSession(session, graph.availability),
                backgroundScope,
                services.logger,
            ).load().join()

            val failures = logged.filter { it.startsWith("Load failed") }
            assertTrue(failures.isNotEmpty() && failures.all { Regex("Load failed: \\w+").matches(it) }, "$logged")
            session.close()
        }

    @Test
    fun `the desktop builds Time off and away periods only through its factories, which give their loads its logger`() {
        val direct = Regex("""\b(TimeOffHolder|AwayPeriodsHolder)\(\s*DesktopTimeOffSession""")
        val bypassing =
            RepoFiles
                .kotlinSources()
                .filter { "/src/main/" in it.file.invariantSeparatorsPath && it.path != "ui/DesktopTimeOffSession.kt" }
                .filter { direct.containsMatchIn(it.file.readText()) }
                .map { it.path }
        assertEquals(emptyList(), bypassing)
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
            val holder = testTimeOffHolder(session, backgroundScope)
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
            val holder = testTimeOffHolder(session, backgroundScope)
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
    fun `Suggestions reports an injury as a shared calendar event and rejects future dates`() =
        runTest {
            val (session, holder) = holder(reports = emptyList())
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()

            holder.reportInjury(today.plusDays(1), "sore calf", today).join()
            assertEquals(TimeOffHolder.START_AFTER_TODAY, holder.state.value.fieldErrors[TimeOffHolder.FIELD_START])
            assertTrue(stored().injuryReports.isEmpty())
            assertEquals(0, changes)

            holder.reportInjury(today.minusDays(2), " sore calf ", today, SpanKind.SICK).join()
            assertTrue(stored().injuryReports.isEmpty())
            val created = Json.parseToJsonElement(server.writes().single().body).jsonObject
            assertEquals("SICK", created.getValue("category").let { (it as JsonPrimitive).content })
            assertEquals("2026-12-06T00:00:00", created.getValue("start_date_local").let { (it as JsonPrimitive).content })
            assertEquals("2026-12-09T00:00:00", created.getValue("end_date_local").let { (it as JsonPrimitive).content })
            assertEquals("sore calf", created.getValue("description").let { (it as JsonPrimitive).content })
            assertEquals("NORMAL", created.getValue("training_availability").let { (it as JsonPrimitive).content })
            assertTrue(created.getValue("external_id").let { (it as JsonPrimitive).content }.startsWith("runningcoach:injury:v1:active:"))
            assertEquals(1, changes)
            session.close()
        }

    @Test
    fun `a failed injury report closes the hidden editor and permits retry`() =
        runTest {
            val (session, holder) = holder(reports = emptyList())
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            failNextCreate = true

            holder.reportInjury(today.minusDays(1), "sore calf", today).join()

            assertNull(holder.spans.state.value.editor)
            assertTrue(holder.state.value.error != null)
            holder.reportInjury(today.minusDays(1), "sore calf", today).join()
            holder.load().join()

            assertEquals(2, server.writes().size)
            assertNull(holder.state.value.error)
            assertNull(holder.spans.state.value.editor)
            assertEquals(
                1,
                holder.state.value.events
                    .count { it.activeInjuryReport },
            )
            session.close()
        }

    @Test
    fun `a failed injury resolution closes the hidden editor and permits retry`() =
        runTest {
            events[0] =
                """{"id":11,"category":"INJURED","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-09T00:00:00","name":"Calf","training_availability":"NORMAL","external_id":"runningcoach:injury:v1:active:report-11"}"""
            val (session, holder) = holder(reports = emptyList())
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            val active = InjuryReport(today.minusDays(1), "Calf", null, fromCalendar = true, calendarEventId = 11)
            failNextUpdate = true

            assertFalse(holder.resolveInjury(active, today, today))

            assertNull(holder.spans.state.value.editor)
            assertTrue(holder.state.value.error != null)
            assertTrue(holder.resolveInjury(active, today, today))

            assertEquals(listOf("PUT", "PUT"), server.writes().map { it.method })
            assertNull(holder.state.value.error)
            assertNull(holder.spans.state.value.editor)
            assertTrue(
                holder.state.value.events
                    .single { it.eventId == 11L }
                    .injuryReportEvent,
            )
            assertEquals(
                1,
                holder.state.value.events
                    .count { it.activeInjuryReport },
            )
            session.close()
        }

    @Test
    fun `Mark resolved ends the active calendar injury before the resolution day`() =
        runTest {
            events[0] =
                """{"id":11,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-09T00:00:00","name":"Injured","description":"sore calf","training_availability":"NORMAL","external_id":"runningcoach:injury:v1:active:report-11"}"""
            val (session, holder) = holder(reports = emptyList())
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            val active = InjuryReport(today.minusDays(1), "Injured", null, fromCalendar = true, calendarEventId = 11)

            assertTrue(
                holder.state.value.events
                    .any { it.eventId == 11L },
                "events=${holder.state.value.events}; error=${holder.state.value.eventsError}",
            )
            assertTrue(holder.resolveInjury(active, today, today))
            assertEquals(
                1,
                server.writes().size,
                holder.state.value.error
                    .orEmpty(),
            )
            holder.load().join()

            assertTrue(stored().injuryReports.isEmpty())
            assertEquals(
                LocalDate.of(2026, 12, 7).toKotlinLocalDate(),
                holder.state.value.events
                    .single { it.eventId == 11L }
                    .last,
            )
            assertEquals("PUT", server.writes().single().method)
            assertTrue(
                server
                    .writes()
                    .single()
                    .body
                    .contains("runningcoach:injury:v1:resolved:2026-12-08:report-11"),
            )
            assertEquals(1, changes)
            session.close()
        }

    @Test
    fun `an active marked event older than a year is listed and can be resolved`() =
        runTest {
            val start = LocalDate.of(2025, 10, 1)
            events[0] =
                """{"id":11,"category":"INJURED","start_date_local":"${start}T00:00:00","end_date_local":"${start.plusDays(
                    1,
                )}T00:00:00","name":"Old injury","description":"calf","training_availability":"NORMAL","external_id":"runningcoach:injury:v1:active:old-report"}"""
            val (session, holder) = holder(reports = emptyList())
            val injuryStart = start.toKotlinLocalDate()
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            val active = InjuryReport(injuryStart, "Old injury", null, fromCalendar = true, calendarEventId = 11)

            assertTrue(
                holder.state.value.events
                    .any { it.eventId == 11L },
            )
            assertTrue(
                server.requests
                    .filter { it.path == "/athlete/$OWNER/events" }
                    .any { LocalDate.parse(it.query.getValue("oldest")).isBefore(start) },
            )
            assertTrue(holder.resolveInjury(active, today, today))
            holder.load().join()

            val updated =
                holder.state.value.events
                    .single { it.eventId == 11L }
            assertEquals(LocalDate.of(2026, 12, 7).toKotlinLocalDate(), updated.last)
            assertTrue(
                server
                    .writes()
                    .single()
                    .body
                    .contains("runningcoach:injury:v1:resolved:2026-12-08:old-report"),
            )
            session.close()
        }

    @Test
    fun `resolving an unmarked span on its start day asks before deleting it`() =
        runTest {
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            events[0] =
                """{"id":11,"category":"INJURED","start_date_local":"2026-12-08T00:00:00","end_date_local":"2026-12-09T00:00:00","name":"Injured","training_availability":"UNAVAILABLE"}"""
            val (session, holder) = holder(reports = emptyList())
            val active = InjuryReport(today, "Injured", null, fromCalendar = true, calendarEventId = 11)

            assertFalse(holder.resolveInjury(active, today, today))

            assertTrue(server.writes().isEmpty())
            assertNotNull(holder.spans.state.value.removal)
            assertNull(holder.state.value.error)
            assertNull(holder.spans.state.value.editor)

            holder.spans.confirmRemoval()!!.join()

            assertEquals("DELETE", server.writes().single().method)
            assertNull(holder.spans.state.value.removal)
            session.close()
        }

    @Test
    fun `resolving an unmarked unavailable span today ends it yesterday`() =
        runTest {
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            events[0] =
                """{"id":11,"category":"SICK","start_date_local":"2026-12-06T00:00:00","end_date_local":"2026-12-10T00:00:00","name":"Flu","training_availability":"UNAVAILABLE"}"""
            val (session, holder) = holder(reports = emptyList())
            val active = InjuryReport(today.minusDays(2), "Flu", null, fromCalendar = true, calendarEventId = 11)

            assertTrue(holder.resolveInjury(active, today, today))
            holder.load().join()

            assertEquals("PUT", server.writes().single().method)
            assertEquals(
                LocalDate.of(2026, 12, 7).toKotlinLocalDate(),
                holder.state.value.events
                    .single { it.eventId == 11L }
                    .last,
            )
            assertTrue(
                holder.state.value.events
                    .single { it.eventId == 11L }
                    .externalId == null,
            )
            assertNull(holder.state.value.error)
            session.close()
        }

    @Test
    fun `reporting does not replace an unsaved time off editor`() =
        runTest {
            val (session, holder) = holder()
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            holder.spans.openNew(today, today, today, SpanKind.SICK)
            holder.spans.setNote("draft")
            val draft = holder.spans.state.value.editor

            holder.reportInjury(today, "sore calf", today).join()

            assertEquals(draft, holder.spans.state.value.editor)
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .contains("Close the open time-off editor"),
            )
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `Suggestions resolving an active injury stores it and notifies analysis consumers`() =
        runTest {
            val olderActive = InjuryReportRecord("2026-12-05", "Ankle")
            val (session, holder) = holder(reports = listOf(calf, olderActive, knee))
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            val started = LocalDate.of(2026, 12, 7).toKotlinLocalDate()

            assertFalse(holder.resolveInjury(started, started.minusDays(1), today))
            assertEquals(TimeOffHolder.RESOLVED_BEFORE_START, holder.state.value.fieldErrors[TimeOffHolder.FIELD_RESOLVED])
            assertFalse(holder.resolveInjury(started, today.plusDays(1), today))
            assertEquals(TimeOffHolder.RESOLVED_AFTER_TODAY, holder.state.value.fieldErrors[TimeOffHolder.FIELD_RESOLVED])
            assertEquals(listOf(calf, olderActive, knee), stored().injuryReports)
            assertEquals(0, changes)

            assertTrue(holder.resolveInjury(started, today, today))

            assertEquals(
                listOf(
                    calf.copy(resolvedOn = "2026-12-08"),
                    olderActive.copy(resolvedOn = "2026-12-08"),
                    knee,
                ),
                stored().injuryReports,
            )
            assertEquals(1, changes)
            session.close()
        }

    @Test
    fun `selection epoch changing after a report click prevents its store and state update`() =
        runTest {
            val other = "i900002"
            val (session, holder) = holder(reports = emptyList(), athleteIds = listOf(OWNER, other))
            val today = LocalDate.of(2026, 12, 8).toKotlinLocalDate()
            val write = holder.reportInjury(today, "sore calf", today)

            session.select(other)
            session.select(OWNER)
            testScheduler.runCurrent()
            write.join()
            testScheduler.runCurrent()

            assertTrue(stored().injuryReports.isEmpty())
            assertEquals(0, changes)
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

    @Test
    fun `rows group into current and upcoming, the past 90 days and older, by their last day, keeping the list's order`() {
        val today = LocalDate.of(2026, 12, 8)

        fun ended(daysAgo: Long) = today.minusDays(daysAgo).toString()

        fun span(
            id: Long,
            first: LocalDate,
            last: LocalDate,
        ) = CalendarSpan(id, SpanKind.SICK, first, last, "Sick $id", null)
        val rows =
            timeOffRows(
                listOf(
                    span(1, today.plusDays(30), today.plusDays(32)),
                    span(2, today.minusDays(2), today),
                    span(3, today.minusDays(3), today.minusDays(1)),
                    span(4, today.minusDays(200), today.minusDays(91)),
                    span(5, today.minusDays(91), today.minusDays(91)),
                    span(6, today, today),
                ),
                listOf(
                    AwayPeriodRow(
                        0,
                        CalendarSpan(0, SpanKind.AWAY, today.minusDays(120), today.minusDays(10), "", "Long trip"),
                        "",
                        "Unavailable",
                        "a1",
                    ),
                ),
                listOf(
                    InjuryReportRecord(ended(400), "Open for long"),
                    InjuryReportRecord(ended(95), "Ninety", resolvedOn = ended(90)),
                    InjuryReportRecord(ended(96), "Ninety-one", resolvedOn = ended(91)),
                    InjuryReportRecord(ended(5), "Today", resolvedOn = ended(0)),
                ),
            )

        val groups = timeOffGroups(rows, today.toKotlinLocalDate(), TimeOffHolder.RECENT_DAYS)

        fun List<TimeOffRow>.names() = map { it.note ?: it.dates.substringBefore(" – ") }
        assertEquals(
            listOf("Thu 7 Jan 2027", "Tue 8 Dec 2026", "Sun 6 Dec 2026", "Today", "Open for long"),
            groups.current.names(),
            "future, one day today, ending today, resolved today and open-ended",
        )
        assertEquals(
            listOf("Sat 5 Dec 2026", "Ninety", "Long trip"),
            groups.recent.names(),
            "ended yesterday, exactly 90 days ago, and an away period begun 120 days ago that ended 10 days ago",
        )
        assertEquals(
            listOf("Tue 8 Sep 2026", "Ninety-one", "Fri 22 May 2026"),
            groups.older.names(),
            "one day 91 days ago, ended 91 days ago or before",
        )
        assertEquals(rows.sortedBy { it.dates }, (groups.current + groups.recent + groups.older).sortedBy { it.dates })
    }

    @Test
    fun `the older rows are hidden until shown, stay shown after a span edit, and hide again on reload and athlete change`() =
        runTest {
            val other = "i900002"
            server.onJson(HttpMethod.Get, "/athlete/$other/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$other/events", body = "[]")
            store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(injuryReports = listOf(knee)))))
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, other), services)
            val holder = testTimeOffHolder(session, backgroundScope)
            testScheduler.runCurrent()
            holder.load().join()
            holder.away.load().join()
            assertEquals(LocalDate.of(2026, 12, 8).toKotlinLocalDate(), holder.today())
            assertEquals(
                listOf("Knee"),
                timeOffGroups(holder.rows(), holder.today(), TimeOffHolder.RECENT_DAYS).recent.mapNotNull { it.note },
            )
            assertEquals(false, holder.state.value.showOlder)

            holder.toggleOlder()
            assertEquals(true, holder.state.value.showOlder)
            holder.toggleOlder()
            assertEquals(false, holder.state.value.showOlder)

            holder.toggleOlder()
            holder.edit(holder.rows().single { it.type == "Sick" })
            holder.spans.setNote("Better")
            holder.spans.save()!!.join()
            holder.state.first { s -> s.events.any { it.note == "Better" } }
            assertEquals(true, holder.state.value.showOlder, "reading the list again after a span edit keeps them shown")

            holder.load().join()
            assertEquals(false, holder.state.value.showOlder, "a reload hides them")

            holder.toggleOlder()
            session.select(other)
            testScheduler.runCurrent()
            testScheduler.advanceUntilIdle()
            assertEquals(false, holder.state.value.showOlder, "another athlete's list starts with them hidden")
            session.close()
        }

    @Test
    fun `hiding the older rows closes the delete confirmation of one among them and keeps any other`() =
        runTest {
            val shin = InjuryReportRecord("2026-06-01", "Shin", resolvedOn = "2026-06-20")
            val (session, holder) = holder(reports = listOf(calf, shin))
            holder.toggleOlder()

            holder.delete(holder.rows().single { it.note == "Shin" })
            holder.toggleOlder()
            assertNull(holder.state.value.removal, "it would come back when they are shown again")
            assertEquals(false, holder.state.value.showOlder)

            holder.toggleOlder()
            holder.delete(holder.rows().single { it.note == "Calf" })
            holder.toggleOlder()
            assertEquals(
                "Calf",
                holder.state.value.removal
                    ?.note,
            )
            assertEquals(false, holder.state.value.showOlder)
            session.close()
        }

    @Test
    fun `the list groups by the athlete's today even when their events can't be read`() =
        runTest {
            // 22:00 on Mon 7 Dec in Honolulu while the computer's clock reads Tue 8 Dec in UTC.
            timezone = "Pacific/Honolulu"
            failReads = true
            val (session, holder) = holder()

            assertTrue(holder.state.value.eventsError != null)
            assertEquals(LocalDate.of(2026, 12, 7).toKotlinLocalDate(), holder.today())
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
    }
}
