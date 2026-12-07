package com.runningcoach.app

import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.SpanKind
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Creating, changing and removing span events (availability SPEC AC 19–52, 129; SPEC-1, 2, 3) against a stateful
 * synthetic intervals.icu calendar, every request asserted on the request log. Today is Tue 8 Dec 2026.
 */
class AvailabilityServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2026-12-08T08:00:00Z"), ZoneOffset.UTC)

    // Each athlete's events as intervals.icu holds them, by id.
    private val events = mutableMapOf<String, MutableMap<Long, JsonObject>>()
    private var nextId = 900L

    // How the fake answers: the next event reads fail, a POST or a removal is refused with a 400, a removal lands though
    // refused, the stored end is shifted by a day (as an inclusive end would read), every POST is stored under another
    // id than it answers with, a write is stored with other fields than sent ([storeWith]), or reads after the first
    // [failReadsAfter] fail.
    private var failReads = 0
    private var refusePost = false
    private var refuseRemoval = false
    private var removalLandsAnyway = false
    private var storeEndPlusOne = false
    private var answerOtherId = false
    private var storeWith: Map<String, JsonElement> = emptyMap()
    private var failReadsAfter: Int? = null
    private var reads = 0

    // The next POSTs that answer 503: those that [postLandsAnyway] are stored first, as one whose answer was lost.
    private var postUnavailable = 0
    private var postLandsAnyway = false

    // Runs as the first event read arrives, as a selection change between Save and the write would.
    private var onFirstRead: (() -> Unit)? = null

    private fun at(day: Int): LocalDate = LocalDate.of(2026, 12, day)

    init {
        for (athlete in listOf(OWNER, COACHED)) {
            val stored = events.getOrPut(athlete) { mutableMapOf() }
            server.on(HttpMethod.Get, "/athlete/$athlete/events") { request ->
                onFirstRead?.invoke()
                onFirstRead = null
                reads++
                if (failReadsAfter?.let { reads > it } == true) return@on respondJson("{}", HttpStatusCode.BadRequest)
                if (failReads > 0) {
                    failReads--
                    return@on respondJson("{}", HttpStatusCode.BadRequest)
                }
                val oldest = request.url.parameters["oldest"]!!
                val newest = request.url.parameters["newest"]!!
                val listed = stored.values.filter { it.start in oldest..newest }
                respondJson(listed.joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Post, "/athlete/$athlete/events") { request ->
                if (refusePost) return@on respondJson("{}", HttpStatusCode.BadRequest)
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                if (postUnavailable > 0) {
                    postUnavailable--
                    if (postLandsAnyway) nextId++.let { stored[it] = stored(it, body) }
                    return@on respondJson("{}", HttpStatusCode.ServiceUnavailable)
                }
                val id = nextId++
                val kept = if (answerOtherId) id + OTHER_ID_OFFSET else id
                stored[kept] = stored(kept, body)
                respondJson("${stored(id, body)}")
            }
            server.on(HttpMethod.Put, "/athlete/$athlete/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                val event = JsonObject(stored.getValue(id) + stored(id, Json.parseToJsonElement(request.bodyText()).jsonObject))
                stored[id] = event
                respondJson("$event")
            }
            server.on(HttpMethod.Delete, "/athlete/$athlete/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                if (refuseRemoval) {
                    if (removalLandsAnyway) stored.remove(id)
                    return@on respondJson("{}", HttpStatusCode.BadRequest)
                }
                stored.remove(id)
                respondJson("{}")
            }
        }
    }

    /** [body] stored as event [id]: with its end moved on a day when [storeEndPlusOne]. */
    private fun stored(
        id: Long,
        body: JsonObject,
    ): JsonObject {
        val end = body["end_date_local"]?.jsonPrimitive?.content
        val shifted = end?.takeIf { storeEndPlusOne }?.let { "${LocalDate.parse(it.take(10)).plusDays(1)}T00:00:00" }
        return JsonObject(
            body + ("id" to JsonPrimitive(id)) + listOfNotNull(shifted?.let { "end_date_local" to JsonPrimitive(it) }) + storeWith,
        )
    }

    private val JsonObject.start: String get() = getValue("start_date_local").jsonPrimitive.content.take(10)

    /** Stores an event for [athlete] as intervals.icu would hold one made there, and returns the span the app reads. */
    private fun given(
        json: String,
        athlete: String = OWNER,
    ): CalendarSpan? {
        val event = Json.parseToJsonElement(json).jsonObject
        val id =
            event
                .getValue("id")
                .jsonPrimitive.content
                .toLong()
        events.getValue(athlete)[id] = event
        return EventSpans.spans(listOf(DtoMapping.event(Json.decodeFromString(json)))).singleOrNull()
    }

    private fun session(writes: WriteAccess = WriteCoordinator()): AthleteSession =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER, COACHED),
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {}),
            writes,
        )

    private fun fields(
        category: AvailabilityCategory = AvailabilityCategory.SICK,
        first: LocalDate = at(7),
        last: LocalDate = at(9),
        availability: Availability = Availability.UNAVAILABLE,
        capSec: Int? = null,
        note: String? = null,
        name: String = category.name.lowercase().replaceFirstChar(Char::uppercase),
    ) = SpanFields(category, first.toKotlinLocalDate(), last.toKotlinLocalDate(), availability, capSec, name, note)

    private fun requests() = server.requests.map { "${it.method} ${it.path} ${it.query.toSortedMap()}" }

    private fun events(
        from: LocalDate,
        to: LocalDate,
        athlete: String = OWNER,
    ) = "GET /athlete/$athlete/events {newest=$to, oldest=$from}"

    /** The read that finds by id an event covering [from] through [to]: a year either side of its days (SEC-2). */
    private fun around(
        from: LocalDate,
        to: LocalDate,
    ) = events(from.minusDays(AvailabilityService.ID_MARGIN_DAYS), to.plusDays(AvailabilityService.ID_MARGIN_DAYS))

    @Test
    fun `an injected write gate refuses the operation before any remote request`() =
        runTest {
            val blocked =
                object : WriteAccess by WriteCoordinator() {
                    override suspend fun <T> runOrBusy(
                        athleteId: String,
                        busy: T,
                        block: suspend () -> T,
                    ): T = busy
                }
            val result = AvailabilityService(session(blocked)).create(fields(), OWNER, 0)
            assertEquals(SpanWriteResult.Busy, result)
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `AC 19 to 24 and 27 a new entry is a GET, one POST of exactly its encoding with no query, and a GET read-back`() =
        runTest {
            val session = session()
            val service = AvailabilityService(session)

            val saved = service.create(fields(availability = Availability.LIMITED, capSec = 2700, note = "Flu"), OWNER, 0)
            val oneDay = service.create(fields(AvailabilityCategory.HOLIDAY, at(20), at(20)), OWNER, 0)

            assertIs<SpanWriteResult.Saved>(saved)
            assertEquals(
                listOf(events(at(7), at(9)), "POST /athlete/$OWNER/events {}", around(at(7), at(9))),
                requests().take(3),
            )
            val (first, second) = server.writes().map { Json.parseToJsonElement(it.body) }
            assertEquals(
                Json.parseToJsonElement(
                    """{"category":"SICK","start_date_local":"2026-12-07T00:00:00",""" +
                        """"end_date_local":"2026-12-10T00:00:00","name":"Sick",""" +
                        """"training_availability":"LIMITED","max_training_time":2700,"description":"Flu"}""",
                ),
                first,
            )
            // A one-day entry ends at midnight after its day, with no cap and no description sent (AC 21, 22, 24).
            assertEquals(
                Json.parseToJsonElement(
                    """{"category":"HOLIDAY","start_date_local":"2026-12-20T00:00:00","end_date_local":"2026-12-21T00:00:00",""" +
                        """"name":"Holiday","training_availability":"UNAVAILABLE"}""",
                ),
                second,
            )
            assertIs<SpanWriteResult.Saved>(oneDay)
            session.close()
        }

    @Test
    fun `AC 25 and 54 every type and availability reads back as the span written, as one made in intervals icu reads`() =
        runTest {
            val session = session()
            val service = AvailabilityService(session)
            val cases =
                AvailabilityCategory.entries.flatMap { category ->
                    listOf(
                        Availability.UNAVAILABLE to null,
                        Availability.LIMITED to 2700,
                        Availability.LIMITED to null,
                        Availability.NORMAL to null,
                    ).map { (availability, cap) -> fields(category, at(7), at(9), availability, cap, note = "Note ${category.name}") }
                }

            cases.forEachIndexed { i, case ->
                val shifted = case.copy(first = case.first.plus(i * 7L, DateTimeUnit.DAY), last = case.last.plus(i * 7L, DateTimeUnit.DAY))
                val span = assertIs<SpanWriteResult.Saved>(service.create(shifted, OWNER, 0), "$shifted").span
                assertEquals(
                    CalendarSpan(
                        span.eventId,
                        SpanKind.valueOf(shifted.category.name),
                        shifted.first,
                        shifted.last,
                        shifted.name,
                        shifted.note,
                        shifted.availability,
                        shifted.cap,
                    ),
                    span,
                )
                // An identical event made in intervals.icu reads as the same span.
                val made =
                    """{"id":${span.eventId},"category":"${shifted.category}","start_date_local":"${shifted.first}T00:00:00",""" +
                        """"end_date_local":"${shifted.last.plus(1, DateTimeUnit.DAY)}T00:00:00","name":"${shifted.name}",""" +
                        """"description":"${shifted.note}","training_availability":"${shifted.availability}",""" +
                        """"max_training_time":${shifted.cap}}"""
                assertEquals(span, EventSpans.spans(listOf(DtoMapping.event(Json.decodeFromString(made)))).single())
            }
            session.close()
        }

    @Test
    fun `AC 26 an identical span already there sends no POST`() =
        runTest {
            given(
                """{"id":5,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00",""" +
                    """"name":"Sick","description":"Flu","training_availability":"LIMITED","max_training_time":2700}""",
            )
            val session = session()

            val result =
                AvailabilityService(
                    session,
                ).create(fields(availability = Availability.LIMITED, capSec = 2700, note = "Flu"), OWNER, 0)

            assertEquals(SpanWriteResult.AlreadyThere, result)
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 28 and 29 and SPEC-2 a read-back without the event, or reading otherwise, names what and writes nothing more`() =
        runTest {
            val session = session()
            val service = AvailabilityService(session)

            answerOtherId = true
            val missing = assertIs<SpanWriteResult.Unconfirmed>(service.create(fields(), OWNER, 0))
            // The event as the POST answered, so the editor goes on editing the event written, never posting it again (COR-3).
            assertEquals(AvailabilityService.NOT_FOUND_BACK, missing.message)
            assertEquals(900L, missing.span?.eventId)
            answerOtherId = false
            storeEndPlusOne = true
            val differs = assertIs<SpanWriteResult.Unconfirmed>(service.create(fields(first = at(14), last = at(16)), OWNER, 0))

            assertEquals("Saved, but intervals.icu shows it differently: dates.", differs.message)
            // The dates intervals.icu shows, which the editor names.
            assertEquals(at(14) to at(17), differs.span!!.first.toJavaLocalDate() to differs.span!!.last.toJavaLocalDate())
            assertEquals(2, server.writes().size)
            session.close()
        }

    @Test
    fun `read-back with a changed name remains unconfirmed`() =
        runTest {
            val session = session()
            storeWith = mapOf("name" to JsonPrimitive("Changed elsewhere"))
            val result = assertIs<SpanWriteResult.Unconfirmed>(AvailabilityService(session).create(fields(), OWNER, 0))
            assertEquals("Saved, but intervals.icu shows it differently: name.", result.message)
            session.close()
        }

    @Test
    fun `AC 30 a failed POST says why`() =
        runTest {
            refusePost = true
            val session = session()

            val result = assertIs<SpanWriteResult.Failure>(AvailabilityService(session).create(fields(), OWNER, 0))

            assertTrue(result.message.startsWith("Couldn't save: "), result.message)
            session.close()
        }

    @Test
    fun `SPEC-1 a failed read before the write sends no POST, PUT or removal`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            for (write in listOf<suspend () -> SpanWriteResult>(
                { service.create(fields(), OWNER, 0) },
                { service.update(shown, fields(), OWNER, 0) },
                { service.remove(shown, OWNER, 0) },
            )) {
                failReads = 1
                val result = assertIs<SpanWriteResult.Failure>(write())
                assertTrue(result.message.startsWith(AvailabilityService.COULD_NOT_READ), result.message)
            }
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `AC 35 to 37 an edit is a GET over the old and new days, one PUT by id with no query, and a GET over the same days`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()

            val result =
                AvailabilityService(session).update(
                    shown,
                    fields(AvailabilityCategory.INJURED, at(5), at(8), Availability.NORMAL, capSec = 2700, name = "Sick"),
                    OWNER,
                    0,
                )

            val span = assertIs<SpanWriteResult.Saved>(result).span
            assertEquals(SpanKind.INJURED to (at(5) to at(8)), span.kind to (span.first.toJavaLocalDate() to span.last.toJavaLocalDate()))
            assertEquals(listOf(around(at(5), at(9)), "PUT /athlete/$OWNER/events/5 {}", around(at(5), at(9))), requests())
            // A cap only for LIMITED, else JSON null, and a blank note as "" (AC 36, 37).
            assertEquals(
                Json.parseToJsonElement(
                    """{"category":"INJURED","start_date_local":"2026-12-05T00:00:00",""" +
                        """"end_date_local":"2026-12-09T00:00:00","name":"Sick",""" +
                        """"training_availability":"NORMAL","max_training_time":null,"description":""}""",
                ),
                Json.parseToJsonElement(server.writes().single().body),
            )
            session.close()
        }

    @Test
    fun `AC 38 a Limited cap the editor kept is sent as its own seconds`() =
        runTest {
            val shown = given(SICK_EVENT.replace("\"UNAVAILABLE\"", "\"LIMITED\",\"max_training_time\":2730"))!!
            val session = session()

            val result =
                AvailabilityService(session).update(shown, fields(availability = Availability.LIMITED, capSec = shown.capSec), OWNER, 0)

            assertIs<SpanWriteResult.Saved>(result)
            assertEquals(JsonPrimitive(2730), lastWrite()["max_training_time"])
            session.close()
        }

    @Test
    fun `AC 40 to 42, 46 and 129 a changed, gone or non-span event under the lock is neither changed nor removed`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            // Changed in intervals.icu since it was shown: its name.
            val renamed = given(SICK_EVENT.replace("\"Sick\"", "\"Flu\""))!!
            assertEquals(SpanWriteResult.Changed(renamed), service.update(shown, fields(), OWNER, 0))
            assertEquals(SpanWriteResult.Changed(renamed), service.remove(shown, OWNER, 0))
            // The same id now a workout, a race or a note.
            for (category in listOf("WORKOUT", "RACE_A", "NOTE")) {
                given(SICK_EVENT.replace("\"SICK\"", "\"$category\""))
                assertEquals(SpanWriteResult.NotWritable(AvailabilityService.NOT_A_SPAN), service.update(shown, fields(), OWNER, 0))
                assertEquals(SpanWriteResult.NotWritable(AvailabilityService.NOT_A_SPAN), service.remove(shown, OWNER, 0))
            }
            events.getValue(OWNER).clear()
            assertEquals(SpanWriteResult.Gone, service.update(shown, fields(), OWNER, 0))
            assertEquals(SpanWriteResult.Gone, service.remove(shown, OWNER, 0))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `SPEC-3 an event with sport limits is not edited, but may be removed`() =
        runTest {
            val shown = given(SICK_EVENT.replace("\"UNAVAILABLE\"", "\"LIMITED\",\"can_train_sports\":[\"Ride\"]"))!!
            val session = session()
            val service = AvailabilityService(session)

            assertEquals(SpanWriteResult.NotWritable(AvailabilityService.SPORT_LIMITS), service.update(shown, fields(), OWNER, 0))
            assertTrue(server.requests.isEmpty())
            assertEquals(SpanWriteResult.Removed, service.remove(shown, OWNER, 0))
            session.close()
        }

    @Test
    fun `AC 45 and 48 a removal is a GET, the event alone by id with no query or body, and a GET showing it gone`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()

            assertEquals(SpanWriteResult.Removed, AvailabilityService(session).remove(shown, OWNER, 0))

            assertEquals(listOf(around(at(7), at(9)), "DELETE /athlete/$OWNER/events/5 {}", around(at(7), at(9))), requests())
            assertTrue(
                server
                    .writes()
                    .single()
                    .body
                    .isEmpty(),
            )
            session.close()
        }

    @Test
    fun `AC 47 a refused removal counts as done once a GET no longer shows the event, else says why`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)
            refuseRemoval = true

            val refused = assertIs<SpanWriteResult.Failure>(service.remove(shown, OWNER, 0))
            removalLandsAnyway = true
            val landed = service.remove(shown, OWNER, 0)

            assertTrue(refused.message.startsWith(AvailabilityService.COULD_NOT_REMOVE), refused.message)
            assertEquals(SpanWriteResult.Removed, landed)
            session.close()
        }

    @Test
    fun `AC 50 another athlete selected before, or while, Save runs sends no write`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            session.select(COACHED)
            session.select(OWNER)
            // Selected again, but at a later epoch (A→B→A).
            assertEquals(SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE), service.create(fields(), OWNER, 0))
            val epoch = session.selectionEpoch
            onFirstRead = { session.select(COACHED) }
            assertEquals(SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE), service.remove(shown, OWNER, epoch))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `AC 51 while another write for the athlete runs nothing is read or sent`() =
        runTest {
            val session = session()
            val held = CompletableDeferred<Unit>()
            val running = CompletableDeferred<Unit>()
            val other = launch { session.writes.runOrBusy(OWNER, Unit) { running.complete(Unit).also { held.await() } } }
            running.await()

            assertEquals(SpanWriteResult.Busy, AvailabilityService(session).create(fields(), OWNER, 0))

            assertTrue(server.requests.isEmpty())
            held.complete(Unit)
            other.join()
            session.close()
        }

    @Test
    fun `AC 52 with a coached athlete selected every request goes to their calendar`() =
        runTest {
            val shown = given(SICK_EVENT, COACHED)!!
            val session = session()
            session.select(COACHED)
            val service = AvailabilityService(session)
            val epoch = session.selectionEpoch

            assertIs<SpanWriteResult.Saved>(service.create(fields(first = at(20), last = at(21)), COACHED, epoch))
            assertIs<SpanWriteResult.Saved>(service.update(shown, fields(note = "Flu"), COACHED, epoch))
            val edited =
                EventSpans
                    .spans(
                        listOf(DtoMapping.event(Json.decodeFromString("${events.getValue(COACHED).getValue(5)}"))),
                    ).single()
            assertEquals(SpanWriteResult.Removed, service.remove(edited, COACHED, epoch))

            assertTrue(server.requests.all { it.path.startsWith("/athlete/$COACHED/events") }, "${requests()}")
            session.close()
        }

    @Test
    fun `TEST-1 AC 29 and 43 a read-back differing in type, availability, cap or note names exactly those, for a create and an edit`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)
            val sent = fields(availability = Availability.LIMITED, capSec = 2700, note = "Flu")
            val cases =
                listOf(
                    mapOf("category" to JsonPrimitive("INJURED")) to "type",
                    mapOf("training_availability" to JsonPrimitive("UNAVAILABLE")) to "availability",
                    mapOf("max_training_time" to JsonPrimitive(1800)) to "cap",
                    mapOf("max_training_time" to JsonNull) to "cap",
                    mapOf("description" to JsonPrimitive("Cold")) to "note",
                    mapOf("category" to JsonPrimitive("HOLIDAY"), "description" to JsonPrimitive("Cold")) to "type, note",
                )

            for ((stored, named) in cases) {
                storeWith = stored
                val created = assertIs<SpanWriteResult.Unconfirmed>(service.create(sent, OWNER, 0), named)
                val edited = assertIs<SpanWriteResult.Unconfirmed>(service.update(shown, sent, OWNER, 0), named)

                for (result in listOf(created, edited)) {
                    assertEquals("Saved, but intervals.icu shows it differently: $named.", result.message)
                    // The event as intervals.icu holds it, which the editor shows.
                    val span = result.span!!
                    assertEquals(stored(span.eventId, span), span)
                }
                events.getValue(OWNER)[5] = Json.parseToJsonElement(SICK_EVENT).jsonObject
            }
            session.close()
        }

    /** [span] as the fake holds event [id] now, read as the app reads it. */
    private fun stored(
        id: Long,
        span: CalendarSpan,
    ): CalendarSpan =
        EventSpans
            .spans(listOf(DtoMapping.event(Json.decodeFromString("${events.getValue(OWNER).getValue(id)}"))))
            .singleOrNull() ?: span

    @Test
    fun `TEST-3 AC 30 a failed POST says why in full and sends nothing more`() =
        runTest {
            refusePost = true
            val session = session()

            val result = assertIs<SpanWriteResult.Failure>(AvailabilityService(session).create(fields(), OWNER, 0))

            assertEquals("Couldn't save: $REFUSED_POST", result.message)
            assertEquals(1, server.writes().size)
            session.close()
        }

    @Test
    fun `TEST-4 AC 50 another athlete selected before, or while, an edit runs sends no PUT`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            // Selected again, but at a later epoch (A→B→A).
            session.select(COACHED)
            session.select(OWNER)
            assertEquals(
                SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE),
                service.update(shown, fields(note = "Flu"), OWNER, 0),
            )
            // Another athlete selected while the fresh read runs.
            val epoch = session.selectionEpoch
            onFirstRead = { session.select(COACHED) }
            assertEquals(
                SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE),
                service.update(shown, fields(note = "Flu"), OWNER, epoch),
            )

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `SEC-1 and COR-4 a retried POST is never answered by an event there before it, nor by one differing in note or cap`() =
        runTest {
            // The same type, days, name and availability, made in intervals.icu with another note and cap.
            given(
                """{"id":5,"category":"INJURED","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00",""" +
                    """"name":"Injured","description":"knee","training_availability":"LIMITED","max_training_time":1800}""",
            )
            val session = session()
            val service = AvailabilityService(session)
            val sent = fields(AvailabilityCategory.INJURED, availability = Availability.LIMITED, capSec = 2700, note = "ankle")

            // The POST failed before it landed: it is sent again, and the knee entry is not taken for it.
            postUnavailable = 1
            val saved = assertIs<SpanWriteResult.Saved>(service.create(sent, OWNER, 0))
            assertEquals(listOf("POST", "POST"), server.writes().map { it.method })
            assertTrue(saved.span.eventId != 5L)
            // The POST landed though its answer failed: the duplicate check finds the one it made, and nothing is sent again.
            postUnavailable = 1
            postLandsAnyway = true
            val landed =
                assertIs<SpanWriteResult.Saved>(
                    service.create(sent.copy(first = at(14).toKotlinLocalDate(), last = at(16).toKotlinLocalDate()), OWNER, 0),
                )
            assertEquals(3, server.writes().size)
            assertTrue(landed.span.eventId !in setOf(5L, saved.span.eventId))
            assertEquals(
                "knee",
                events
                    .getValue(OWNER)
                    .getValue(5)["description"]
                    ?.jsonPrimitive
                    ?.content,
            )
            session.close()
        }

    @Test
    fun `SEC-2 an event moved in intervals icu to start earlier is still found by id, and a create stored on other days is named`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            // Moved three weeks earlier: it changed, rather than being gone.
            val moved = given(SICK_EVENT.replace("2026-12-07", "2026-11-16").replace("2026-12-10", "2026-11-19"))!!
            assertEquals(SpanWriteResult.Changed(moved), service.update(shown, fields(), OWNER, 0))
            assertEquals(SpanWriteResult.Changed(moved), service.remove(shown, OWNER, 0))
            assertTrue(server.writes().isEmpty())
            assertEquals(SpanWriteResult.Removed, service.remove(moved, OWNER, 0))

            // Stored starting two days before the days sent: the read-back finds it and says where it is.
            storeWith = mapOf("start_date_local" to JsonPrimitive("2026-12-12T00:00:00"))
            val shifted = assertIs<SpanWriteResult.Unconfirmed>(service.create(fields(first = at(14), last = at(16)), OWNER, 0))
            assertEquals("Saved, but intervals.icu shows it differently: dates.", shifted.message)
            assertEquals(at(12) to at(16), shifted.span!!.first.toJavaLocalDate() to shifted.span!!.last.toJavaLocalDate())
            session.close()
        }

    @Test
    fun `SEC-3 sport limits set after the editor opened refuse the edit by themselves, and the event can still be removed`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            val service = AvailabilityService(session)

            // Given sport limits in intervals.icu, and renamed too: the limits refuse it, not the changed name.
            val limited = given(SICK_EVENT.replace("\"Sick\"", "\"Flu\"").replace("}", ",\"can_train_sports\":[\"Ride\"]}"))!!
            assertEquals(SpanWriteResult.NotWritable(AvailabilityService.SPORT_LIMITS), service.update(shown, fields(), OWNER, 0))
            assertEquals(SpanWriteResult.NotWritable(AvailabilityService.SPORT_LIMITS), service.update(limited, fields(), OWNER, 0))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(SpanWriteResult.Removed, service.remove(limited, OWNER, 0))
            session.close()
        }

    @Test
    fun `SEC-1 Check again finds an entry exactly as sent, and otherwise says it is not there, sending nothing`() =
        runTest {
            given(SICK_EVENT)
            val session = session()
            val service = AvailabilityService(session)

            val found = assertIs<SpanWriteResult.Saved>(service.recheck(fields(), OWNER, 0))
            assertEquals(5L, found.span.eventId)
            assertEquals(SpanWriteResult.NotThere, service.recheck(fields(note = "Flu"), OWNER, 0))
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `COR-8 a removal answered but not read back is unconfirmed, not a failure to delete`() =
        runTest {
            val shown = given(SICK_EVENT)!!
            val session = session()
            failReadsAfter = 1

            val result = assertIs<SpanWriteResult.Unconfirmed>(AvailabilityService(session).remove(shown, OWNER, 0))

            assertTrue(result.message.startsWith(AvailabilityService.NOT_CHECKED), result.message)
            assertEquals(listOf("DELETE"), server.writes().map { it.method })
            session.close()
        }

    private fun lastWrite(): JsonObject = Json.parseToJsonElement(server.writes().last().body).jsonObject

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER_ID_OFFSET = 1000L

        /** How the client words the fake's refused POST. */
        const val REFUSED_POST = "POST /athlete/$OWNER/events failed: HTTP 400"

        /** A sick span of Mon 7 to Wed 9 Dec 2026 made in intervals.icu. */
        const val SICK_EVENT =
            """{"id":5,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-10T00:00:00",""" +
                """"name":"Sick","training_availability":"UNAVAILABLE"}"""
    }
}
