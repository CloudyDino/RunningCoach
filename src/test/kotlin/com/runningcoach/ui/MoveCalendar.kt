package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A stateful synthetic intervals.icu for the calendar's move tests (move SPEC AC 1–29, 65–74, 114–117): the owner's
 * applied plan [PLAN] from Mon 1 Mar 2027 and another folder [OTHER], the athlete's calendar with the plan's workouts and
 * a note and an old plan's workout, a run done on Tue 2 Mar, and today Wed 3 Mar 2027, which holds a workout. A workout
 * or event PUT, an event or workout removal (availability SPEC F2) and a span event POST or PUT (F1) change what is read
 * after them.
 */
internal class MoveCalendar(
    dir: Path,
) {
    val server = FakeIntervalsServer()
    val clock: Clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)
    val store = PreferencesStore(dir.resolve("preferences.json"))

    var applied: Long? = PLAN
    var timezone: String? = "UTC"

    // Whether the athlete has run today, so today's workout stays.
    var runToday = false

    // When set, a workout PUT waits for it before it is answered, and completes [putReached] as it does.
    var putGate: CompletableDeferred<Unit>? = null
    val putReached = CompletableDeferred<Unit>()

    // Whether an event PUT is refused with a 400, or answered without moving the event.
    var rejectEventPut = false
    var eventPutIgnored = false

    // When set, an event PUT waits for it before it is answered, and completes [eventPutReached] as it does.
    var eventPutGate: CompletableDeferred<Unit>? = null
    val eventPutReached = CompletableDeferred<Unit>()

    // When set, an event PUT throws it, as an engine fault no API failure describes would.
    var eventPutFault: Throwable? = null

    // Whether the folders read is refused with a 400 once anything was written, as the calendar's reread after a save.
    var failFolderReadsAfterWrites = false

    // Whether a folder workout's removal is refused with a 400, leaving it in the folder.
    var refuseWorkoutRemoval = false

    // Whether the athlete's events read answers a 400, as with intervals.icu out of reach.
    var failEventReads = false

    // Whether an event removal is refused with a 400, the event left; with [offlineOnEventRemoval] the events read fails
    // from then on too, so nothing tells whether it landed (availability COR-1).
    var refuseEventRemoval = false
    var offlineOnEventRemoval = false

    // When set, an event or folder workout removal waits for it before it is answered, and completes its reached signal.
    var eventRemovalGate: CompletableDeferred<Unit>? = null
    val eventRemovalReached = CompletableDeferred<Unit>()
    var workoutRemovalGate: CompletableDeferred<Unit>? = null
    val workoutRemovalReached = CompletableDeferred<Unit>()

    class Workout(
        val id: Long,
        val folderId: Long,
        var day: Int,
        var name: String,
        var description: String,
    )

    class Event(
        val id: Long,
        var category: String,
        var start: String,
        var name: String,
        var description: String?,
        val folderId: Long?,
        val workoutId: Long?,
        var end: String? = null,
        var availability: String? = null,
        var cap: Int? = null,
        var sports: List<String>? = null,
    )

    // The id the next event POST is given, and how many days later than sent it stores the end, as an inclusive end would.
    var nextEventId = 800L
    var storedEndShift = 0L

    // Whether a span event POST is refused with a 400, or answered as a NOTE and stored nowhere (availability SEC-1).
    var refuseSpanPost = false
    var spanPostLost = false

    val workouts =
        mutableListOf(
            Workout(80, PLAN, 1, "Easy 3 mi", "- 3mi easy"),
            Workout(85, PLAN, 2, "Easy 2 mi", "- 2mi easy"),
            Workout(81, PLAN, 3, "Easy 4 mi", "- 4mi easy"),
            Workout(82, PLAN, 4, "Easy 5 mi", "- 5mi easy"),
            Workout(83, PLAN, 6, "Long Run 8 mi", "- 8mi long"),
            Workout(84, PLAN, 8, "Easy 4 mi", "- 4mi easy"),
            Workout(91, OTHER, 2, "Other plan easy", "- 6mi easy"),
            Workout(92, OTHER, 9, "Other plan long", "- 9mi long"),
        )

    val events =
        workouts
            .filter { it.folderId == PLAN }
            .map { Event(it.id + EVENT_OFFSET, "WORKOUT", "${date(it.day)}T00:00:00", it.name, it.description, PLAN, it.id) }
            .toMutableList()
            .apply {
                add(Event(NOTE_ID, "NOTE", "2027-03-04T00:00:00", "Physio", null, null, null))
                add(Event(OTHER_EVENT_ID, "WORKOUT", "2027-03-10T00:00:00", "Old plan run", "- 3mi easy", OLD_FOLDER, 70))
            }

    fun date(day: Int): LocalDate = START.plusDays(day.toLong())

    fun event(workoutId: Long) = events.single { it.workoutId == workoutId }

    /**
     * The record of [PLAN], a Daniels plan requested from its Monday, as stored: workout 85 was moved onto today before,
     * so the verifier's id order leaves it out.
     */
    fun record(): PlanRecord =
        PlanRecord(
            PLAN,
            OWNER,
            OWNER,
            MethodId.DANIELS.name,
            requestedStartDate = START.toString(),
            movedWorkouts = mapOf(85L to "${date(2)}"),
        )

    fun storeRecord(record: PlanRecord? = record()) =
        store.update { it.copy(plans = listOfNotNull(record).associateBy { r -> r.folderId.toString() }) }

    fun session(vararg coached: String): AthleteSession =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER, *coached),
            AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}),
        )

    init {
        storeRecord()
        for (athlete in listOf(OWNER, COACHED)) {
            server.on(HttpMethod.Get, "/athlete/$athlete/training-plan") {
                val plan = if (athlete == OWNER) applied else null
                respondJson("""{"training_plan_id":$plan,"training_plan_start_date":"$START","timezone":${JsonPrimitive(timezone)}}""")
            }
            server.on(HttpMethod.Get, "/athlete/$athlete/activities") {
                val runs =
                    listOfNotNull(
                        """{"id":"r1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":4800,"paired_event_id":${EVENT_OFFSET + 80}}""",
                        """{"id":"r2","start_date_local":"2027-03-03T07:00:00","type":"Run","distance":4800}""".takeIf { runToday },
                    ).takeIf { athlete == OWNER }.orEmpty()
                respondJson(runs.joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Get, "/athlete/$athlete/events") { request ->
                if (failEventReads) return@on respondJson("{}", HttpStatusCode.BadRequest)
                val oldest = request.url.parameters["oldest"]
                val listed =
                    if (athlete ==
                        OWNER
                    ) {
                        events.filter { oldest == null || it.start.substringBefore('T') >= oldest }
                    } else {
                        emptyList()
                    }
                respondJson(listed.joinToString(",", "[", "]", transform = ::eventJson))
            }
        }
        server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
            if (failFolderReadsAfterWrites && server.writes().isNotEmpty()) return@on respondJson("{}", HttpStatusCode.BadRequest)
            respondJson(
                """[{"id":$PLAN,"name":"Spring plan","start_date_local":"${START}T00:00:00"},""" +
                    """{"id":$OTHER,"name":"Other plan","start_date_local":"${START}T00:00:00"}]""",
            )
        }
        server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") { request ->
            val folder = request.url.parameters["folderId"]?.toLong()
            respondJson(workouts.filter { folder == null || it.folderId == folder }.joinToString(",", "[", "]", transform = ::workoutJson))
        }
        server.on(HttpMethod.Put, "/athlete/$OWNER/workouts/\\d+") { request ->
            val body = lastBody(request)
            putGate?.let {
                putReached.complete(Unit)
                it.await()
            }
            val workout =
                workouts.single {
                    it.id ==
                        request.url.encodedPath
                            .substringAfterLast('/')
                            .toLong()
                }
            body["day"]?.let { workout.day = it.toInt() }
            body["name"]?.let { workout.name = it }
            body["description"]?.let { workout.description = it }
            respondJson(workoutJson(workout))
        }
        server.on(HttpMethod.Put, "/athlete/$OWNER/events/\\d+") { request ->
            val event =
                events.single {
                    it.id ==
                        request.url.encodedPath
                            .substringAfterLast('/')
                            .toLong()
                }
            val body = lastBody(request)
            val raw = rawBody(request)
            eventPutGate?.let {
                eventPutReached.complete(Unit)
                it.await()
            }
            eventPutFault?.let { throw it }
            if (rejectEventPut) return@on respondJson("{}", HttpStatusCode.BadRequest)
            if (!eventPutIgnored) body["start_date_local"]?.let { event.start = it }
            body["name"]?.let { event.name = it }
            body["description"]?.let { event.description = it }
            if ("category" in body) spanFields(event, raw)
            respondJson(eventJson(event))
        }
        // An availability event POST (availability SPEC F1) adds a span event to the owner's calendar.
        server.on(HttpMethod.Post, "/athlete/$OWNER/events") { request ->
            if (refuseSpanPost) return@on respondJson("{}", HttpStatusCode.BadRequest)
            // Answered as no span event, and kept nowhere: what was written is not known.
            if (spanPostLost) {
                return@on respondJson(
                    """{"id":${nextEventId++},"category":"NOTE","start_date_local":"2027-03-01T00:00:00"}""",
                )
            }
            val raw = rawBody(request)
            val event = Event(nextEventId++, "", "", "", null, null, null)
            spanFields(event, raw)
            event.end = event.end?.let { "${LocalDate.parse(it.take(DATE_LENGTH)).plusDays(storedEndShift)}T00:00:00" }
            raw["name"]?.jsonPrimitive?.content?.let { event.name = it }
            events += event
            respondJson(eventJson(event))
        }
        server.on(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+") { request ->
            eventRemovalGate?.let {
                eventRemovalReached.complete(Unit)
                it.await()
            }
            if (offlineOnEventRemoval) failEventReads = true
            if (refuseEventRemoval) return@on respondJson("{}", HttpStatusCode.BadRequest)
            val id = request.url.encodedPath.substringAfterLast('/')
            events.removeIf { "${it.id}" == id }
            respondJson("{}")
        }
        server.on(HttpMethod.Delete, "/athlete/$OWNER/workouts/\\d+") { request ->
            workoutRemovalGate?.let {
                workoutRemovalReached.complete(Unit)
                it.await()
            }
            if (refuseWorkoutRemoval) return@on respondJson("{}", HttpStatusCode.BadRequest)
            val id = request.url.encodedPath.substringAfterLast('/')
            workouts.removeIf { "${it.id}" == id }
            respondJson("{}")
        }
    }

    private suspend fun rawBody(request: HttpRequestData): JsonObject = Json.parseToJsonElement(request.bodyText()).jsonObject

    /** [event] given an availability body's category, dates, availability, cap and note, a JSON null clearing the cap. */
    private fun spanFields(
        event: Event,
        body: JsonObject,
    ) {
        val text = { key: String -> (body[key] as? JsonPrimitive)?.contentOrNull }
        event.category = text("category")!!
        event.start = text("start_date_local")!!
        event.end = text("end_date_local")
        event.availability = text("training_availability")
        event.cap = text("max_training_time")?.toInt()
        text("description")?.let { event.description = it }
    }

    private suspend fun lastBody(request: HttpRequestData): Map<String, String> =
        Json
            .parseToJsonElement(request.bodyText())
            .jsonObject
            .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull?.let { key to it } }
            .toMap()

    private fun workoutJson(w: Workout): String {
        val (miles, label) = Regex("""- (\d+)mi (\w+)""").find(w.description)!!.destructured
        val doc = """{"steps":[{"text":"$label","distance":${miles.toDouble() * METERS_PER_MILE}}]}"""
        return """{"id":${w.id},"folder_id":${w.folderId},"day":${w.day},"name":"${w.name}",""" +
            """"description":${JsonPrimitive(w.description)},"workout_doc":$doc}"""
    }

    private fun eventJson(e: Event): String =
        """{"id":${e.id},"category":"${e.category}","start_date_local":"${e.start}","name":"${e.name}",""" +
            """"description":${JsonPrimitive(e.description)},"plan_folder_id":${e.folderId},"plan_workout_id":${e.workoutId},""" +
            """"end_date_local":${JsonPrimitive(e.end)},"training_availability":${JsonPrimitive(e.availability)},""" +
            """"max_training_time":${e.cap},"can_train_sports":${e.sports?.joinToString(",", "[", "]") { "\"$it\"" }}}"""

    companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val PLAN = 8L
        const val OTHER = 9L
        const val OLD_FOLDER = 7L
        const val EVENT_OFFSET = 500L
        const val NOTE_ID = 600L
        const val OTHER_EVENT_ID = 700L
        const val METERS_PER_MILE = 1609.344
        const val DATE_LENGTH = 10
        val START: LocalDate = LocalDate.of(2027, 3, 1)
        val TODAY: LocalDate = LocalDate.of(2027, 3, 3)
    }
}
