package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.DesktopPreferencesAccess
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.RunVolumeRecord
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.RecordedRequest
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.syntheticSuggestion
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The move write path (move SPEC AC 76–96, 101–105, 141–143, 156) against a stateful synthetic intervals.icu: the
 * owner's folder from Mon 7 Dec 2026 and the coached athlete's calendar, every request asserted on the request log.
 */
class MoveServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val start = LocalDate.of(2026, 12, 7)

    // The app clock reads [now] whenever it is read, so a test may move it on past midnight.
    private var now: Instant = start.atTime(8, 0).toInstant(ZoneOffset.UTC)

    private fun clockIn(zone: ZoneId): Clock =
        object : Clock() {
            override fun getZone(): ZoneId = zone

            override fun withZone(zone: ZoneId): Clock = clockIn(zone)

            override fun instant(): Instant = now
        }

    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    private class Workout(
        val id: Long,
        var day: Int,
        var name: String,
        var description: String?,
    ) {
        /** The steps intervals.icu holds, as `workout_doc` JSON: parsed from [description] unless a PUT left them behind. */
        var doc: String? = null

        fun docJson(): String? = doc ?: docOf(description)
    }

    private class Event(
        val id: Long,
        var category: String,
        var start: String,
        var end: String?,
        var name: String?,
        var description: String?,
        var folderId: Long?,
        var workoutId: Long?,
        var trainingAvailability: String? = null,
        var externalId: String? = null,
    )

    /**
     * What a PUT does: answer and apply; refuse with a 400; answer an unreadable 2xx, applying the change or not; time out
     * after applying it or not; answer 429.
     */
    private enum class Put { OK, REJECT, UNREADABLE_APPLIED, UNREADABLE_IGNORED, TIMEOUT_APPLIED, TIMEOUT_IGNORED, BUSY }

    /** How the server keeps an event's plan link on a PUT: as sent, dropped, or pointing at another workout. */
    private enum class Link { KEPT, DROPPED, ELSEWHERE }

    /** A stateful stand-in for the owner's folder [FOLDER_ID] and the coached athlete's calendar. */
    private inner class Intervals {
        var appliedId: Long? = FOLDER_ID
        var ownerApplied: Long? = null
        var folderAthleteId: String? = OWNER
        var timezone: String? = "UTC"
        var link = Link.KEPT

        // A link kept differently for one event id than [link] says.
        val linkOf = mutableMapOf<Long, Link>()

        // What the server does to a workout or event once it applied a PUT, as a read-back sees it.
        var afterWorkoutPut: (Workout) -> Unit = {}
        var afterEventPut: (Event) -> Unit = {}
        var runToday = false
        var failReadBack = false

        // Whether the athlete's events fail to read once an event PUT was sent.
        var failEventReadsAfterPut = false

        // Whether workouts are listed with their parsed steps (`workout_doc`), so the rules see their volume.
        var steps = false

        // Whether a PUT's new description is parsed into new steps, or the workout keeps its old ones.
        var stepsFollow = true

        // The athlete's past runs, as `GET /activities` lists them, for an external plan's progression basis.
        var history = emptyList<String>()

        // Queued outcomes of the PUTs to a path; once used up, a PUT is OK.
        val puts = mutableMapOf<String, ArrayDeque<Put>>()

        val workouts =
            listOf(
                Workout(3001, 1, "Easy 4 mi", "- 4mi easy"),
                Workout(3002, 2, "Easy 5 mi", "- 5mi easy"),
                Workout(3003, 6, "Long Run 8 mi", "- 8mi long"),
                Workout(3004, 8, "Easy 4 mi", "- 4mi easy"),
                Workout(3005, 9, "Easy 5 mi", "- 5mi easy"),
                Workout(3006, 13, "Long Run 8 mi", "- 8mi long"),
            )
        val events =
            workouts
                .map {
                    Event(
                        it.id + EVENT_OFFSET,
                        "WORKOUT",
                        "${start.plusDays(it.day.toLong())}T00:00:00",
                        null,
                        it.name,
                        it.description,
                        FOLDER_ID,
                        it.id,
                    )
                }.toMutableList()

        init {
            server.on(HttpMethod.Get, "/athlete/$COACHED/training-plan") {
                respondJson("""{"training_plan_id":$appliedId,"training_plan_start_date":"$start","timezone":${JsonPrimitive(timezone)}}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") { respondJson("""{"training_plan_id":$ownerApplied}""") }
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                val athleteId = folderAthleteId?.let { ""","athlete_id":"$it"""" } ?: ""
                respondJson("""[{"id":$FOLDER_ID$athleteId,"name":"Winter block","start_date_local":"${start}T00:00:00"}]""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") {
                if (failReadBack && server.writes().isNotEmpty()) return@on respondJson("{}", HttpStatusCode.BadRequest)
                respondJson(
                    workouts.joinToString(",", "[", "]") {
                        val parsed = if (steps) it.docJson() else null
                        val doc = if (parsed == null) "" else ""","workout_doc":$parsed"""
                        """{"id":${it.id},"folder_id":$FOLDER_ID,"day":${it.day},"name":"${it.name}","description":${JsonPrimitive(
                            it.description,
                        )}$doc}"""
                    },
                )
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/events") { request ->
                if (failEventReadsAfterPut && server.writes().any { "/events/" in it.path }) {
                    return@on respondJson("{}", HttpStatusCode.BadRequest)
                }
                // Listed from `oldest` on, as intervals.icu lists them, so a read's window decides what it sees.
                val oldest = request.url.parameters["oldest"]
                val categories =
                    request.url.parameters["category"]
                        ?.split(",")
                        ?.toSet()
                val listed =
                    events.filter {
                        (oldest == null || it.start.substringBefore('T') >= oldest) &&
                            (categories == null || it.category in categories)
                    }
                respondJson(listed.joinToString(",", "[", "]") { eventJson(it) })
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/activities") {
                val today = LocalDate.ofInstant(now, ZoneOffset.UTC)
                val todays = if (runToday) listOf("""{"id":"r1","start_date_local":"${today}T06:30:00","type":"Run"}""") else emptyList()
                respondJson((history + todays).joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Put, "/athlete/$OWNER/workouts/\\d+") { request ->
                val path = request.url.encodedPath.substringAfter("/api/v1")
                val workout = workouts.single { it.id == path.substringAfterLast('/').toLong() }
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                put(path) {
                    // Parsed again from the new description, or kept as they were.
                    workout.doc = if (stepsFollow) null else workout.docJson()
                    body.string("name")?.let { workout.name = it }
                    if ("description" in body) workout.description = body.string("description")
                    body.string("day")?.let { workout.day = it.toInt() }
                    afterWorkoutPut(workout)
                }
            }
            server.on(HttpMethod.Put, "/athlete/$COACHED/events/\\d+") { request ->
                val path = request.url.encodedPath.substringAfter("/api/v1")
                val event = events.single { it.id == path.substringAfterLast('/').toLong() }
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                put(path, { eventJson(event) }) {
                    body.string("start_date_local")?.let { event.start = it }
                    body.string("end_date_local")?.let { event.end = it }
                    body.string("name")?.let { event.name = it }
                    if ("description" in body) event.description = body.string("description")
                    val kept = linkOf[event.id] ?: link
                    event.folderId = body.long("plan_folder_id").takeIf { kept != Link.DROPPED }
                    event.workoutId =
                        when (kept) {
                            Link.KEPT -> body.long("plan_workout_id")
                            Link.DROPPED -> null
                            Link.ELSEWHERE -> OTHER_WORKOUT_ID
                        }
                    afterEventPut(event)
                }
            }
        }

        private fun eventJson(it: Event) =
            """{"id":${it.id},"category":"${it.category}","start_date_local":"${it.start}","end_date_local":${JsonPrimitive(it.end)},""" +
                """"name":${JsonPrimitive(it.name)},"description":${JsonPrimitive(it.description)},""" +
                """"training_availability":${JsonPrimitive(it.trainingAvailability)},"external_id":${JsonPrimitive(it.externalId)},""" +
                """"plan_folder_id":${it.folderId},"plan_workout_id":${it.workoutId}}"""

        /** A PUT to [path] as queued: when it is OK, [apply] then answer [answer]'s body, as the updated object. */
        private fun io.ktor.client.engine.mock.MockRequestHandleScope.put(
            path: String,
            answer: () -> String = { "{\"id\":1}" },
            apply: () -> Unit,
        ) = when (puts[path]?.removeFirstOrNull() ?: Put.OK) {
            Put.OK -> {
                apply()
                respondJson(answer())
            }
            Put.REJECT -> respondJson("{}", HttpStatusCode.BadRequest)
            Put.UNREADABLE_APPLIED -> respondJson("not json").also { apply() }
            Put.UNREADABLE_IGNORED -> respondJson("not json")
            Put.TIMEOUT_APPLIED -> {
                apply()
                throw IOException("timed out")
            }
            Put.TIMEOUT_IGNORED -> throw IOException("timed out")
            Put.BUSY -> respondJson("{}", HttpStatusCode.TooManyRequests)
        }

        fun event(workoutId: Long) = events.single { it.id == workoutId + EVENT_OFFSET }
    }

    /** Runs of [miles] each on the Tuesday, Wednesday and Sunday of each of the [weeks] weeks before [start]. */
    private fun history(
        weeks: Int,
        vararg miles: Double,
    ): List<String> =
        (1..weeks).flatMap { w ->
            listOf(1L, 2L, 6L).zip(miles.toList()).map { (day, mi) ->
                val date = start.minusWeeks(w.toLong()).plusDays(day)
                """{"id":"h$w$day","start_date_local":"${date}T07:00:00","type":"Run","distance":${mi * METERS_PER_MILE},""" +
                    """"moving_time":${(mi * 540).toInt()}}"""
            }
        }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

    private fun record(athleteId: String = COACHED) =
        PlanRecord(FOLDER_ID, OWNER, athleteId, MethodId.DANIELS.name, requestedStartDate = start.toString())

    private lateinit var session: AthleteSession

    private fun service(
        record: PlanRecord? = record(),
        preferences: PreferencesAccess = DesktopPreferencesAccess(store, Dispatchers.IO),
    ): MoveService {
        store.update {
            it.copy(
                plans = listOfNotNull(record).associateBy { r -> r.folderId.toString() },
                athleteNames = mapOf(OWNER to "Ada Owner", COACHED to "Bea Coached"),
            )
        }
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), store, clockIn(ZoneOffset.UTC), {}, {}, preferences = preferences)
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return MoveService(session)
    }

    private suspend fun MoveService.ready(
        source: Long,
        destination: LocalDate,
    ): MovePreview = assertIs<MovePreviewResult.Ready>(preview(FOLDER_ID, source, destination)).preview

    private fun RecordedRequest.line() = "$method $path"

    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun writes() = server.writes().map { it.line() }

    private fun dec(day: Int) = LocalDate.of(2026, 12, day)

    @Test
    fun `missing safety history after preview refuses the move before any write`() =
        runTest {
            Intervals()
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            var unavailable = false
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences {
                        if (unavailable) throw PreferencesAccessException("safety history is missing")
                        return backing.load()
                    }
                }
            val service = service(preferences = access)
            val preview = service.ready(3002, dec(10))
            unavailable = true
            val failure = assertIs<MoveSaveResult.Failure>(service.save(preview, accepted = false, reason = ""))
            assertEquals(PREFERENCES_CALL, failure.failedCall)
            assertTrue("safety history is missing" in failure.message)
            assertTrue(writes().isEmpty())
        }

    @Test
    fun `a stale safety record after the move is reported as written but not stored`() =
        runTest {
            Intervals()
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences =
                        throw PreferencesAccessException("safety history changed")
                }
            val service = service(preferences = access)
            val preview = service.ready(3002, dec(10))
            val failure = assertIs<MoveSaveResult.Failure>(service.save(preview, accepted = false, reason = ""))
            assertEquals(PREFERENCES_CALL, failure.failedCall)
            assertTrue("move was written" in failure.message)
            assertTrue("safety history changed" in failure.message)
            assertTrue(writes().isNotEmpty())
        }

    @Test
    fun `AC 76 to 78, 84 to 86 and 141 a move sends the owner's workout PUT then the athlete's event PUT, and nothing else`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            assertEquals(emptyList(), preview.check.hardBlocks + preview.check.violations.map { it.label })

            val result = assertIs<MoveSaveResult.Success>(service.save(preview, accepted = false, reason = ""))

            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3002", "PUT /athlete/$COACHED/events/9002"), writes())
            val (workout, event) = server.writes().map { it.json() }
            assertEquals(setOf("name", "description", "day"), workout.keys)
            assertEquals(
                3,
                workout
                    .getValue("day")
                    .jsonPrimitive.content
                    .toInt(),
            )
            assertEquals("Easy 5 mi", workout.getValue("name").jsonPrimitive.content)
            assertEquals(setOf("start_date_local", "plan_folder_id", "plan_workout_id"), event.keys)
            assertEquals("2026-12-10T00:00:00", event.getValue("start_date_local").jsonPrimitive.content)
            assertEquals(listOf(FOLDER_ID, 3002L), listOf("plan_folder_id", "plan_workout_id").map { event.long(it) })
            assertTrue(server.writes().all { it.query.isEmpty() })
            assertEquals(
                listOf(CheckStatus.PASS, CheckStatus.PASS, CheckStatus.PASS),
                listOf(CheckNames.MOVE_WORKOUT, CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK).map { n ->
                    result.report.checks
                        .single { it.name == n }
                        .status
                },
            )
            // Every other workout keeps its day, name and description (AC 141).
            assertEquals(listOf(1, 3, 6, 8, 9, 13), intervals.workouts.map { it.day })
            assertEquals("- 5mi easy", intervals.workouts.single { it.id == 3002L }.description)
        }

    @Test
    fun `AC 79 a moved event keeps its time of day and shifts its end by the same days`() =
        runTest {
            val intervals = Intervals()
            intervals.event(3002).apply {
                start = "2026-12-09T07:30:00"
                end = "2026-12-10T00:00:00"
            }
            val service = service()

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(11)), false, ""))

            val event = server.writes().last().json()
            assertEquals("2026-12-11T07:30:00", event.getValue("start_date_local").jsonPrimitive.content)
            assertEquals("2026-12-12T00:00:00", event.getValue("end_date_local").jsonPrimitive.content)
        }

    @Test
    fun `AC 80 to 82 a swap rewrites both workout slots then both events in place, each with the other's session`() =
        runTest {
            val intervals = Intervals()
            intervals.event(3002).name = "Easy 5 mi (calendar)"
            val service = service()
            val preview = service.ready(3001, dec(9))
            assertEquals(2, preview.check.changes.size)

            // The calendar names event b otherwise than its workout, so only the calendar check, not the move's, fails.
            val result = assertIs<MoveSaveResult.VerificationFailed>(service.save(preview, false, ""))
            assertEquals(listOf(CheckNames.CALENDAR), result.report.failing.map { it.name })

            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/3001",
                    "PUT /athlete/$OWNER/workouts/3002",
                    "PUT /athlete/$COACHED/events/9001",
                    "PUT /athlete/$COACHED/events/9002",
                ),
                writes(),
            )
            val (a, b, ea, eb) = server.writes().map { it.json() }
            assertEquals(mapOf("name" to "Easy 5 mi", "description" to "- 5mi easy"), a.mapValues { it.value.jsonPrimitive.content })
            assertEquals(mapOf("name" to "Easy 4 mi", "description" to "- 4mi easy"), b.mapValues { it.value.jsonPrimitive.content })
            assertEquals("Easy 5 mi (calendar)", ea.string("name"))
            assertEquals(listOf(FOLDER_ID, 3001L), listOf(ea.long("plan_folder_id"), ea.long("plan_workout_id")))
            assertEquals("Easy 4 mi", eb.string("name"))
            assertEquals(3002L, eb.long("plan_workout_id"))
            assertTrue(listOf(a, b, ea, eb).none { "day" in it || "start_date_local" in it }, "${server.writes()}")
            // Slots keep their ids and days; the calendar keeps its dates.
            assertEquals(listOf(1, 2), intervals.workouts.take(2).map { it.day })
            assertEquals("2026-12-08T00:00:00", intervals.event(3001).start)
        }

    @Test
    fun `availability AC 113 a move onto a recorded deleted workout's date, its folder still holding it, is a move and verifies`() =
        runTest {
            val intervals = Intervals()
            // Workout 3002 on Wed 9 Dec was deleted from the calendar; the folder delete failed, so the folder still holds it.
            intervals.events.remove(intervals.event(3002))
            val deleted = DeletedWorkoutRecord("${dec(9)}", COACHED, 3002 + EVENT_OFFSET, DeletionState.EVENT_REMOVED)
            val service = service(record().copy(deletedWorkouts = mapOf(3002L to deleted)))
            val preview = service.ready(3001, dec(9))
            assertEquals(1, preview.check.changes.size)

            assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "test"))

            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3001", "PUT /athlete/$COACHED/events/9001"), writes())
            assertEquals(2, intervals.workouts.single { it.id == 3001L }.day)
        }

    @Test
    fun `QA-6 a swap on a km plan writes each slot the other's km session, verifies, and the record keeps its unit`() =
        runTest {
            val intervals = Intervals().apply { steps = true }
            val km = listOf("6.4" to "easy", "8" to "easy", "12.8" to "long")
            intervals.workouts.forEachIndexed { i, w ->
                val (amount, label) = km[i % km.size]
                w.name = if (label == "long") "Long Run $amount km" else "Easy $amount km"
                w.description = "- ${amount}km $label"
                intervals.event(w.id).name = w.name
                intervals.event(w.id).description = w.description
            }
            val service = service(record().copy(distanceUnit = DistanceUnit.KM.name))

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(9)), true, "test"))

            val (a, b) = server.writes().take(2).map { it.json() }
            assertEquals(mapOf("name" to "Easy 8 km", "description" to "- 8km easy"), a.mapValues { it.value.jsonPrimitive.content })
            assertEquals(mapOf("name" to "Easy 6.4 km", "description" to "- 6.4km easy"), b.mapValues { it.value.jsonPrimitive.content })
            val stored = store.load().plans.getValue(FOLDER_ID.toString())
            assertEquals(DistanceUnit.KM, stored.planUnit)
        }

    @Test
    fun `AC 83 and 104 a move on an unapplied plan writes the workout only and skips the event checks`() =
        runTest {
            Intervals().appliedId = null
            val service = service()

            val result = assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3002"), writes())
            val skipped = result.report.checks.filter { it.status == CheckStatus.SKIPPED && it.name in MOVE_CHECKS }
            assertEquals(listOf(CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK, CheckNames.DUPLICATE_EVENT), skipped.map { it.name })
            assertTrue(skipped.all { it.detail == "plan not applied" })
        }

    @Test
    fun `AC 87 while a write for the athlete is in flight Save is Busy and sends nothing`() =
        runTest {
            Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val other =
                async {
                    session.writes.runOrBusy(COACHED, Unit) {
                        started.complete(Unit)
                        release.await()
                    }
                }
            started.await()

            assertEquals(MoveSaveResult.Busy, service.save(preview, false, ""))
            release.complete(Unit)
            other.await()
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 88 an event field changed since the preview makes Save Stale with a fresh preview, and nothing is sent`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            intervals.event(3002).description = "- 6mi easy"

            val stale = assertIs<MoveSaveResult.Stale>(service.save(preview, false, ""))

            assertTrue(stale.refreshedPreview.snapshotFingerprint != preview.snapshotFingerprint)
            assertEquals(emptyList(), writes())
        }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "another folder workout's name", "another folder workout's day", "the plan record", "whether the plan is applied",
            "the event's category", "the event's start", "the event's end", "the event's name", "the event's plan folder",
            "the event's plan workout",
        ],
    )
    fun `AC 88 any checked input or overwritten event field changed since the preview makes Save Stale, sending nothing`(change: String) =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            val event = intervals.event(3002)
            when (change) {
                "another folder workout's name" -> intervals.workouts.single { it.id == 3005L }.name = "Easy 6 mi"
                "another folder workout's day" -> intervals.workouts.single { it.id == 3006L }.day = 12
                "the plan record" -> store.update { p -> p.copy(plans = p.plans.mapValues { it.value.copy(runsPerWeek = 4) }) }
                "whether the plan is applied" -> intervals.appliedId = null
                "the event's category" -> event.category = "NOTE"
                "the event's start" -> event.start = "2026-12-09T07:00:00"
                "the event's end" -> event.end = "2026-12-10T00:00:00"
                "the event's name" -> event.name = "Easy 5 mi (moved by hand)"
                "the event's plan folder" -> event.folderId = 999
                "the event's plan workout" -> event.workoutId = 3001
                else -> error(change)
            }

            val stale = assertIs<MoveSaveResult.Stale>(service.save(preview, false, ""))

            assertTrue(stale.refreshedPreview.snapshotFingerprint != preview.snapshotFingerprint, change)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `Save writes the move checked again under the lock, never a preview's altered or borrowed check`() =
        runTest {
            Intervals()
            val service = service()
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-10", "2026-12-10"))) }
            val past = service.ready(3002, dec(5))
            val violating = service.ready(3002, dec(10))
            val other = service.ready(3002, dec(11))

            // A hard block or a violation cleared from the preview's check is checked again, and the preview is Stale.
            val unblocked = past.copy(check = past.check.copy(hardBlocks = emptyList()))
            val blocked = assertIs<MoveSaveResult.Stale>(service.save(unblocked, false, ""))
            assertEquals(past.check.hardBlocks, blocked.refreshedPreview.check.hardBlocks)
            assertTrue(MoveCheck.PAST in past.check.hardBlocks, "${past.check.hardBlocks}")
            val cleared = violating.copy(check = violating.check.copy(violations = emptyList()))
            assertEquals(listOf("Unavailable day"), assertIs<MoveSaveResult.Stale>(service.save(cleared, false, "")).labels())
            // Another destination's check, carried by this preview's fingerprint, is not written to either day.
            assertIs<MoveSaveResult.Stale>(service.save(other.copy(check = violating.check), true, "reason"))
            assertIs<MoveSaveResult.Stale>(service.save(violating.copy(check = other.check), true, "reason"))
            assertEquals(emptyList(), writes())
            assertIs<MoveSaveResult.Success>(service.save(other, false, ""))
        }

    private fun MoveSaveResult.Stale.labels() = refreshedPreview.check.violations.map { it.label }

    @Test
    fun `AC 90 a preview from 23 59 is Stale after athlete-local midnight, checked again for the new day, with nothing sent`() =
        runTest {
            now = dec(9).atTime(23, 59).toInstant(ZoneOffset.UTC)
            Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            assertEquals(emptyList(), preview.check.hardBlocks)
            now = dec(10).atStartOfDay().toInstant(ZoneOffset.UTC)

            val stale = assertIs<MoveSaveResult.Stale>(service.save(preview, false, ""))

            assertEquals(listOf(MoveCheck.PAST), stale.refreshedPreview.check.hardBlocks)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 91 a run completed today after the preview stops a move of today's workout with the ran-today block`() =
        runTest {
            now = dec(9).atTime(8, 0).toInstant(ZoneOffset.UTC)
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            intervals.runToday = true

            val stale = assertIs<MoveSaveResult.Stale>(service.save(preview, false, ""))

            assertEquals(listOf("You've already run today; today's workout stays."), stale.refreshedPreview.check.hardBlocks)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 156 an away period added after the preview makes Save Stale with the unavailable day in the fresh check`() =
        runTest {
            Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-10", "2026-12-10", note = "Trip"))) }

            val stale = assertIs<MoveSaveResult.Stale>(service.save(preview, true, "fine"))

            assertEquals(
                listOf("Unavailable day"),
                stale.refreshedPreview.check.violations
                    .map { it.label },
            )
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 6 and 92 a plan another connected athlete has applied is disabled, and refused at Save with nothing sent`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            intervals.ownerApplied = FOLDER_ID
            val reason = "This plan is also applied to Ada Owner; moving it would leave their calendar out of step."

            assertEquals(MoveSaveResult.NotWritable(reason), service.save(preview, false, ""))
            assertEquals(MovePreviewResult.Disabled(reason), service.preview(FOLDER_ID, 3002, dec(10)))
            assertEquals(MoveEntryStatus.Disabled(reason), service.entryStatus(FOLDER_ID, 3002))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `an unowned folder is refused at Save without reading details or sending a write`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(3002, dec(10))
            intervals.folderAthleteId = null
            val requests = server.requests.size

            assertEquals(MoveSaveResult.NotWritable(MoveService.NOT_FOUND), service.save(preview, true, "reason"))

            assertEquals(emptyList(), writes())
            assertEquals(
                listOf("/athlete/$COACHED/training-plan", "/athlete/$OWNER/folders"),
                server.requests.drop(requests).map { it.path },
            )
        }

    @Test
    fun `AC 7, 8 and 10 a plan with no record, another athlete's unapplied plan or no time zone disables Move`() =
        runTest {
            val intervals = Intervals()

            assertEquals(
                MoveEntryStatus.Disabled("Choose this plan's method to move its workouts."),
                service(null).entryStatus(FOLDER_ID, 3002),
            )
            intervals.appliedId = null
            assertEquals(
                MoveEntryStatus.Disabled("This plan belongs to Ada Owner; select Ada Owner to move its workouts."),
                service(record(OWNER)).entryStatus(FOLDER_ID, 3002),
            )
            intervals.appliedId = FOLDER_ID
            intervals.timezone = "Not/AZone"
            assertEquals(
                MoveEntryStatus.Disabled("Set your time zone in intervals.icu to move workouts."),
                service().entryStatus(FOLDER_ID, 3002),
            )
            intervals.timezone = "UTC"
            assertEquals(MoveEntryStatus.Enabled, service().entryStatus(FOLDER_ID, 3002))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 2 and 9 a past workout, and today's once the athlete has run, has no enabled Move`() =
        runTest {
            now = dec(9).atTime(8, 0).toInstant(ZoneOffset.UTC)
            val intervals = Intervals()
            val service = service()

            assertEquals(MoveEntryStatus.Disabled(MoveCheck.PAST), service.entryStatus(FOLDER_ID, 3001))
            assertEquals(MoveEntryStatus.Enabled, service.entryStatus(FOLDER_ID, 3002))
            intervals.runToday = true
            assertEquals(MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY), service.entryStatus(FOLDER_ID, 3002))
        }

    @Test
    fun `AC 28 and 65 a hard block, or a violation not accepted with a reason, is never written`() =
        runTest {
            Intervals()
            val service = service()
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-10", "2026-12-10"))) }
            val violating = service.ready(3002, dec(10))

            assertIs<MoveSaveResult.NotWritable>(service.save(service.ready(3002, dec(5)), true, "reason"))
            assertEquals(MoveSaveResult.NotWritable(MoveService.DEVIATION_NEEDED), service.save(violating, false, "reason"))
            assertEquals(MoveSaveResult.NotWritable(MoveService.DEVIATION_NEEDED), service.save(violating, true, "  "))
            assertEquals(emptyList(), writes())
            assertIs<MoveSaveResult.Success>(service.save(violating, true, "Trip cancelled"))
        }

    @Test
    fun `AC 93 an event PUT refused after the workout PUT restores the workout's day, and the failure names the event call`() =
        runTest {
            val intervals = Intervals()
            intervals.puts["/athlete/$COACHED/events/9002"] = ArrayDeque(listOf(Put.REJECT))
            val service = service()

            val failure = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals("PUT /athlete/$COACHED/events/9002", failure.failedCall)
            assertTrue("Restored workout 3002" in failure.message, failure.message)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/3002", "PUT /athlete/$COACHED/events/9002", "PUT /athlete/$OWNER/workouts/3002"),
                writes(),
            )
            assertEquals(
                2L,
                server
                    .writes()
                    .last()
                    .json()
                    .long("day"),
            )
            assertEquals(2, intervals.workouts.single { it.id == 3002L }.day)
        }

    @Test
    fun `AC 94 a refused swap PUT restores each object already written, with pre-swap values, last written first`() =
        runTest {
            val intervals = Intervals()
            intervals.puts["/athlete/$COACHED/events/9002"] = ArrayDeque(listOf(Put.REJECT))
            val service = service()

            assertIs<MoveSaveResult.Failure>(service.save(service.ready(3001, dec(9)), false, ""))

            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/3001",
                    "PUT /athlete/$OWNER/workouts/3002",
                    "PUT /athlete/$COACHED/events/9001",
                    "PUT /athlete/$COACHED/events/9002",
                    "PUT /athlete/$COACHED/events/9001",
                    "PUT /athlete/$OWNER/workouts/3002",
                    "PUT /athlete/$OWNER/workouts/3001",
                ),
                writes(),
            )
            assertEquals(listOf("Easy 4 mi", "Easy 5 mi"), intervals.workouts.take(2).map { it.name })
            assertEquals(listOf("Easy 4 mi", "Easy 5 mi"), listOf(intervals.event(3001).name, intervals.event(3002).name))
        }

    @Test
    fun `AC 95 a PUT that may have landed is read once, landed the move goes on, not landed what was written is restored`() =
        runTest {
            val intervals = Intervals()
            intervals.puts["/athlete/$COACHED/events/9002"] = ArrayDeque(listOf(Put.UNREADABLE_APPLIED, Put.UNREADABLE_IGNORED))
            val service = service()

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            assertEquals(2, server.writes().size)

            val back = service.ready(3002, dec(11))
            val failure = assertIs<MoveSaveResult.Failure>(service.save(back, false, ""))
            assertTrue("Restored workout 3002" in failure.message, failure.message)
            assertEquals(3, intervals.workouts.single { it.id == 3002L }.day)
            assertEquals("2026-12-10T00:00:00", intervals.event(3002).start)
        }

    @Test
    fun `AC 96 a failed restore names the workout and the event that now disagree, with both dates`() =
        runTest {
            val intervals = Intervals()
            intervals.puts["/athlete/$COACHED/events/9002"] = ArrayDeque(listOf(Put.REJECT))
            intervals.puts["/athlete/$OWNER/workouts/3002"] = ArrayDeque(listOf(Put.OK, Put.REJECT))
            val service = service()

            val failure = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(10)), false, ""))

            assertTrue("workout 3002 on Thu 10 Dec 2026" in failure.message, failure.message)
            assertTrue("event 9002 on Wed 9 Dec 2026" in failure.message, failure.message)
        }

    private val ceilingRule = "Weekly volume within the ceiling and the safe build rate"

    private fun MovePreview.ceilingWeeks() = check.violations.filter { it.label == ceilingRule }.map { it.weekMonday?.toJavaLocalDate() }

    @Test
    fun `AC 56 and 60 a generated plan is held to its stored ceiling, unapplied or under a higher athlete override`() =
        runTest {
            // AC 60's fixture: the week of Mon 7 Dec plans 28 mi under a 30 mi stored ceiling; Tue 15 Dec's 4 mi moves in.
            val intervals = Intervals().apply { steps = true }
            listOf("- 8mi easy", "- 7mi easy", "- 13mi long").forEachIndexed { i, d -> intervals.workouts[i].description = d }
            intervals.appliedId = null
            val service = service(record().copy(peakCeiling = mi(30.0)))

            assertEquals(listOf(dec(7)), service.ready(3004, dec(10)).ceilingWeeks())
            intervals.appliedId = FOLDER_ID
            store.updateAthlete(COACHED) { it.copy(volumeCeilingMeters = mi(40.0)) }
            assertEquals(listOf(dec(7)), service.ready(3004, dec(10)).ceilingWeeks())
            // Under a 33 mi ceiling the 32 mi week fits: the ceiling, not the build rate, lists it.
            assertEquals(emptyList(), service(record().copy(peakCeiling = mi(33.0))).ready(3004, dec(10)).ceilingWeeks())
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `AC 64 an external plan's rule table walks from the athlete's history, as the analysis builds their basis`() =
        runTest {
            // The athlete has run 17 mi a week; Tue 15 Dec's 4 mi lifts the 17 mi week of Mon 7 Dec to 21 mi, past the
            // 20 mi one build rise of 3 runs allows.
            val intervals = Intervals().apply { steps = true }
            intervals.appliedId = null
            intervals.history = history(8, 4.0, 5.0, 8.0)
            val service = service(record().copy(origin = PlanOrigin.EXTERNAL, requestedStartDate = null))

            assertEquals(listOf(dec(7)), service.ready(3004, dec(10)).ceilingWeeks())
            // With no history the first week sets the level unchecked, so it would not be listed.
            intervals.history = emptyList()
            assertEquals(emptyList(), service.ready(3004, dec(10)).ceilingWeeks())
        }

    @Test
    fun `an external move reads old NORMAL injury markers outside the ordinary event window`() =
        runTest {
            // This marked report starts outside the ordinary read but covers today's zero weeks through its report date.
            val intervals = Intervals().apply { steps = true }
            intervals.appliedId = null
            intervals.history = history(8, 4.0, 5.0, 8.0).filterNot { """"id":"h1""" in it }
            val service = service(record().copy(origin = PlanOrigin.EXTERNAL, requestedStartDate = null))
            val unhurt = service.ready(3004, dec(10)).check.violations
            intervals.events +=
                Event(
                    8000,
                    "INJURED",
                    "${start.minusDays(400)}T00:00:00",
                    "${start.plusDays(1)}T00:00:00",
                    "Old injury",
                    null,
                    null,
                    null,
                    "NORMAL",
                    "runningcoach:injury:v1:active:old-report",
                )

            val hurt = service.ready(3004, dec(10)).check.violations

            assertTrue(unhurt != hurt, "The active report changes rule findings for the covered zero week: $unhurt vs $hurt")
            val reads = server.requests.filter { it.path == "/athlete/$COACHED/events" }
            val ordinary = reads.last { it.query["category"] == null }
            assertEquals(start.minusDays(28 + 365).toString(), ordinary.query["oldest"])
            val reports = reads.last { it.query["category"] == "INJURED,SICK" }
            assertEquals(start.minusDays(3650).toString(), reports.query["oldest"])
            assertEquals(start.toString(), reports.query["newest"])
        }

    @Test
    fun `AC 95 a PUT whose retries end in 429 after an attempt that timed out is read back before anything is restored`() =
        runTest {
            val intervals = Intervals()
            val event = "/athlete/$COACHED/events/9002"
            intervals.puts[event] = ArrayDeque(listOf(Put.TIMEOUT_APPLIED) + List(4) { Put.BUSY })
            val service = service()

            // The first attempt landed: the move goes on, and the workout and its event agree.
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3002") + List(5) { "PUT $event" }, writes())
            assertEquals(3, intervals.workouts.single { it.id == 3002L }.day)
            assertEquals("2026-12-10T00:00:00", intervals.event(3002).start)

            // None landed: the workout is restored, and the two still agree.
            intervals.puts[event] = ArrayDeque(listOf(Put.TIMEOUT_IGNORED) + List(4) { Put.BUSY })
            val restored = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(11)), false, ""))
            assertTrue("Restored workout 3002" in restored.message, restored.message)
            assertEquals(3, intervals.workouts.single { it.id == 3002L }.day)
            assertEquals("2026-12-10T00:00:00", intervals.event(3002).start)
        }

    @Test
    fun `AC 95 and 96 a PUT that may have landed but cannot be read is restored too, and a failed restore names the disagreement`() =
        runTest {
            val intervals = Intervals()
            intervals.failEventReadsAfterPut = true
            intervals.puts["/athlete/$COACHED/events/9002"] = ArrayDeque(listOf(Put.TIMEOUT_APPLIED) + List(9) { Put.BUSY })
            val service = service()

            val failure = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(10)), false, ""))

            assertTrue("Restoring event 9002 failed" in failure.message, failure.message)
            assertTrue("workout 3002 on Wed 9 Dec 2026, event 9002 on Thu 10 Dec 2026" in failure.message, failure.message)
            assertEquals(2, intervals.workouts.single { it.id == 3002L }.day)
            assertEquals("2026-12-10T00:00:00", intervals.event(3002).start)
        }

    @Test
    fun `AC 93 a move whose workout PUT is refused writes nothing and sends no event PUT`() =
        runTest {
            val intervals = Intervals()
            intervals.puts["/athlete/$OWNER/workouts/3002"] = ArrayDeque(listOf(Put.REJECT))
            val service = service()

            val failure = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(10)), false, ""))

            assertTrue(failure.message.endsWith("Nothing was written."), failure.message)
            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3002"), writes())
            assertEquals("2026-12-09T00:00:00", intervals.event(3002).start)
        }

    @ParameterizedTest(name = "{0} at PUT {1}")
    @CsvSource(
        "REJECT, 0",
        "REJECT, 1",
        "REJECT, 2",
        "REJECT, 3",
        "UNREADABLE_IGNORED, 0",
        "UNREADABLE_IGNORED, 1",
        "UNREADABLE_IGNORED, 2",
        "UNREADABLE_IGNORED, 3",
        "TIMEOUT_IGNORED, 1",
        "TIMEOUT_IGNORED, 3",
        "UNREADABLE_APPLIED, 0",
        "UNREADABLE_APPLIED, 1",
        "UNREADABLE_APPLIED, 2",
        "UNREADABLE_APPLIED, 3",
    )
    fun `AC 94 and 95 a swap PUT failing at any point is read once, then goes on if it landed, else restores what was written last first`(
        kind: String,
        position: Int,
    ) = runTest {
        val intervals = Intervals()
        val paths =
            listOf(
                "/athlete/$OWNER/workouts/3001",
                "/athlete/$OWNER/workouts/3002",
                "/athlete/$COACHED/events/9001",
                "/athlete/$COACHED/events/9002",
            )
        val put = Put.valueOf(kind)
        intervals.puts[paths[position]] = ArrayDeque(listOf(put) + List(4) { put }.takeIf { put == Put.TIMEOUT_IGNORED }.orEmpty())
        val service = service()

        val result = service.save(service.ready(3001, dec(9)), false, "")

        val names = { intervals.workouts.take(2).map { it.name } + listOf(intervals.event(3001).name, intervals.event(3002).name) }
        if (put == Put.UNREADABLE_APPLIED) {
            assertIs<MoveSaveResult.Success>(result)
            assertEquals(paths.map { "PUT $it" }, writes())
            assertEquals(listOf("Easy 5 mi", "Easy 4 mi", "Easy 5 mi", "Easy 4 mi"), names())
            return@runTest
        }
        val failure = assertIs<MoveSaveResult.Failure>(result)
        assertEquals("PUT ${paths[position]}", failure.failedCall)
        val attempts = if (put == Put.TIMEOUT_IGNORED) 5 else 1
        val expected = paths.take(position) + List(attempts) { paths[position] } + paths.take(position).reversed()
        assertEquals(expected.map { "PUT $it" }, writes())
        assertEquals(listOf("Easy 4 mi", "Easy 5 mi", "Easy 4 mi", "Easy 5 mi"), names())
        // The failed object is read once, after its last attempt and before the first restoring PUT.
        val failedAt = server.requests.indexOfLast { it.method == "PUT" && it.path == paths[position] }
        val read = server.requests.drop(failedAt + 1).takeWhile { it.method == "GET" }
        assertEquals(listOf(paths[position].substringBeforeLast('/')), read.map { it.path })
        if (position == 0) assertTrue(failure.message.endsWith("Nothing was written."), failure.message)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "workout day", "workout name", "workout description", "event date", "event name", "event description", "event category",
            "event id",
        ],
    )
    fun `AC 98 and 99 a moved slot or event that reads back otherwise fails its check`(field: String) =
        runTest {
            val intervals = Intervals()
            when (field) {
                "workout day" -> intervals.afterWorkoutPut = { it.day = 4 }
                "workout name" -> intervals.afterWorkoutPut = { it.name = "Easy" }
                "workout description" -> intervals.afterWorkoutPut = { it.description = "- 5mi steady" }
                "event date" -> intervals.afterEventPut = { it.start = "2026-12-11T00:00:00" }
                "event name" -> intervals.afterEventPut = { it.name = "Easy" }
                "event description" -> intervals.afterEventPut = { it.description = "- 5mi steady" }
                "event category" -> intervals.afterEventPut = { it.category = "NOTE" }
                "event id" ->
                    intervals.afterEventPut = { e ->
                        intervals.events[intervals.events.indexOf(e)] =
                            Event(e.id + 100, e.category, e.start, e.end, e.name, e.description, e.folderId, e.workoutId)
                    }
                else -> error(field)
            }
            val service = service()

            val result = service.save(service.ready(3002, dec(10)), false, "")
            val failed = assertIs<MoveSaveResult.VerificationFailed>(result, "$result")

            val expected =
                when (field) {
                    "event id" -> listOf(CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK)
                    else -> listOf(if (field.startsWith("workout")) CheckNames.MOVE_WORKOUT else CheckNames.MOVE_EVENT)
                }
            // The calendar check fails too wherever the slot and its event now disagree.
            assertEquals(
                expected,
                failed.report.failing
                    .map { it.name }
                    .filter { it in MOVE_CHECKS },
            )
        }

    /** The external folder's Tue 15 and Wed 16 Dec workouts dated the other way round, so their ids no longer ascend by day. */
    private fun Intervals.outOfOrder() {
        workouts[3].day = 9
        workouts[4].day = 8
        event(3004).start = "2026-12-16T00:00:00"
        event(3005).start = "2026-12-15T00:00:00"
    }

    private val externalRecord get() = record().copy(origin = PlanOrigin.EXTERNAL, requestedStartDate = null)

    @Test
    fun `move C COR-5 a folder check failing before the move, as an external folder's id order, is INFO and the move succeeds`() =
        runTest {
            Intervals().outOfOrder()
            val service = service(externalRecord)

            val result = assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))

            val idOrder = result.report.checks.single { it.name == CheckNames.ID_ORDER }
            assertEquals(CheckStatus.INFO, idOrder.status)
            assertEquals(
                "pre-existing: workout 3004 on day 9 has a smaller id than workout 3005 on day 8",
                idOrder.detail,
            )
        }

    @Test
    fun `move C COR-5 a problem the move caused still fails beside a pre-existing one`() =
        runTest {
            val intervals = Intervals().apply { outOfOrder() }
            intervals.afterEventPut = { it.start = "2026-12-11T00:00:00" }
            val service = service(externalRecord)

            val failed = assertIs<MoveSaveResult.VerificationFailed>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals(
                listOf(CheckNames.MOVE_EVENT),
                failed.report.failing
                    .map { it.name }
                    .filter { it in MOVE_CHECKS },
            )
            assertEquals(
                CheckStatus.INFO,
                failed.report.checks
                    .single { it.name == CheckNames.ID_ORDER }
                    .status,
            )
        }

    @Test
    fun `move C COR-5 the calendar is compared on the moved dates only, so an untouched event renamed between them passes`() =
        runTest {
            val intervals = Intervals()
            // Wed 16 Dec's event, between the moved dates, was renamed in intervals.icu.
            intervals.event(3005).name = "Renamed by hand"
            val service = service()

            // Tue 8 Dec's Easy 4 mi onto Thu 17 Dec.
            val result = assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(17)), false, ""))

            assertEquals(
                CheckStatus.PASS,
                result.report.checks
                    .single { it.name == CheckNames.CALENDAR }
                    .status,
            )
        }

    @Test
    fun `move C COR-5 an old duplicate event on a moved date is pre-existing on the duplicate-event and calendar checks`() =
        runTest {
            val intervals = Intervals()
            // A second event of Wed 9 Dec's run, left on Thu 10 Dec.
            intervals.events += Event(7000, "WORKOUT", "2026-12-10T00:00:00", null, "Easy 5 mi", "- 5mi easy", FOLDER_ID, 3002)
            val service = service()

            // Tue 8 Dec's Easy 4 mi onto Thu 10 Dec.
            val result = assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(10)), false, ""))

            val checks = result.report.checks.associateBy { it.name }
            for (name in listOf(CheckNames.DUPLICATE_EVENT, CheckNames.CALENDAR)) {
                assertEquals(CheckStatus.INFO, checks.getValue(name).status, "$name")
                assertTrue(checks.getValue(name).detail.startsWith("pre-existing: "), checks.getValue(name).detail)
            }
        }

    @Test
    fun `AC 97 the read-back reads the athlete's events from the earliest to the latest moved date, for a move and a swap`() =
        runTest {
            Intervals()
            val service = service()
            val range = {
                server.requests.last { it.method == "GET" && it.path == "/athlete/$COACHED/events" }.query.let {
                    it["oldest"] to it["newest"]
                }
            }

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            assertEquals("2026-12-09" to "2026-12-10", range())
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(10)), false, ""))
            assertEquals("2026-12-08" to "2026-12-10", range())
        }

    @Test
    fun `a swap whose steps did not follow the new description is written but not verified, never a Success`() =
        runTest {
            val intervals = Intervals().apply { steps = true }
            // Keep the synthetic 8 mi long run on Sun 13 Dec below the spike cap after the 6 mi Tue move.
            val recent = 12.0 * METERS_PER_MILE
            val record =
                record().copy(
                    basis =
                        ProgressionBasisRecord(
                            currentVolume = recent,
                            recentLongestRun = recent,
                            recentRuns = listOf(RunVolumeRecord(start.minusDays(1).toString(), recent)),
                        ),
                )
            intervals.workouts[1].description = "- 6mi easy"
            val service = service(record)
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(9)), true, "test"))

            intervals.stepsFollow = false
            val failed = assertIs<MoveSaveResult.VerificationFailed>(service.save(service.ready(3001, dec(9)), true, "test"))

            val check = failed.report.checks.single { it.name == CheckNames.MOVE_WORKOUT }
            assertEquals(CheckStatus.FAIL to "workout 3001, 3002 written but steps did not follow", check.status to check.detail)
        }

    @Test
    fun `AC 101 a moved event read back without its plan link is matched by id in the plan record, and the move succeeds`() =
        runTest {
            Intervals().link = Link.DROPPED
            val service = service()

            val result = assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))

            val link = result.report.checks.single { it.name == CheckNames.EVENT_LINK }
            assertEquals(CheckStatus.INFO to "plan link dropped; matched by event id", link.status to link.detail)
            assertEquals(
                mapOf(9002L to MovedEventRecord(3002L, COACHED)),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .movedEvents,
            )
        }

    @ParameterizedTest
    @ValueSource(strings = ["KEPT", "DROPPED"])
    fun `move C TEST-1 AC 153 after a saved move an Accept on the moved workout edits its one event in place, adding none`(kept: String) =
        runTest {
            val intervals = Intervals().apply { link = Link.valueOf(kept) }
            val service = service()

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            val record = storedRecord()
            assertEquals(mapOf(3002L to "2026-12-10"), record.movedWorkouts)
            // An event that kept its links needs no map; one that dropped them is found only through it (AC 101).
            val mapped = if (kept == "DROPPED") mapOf(9002L to MovedEventRecord(3002, COACHED)) else emptyMap()
            assertEquals(mapped, record.movedEvents)
            val moveWrites = writes()
            val eventCount = intervals.events.size

            // An edit of the moved run, now Thu 10 Dec, built from the folder and record as an analysis reads them after the move.
            val workouts = session.folderWorkouts(FOLDER_ID)
            val prefs = store.load()
            val context =
                AcceptContext(
                    folderId = FOLDER_ID,
                    method = DanielsMethod(),
                    raceDate = null,
                    expectedWorkoutCount = workouts.size,
                    preEditLongRunFlagged = 0,
                    preEditStartDate = start.toKotlinLocalDate(),
                    analysedWorkouts = workouts,
                    analysedSettings = prefs.settings(COACHED).forAccept(),
                    analysedRecord = prefs.plans.getValue(FOLDER_ID.toString()),
                )
            val target = workouts.single { it.id == 3002L }
            val edit =
                syntheticSuggestion(
                    ruleId = "§6 rule 1",
                    targetWorkoutId = target.id,
                    targetDate = dec(10),
                    before = RulesEngine.snapshot(target),
                    after = WorkoutSnapshot(target.name, null, "- 4mi easy"),
                )

            val result = AcceptService(session, VerificationRunner(session)).accept(edit, context, COACHED)

            assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
            assertEquals(moveWrites + listOf("PUT /athlete/$OWNER/workouts/3002", "PUT /athlete/$COACHED/events/9002"), writes())
            val event = intervals.event(3002)
            assertEquals(listOf("2026-12-10T00:00:00", "- 4mi easy"), listOf(event.start, event.description))
            assertEquals(if (kept == "DROPPED") listOf(null, null) else listOf(FOLDER_ID, 3002L), listOf(event.folderId, event.workoutId))
            assertEquals(eventCount, intervals.events.size)
            assertEquals(mapped, storedRecord().movedEvents)
        }

    private fun movedEvents() =
        store
            .load()
            .plans
            .getValue(FOLDER_ID.toString())
            .movedEvents

    private fun storedRecord() = store.load().plans.getValue(FOLDER_ID.toString())

    @Test
    fun `AC 109 and 113 a saved move stores its slot's latest date in its record, and nothing else changes`() =
        runTest {
            Intervals()
            val service = service()
            val other = record().copy(folderId = OTHER_FOLDER_ID, method = MethodId.SINGLES.name)
            store.update { it.copy(plans = it.plans + (OTHER_FOLDER_ID.toString() to other)) }
            store.updateAthlete(COACHED) { it.copy(volumeCeilingMeters = mi(40.0)) }
            val before = store.load()

            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            assertEquals(mapOf(3002L to "2026-12-10"), storedRecord().movedWorkouts)
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(11)), false, ""))

            val after = store.load()
            assertEquals(mapOf(3002L to "2026-12-11"), storedRecord().movedWorkouts)
            assertEquals(emptyList(), storedRecord().acceptedDeviations)
            assertEquals(before.copy(plans = before.plans - FOLDER_ID.toString()), after.copy(plans = after.plans - FOLDER_ID.toString()))
            assertEquals(record().copy(movedWorkouts = storedRecord().movedWorkouts), storedRecord())
        }

    @Test
    fun `AC 110 an accepted violation is stored for the moved slot on its new date, with its label and trimmed reason`() =
        runTest {
            Intervals()
            val service = service()
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-10", "2026-12-10", note = "Trip"))) }
            val preview = service.ready(3002, dec(10))
            assertEquals(listOf("Unavailable day"), preview.check.violations.map { it.label })

            assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "  Work trip, ran early  "))

            assertEquals(
                listOf(AcceptedDeviationRecord(3002, "2026-12-10", "Unavailable day", null, "Work trip, ran early")),
                storedRecord().acceptedDeviations,
            )
        }

    @Test
    fun `AC 103, 106, 107 and 118 a move's report holds the folder's checks, its id order leaving the move out, and the deviation`() =
        runTest {
            Intervals()
            val service = service()
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-17", "2026-12-17", note = "Trip"))) }
            // Tue 8 Dec's Easy 4 mi, workout 3001, onto Thu 17 Dec, after workout 3005 on Wed 16 Dec.
            val preview = service.ready(3001, dec(17))
            assertEquals(listOf("Unavailable day"), preview.check.violations.map { it.label })

            val result = assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "Work trip"))

            val checks = result.report.checks.associateBy { it.name }
            assertEquals(CheckStatus.PASS, checks.getValue(CheckNames.ID_ORDER).status)
            assertTrue("moved workouts 3001 left out" in checks.getValue(CheckNames.ID_ORDER).detail)
            assertEquals(CheckStatus.PASS, checks.getValue(CheckNames.DUPLICATE_EVENT).status)
            assertEquals(CheckStatus.PASS, checks.getValue(CheckNames.CALENDAR).status)
            val accepted = result.report.checks.single { it.name == CheckNames.ACCEPTED_DEVIATION }
            assertEquals(CheckStatus.INFO to "workout 3001 on 2026-12-17: Unavailable day — Work trip", accepted.status to accepted.detail)
        }

    @Test
    fun `AC 109 and 111 a swap records both slots, and each accepted deviation follows its session to the slot receiving it`() =
        runTest {
            Intervals()
            val service = service()
            // Each slot's session holds a deviation at its date, which goes with it to the other slot and lapses there.
            val held = AcceptedDeviationRecord(3001, "2026-12-08", "Limited day", null, "Earlier move")
            val other = AcceptedDeviationRecord(3002, "2026-12-09", "Back-to-back hard days", null, "Club night")
            store.update { p ->
                p.copy(plans = mapOf(FOLDER_ID.toString() to record().copy(acceptedDeviations = listOf(held, other))))
            }
            store.updateAthlete(COACHED) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2026-12-09", "2026-12-09"))) }
            // Tue 8 Dec's Easy 4 mi swaps into Wed 9 Dec's slot, an away day.
            val preview = service.ready(3001, dec(9))
            assertEquals(2, preview.check.changes.size)
            assertEquals(listOf("Earlier move", "Club night"), preview.lapsing.map { it.reason })

            assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "Away for the day"))

            val record = storedRecord()
            assertEquals(mapOf(3001L to "2026-12-08", 3002L to "2026-12-09"), record.movedWorkouts)
            assertEquals(
                listOf(
                    held.copy(workoutId = 3002),
                    other.copy(workoutId = 3001),
                    AcceptedDeviationRecord(3002, "2026-12-09", "Unavailable day", null, "Away for the day"),
                ),
                record.acceptedDeviations,
            )
            // Swapped back, each session's own deviation applies again in its own slot.
            store.updateAthlete(COACHED) { it.copy(awayPeriods = emptyList()) }
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3001, dec(9)), false, ""))
            assertEquals(
                listOf(held, other, AcceptedDeviationRecord(3001, "2026-12-09", "Unavailable day", null, "Away for the day")),
                storedRecord().acceptedDeviations,
            )
            assertEquals(listOf("Earlier move", "Club night"), service.ready(3001, dec(9)).lapsing.map { it.reason })
        }

    @Test
    fun `move C COR-2 an accepted rule-table violation stores the workouts its rule targets, which lapse it when they move`() =
        runTest {
            // AC 60's fixture: the week of Mon 7 Dec plans 28 mi under a 30 mi stored ceiling; Tue 15 Dec's 4 mi moves in.
            val intervals = Intervals().apply { steps = true }
            listOf("- 8mi easy", "- 7mi easy", "- 13mi long").forEachIndexed { i, d -> intervals.workouts[i].description = d }
            intervals.events.take(3).forEachIndexed { i, e -> e.description = intervals.workouts[i].description }
            val service = service(record().copy(peakCeiling = mi(30.0)))
            val preview = service.ready(3004, dec(10))
            val ceiling = preview.check.violations.single { it.label == ceilingRule }
            assertTrue(ceiling.targets.isNotEmpty(), "$ceiling")

            assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "Big week"))

            val stored = storedRecord().acceptedDeviations.single { it.label == ceilingRule }
            assertEquals(ceiling.targets.mapValues { it.value.toString() }, stored.targets)
            // Moving one of its targets lapses it, as moving its own session does.
            val target = ceiling.targets.keys.first { it != 3004L }
            val away = assertIs<MovePreviewResult.Ready>(service.preview(FOLDER_ID, target, dec(12))).preview
            assertEquals(listOf("Big week"), away.lapsing.map { it.reason })
        }

    @Test
    fun `move C COR-2 a swap takes a stored deviation's targets along with their sessions`() =
        runTest {
            Intervals()
            val service = service()
            // Accepted for Tue 8 Dec's run, its rule targeting Sun 13 Dec's long run.
            val held =
                AcceptedDeviationRecord(3001, "2026-12-08", ceilingRule, "2026-12-07", "Big week", mapOf(3003L to "2026-12-13"))
            store.update { p -> p.copy(plans = mapOf(FOLDER_ID.toString() to record().copy(acceptedDeviations = listOf(held)))) }
            // The long run swaps into Tue 15 Dec's slot.
            val preview = service.ready(3003, dec(15))
            assertEquals(listOf("Big week"), preview.lapsing.map { it.reason })

            assertIs<MoveSaveResult.Success>(service.save(preview, accepted = true, reason = "Swap"))

            assertEquals(held.copy(targets = mapOf(3004L to "2026-12-13")), storedRecord().acceptedDeviations.first())
        }

    @Test
    fun `AC 126 a moved session's deviation lapses, kept in the record and warned of, and applies again once it returns`() =
        runTest {
            Intervals()
            val service = service()
            val held = AcceptedDeviationRecord(3002, "2026-12-09", "Limited day", null, "Short lunch run")
            store.update { p -> p.copy(plans = mapOf(FOLDER_ID.toString() to record().copy(acceptedDeviations = listOf(held)))) }

            val away = service.ready(3002, dec(10))
            assertEquals(
                listOf("Accepted deviation \"Limited day — Short lunch run\" no longer applies on the new date"),
                away.lapsing.map(PlanDeviations::lapsedNote),
            )
            assertIs<MoveSaveResult.Success>(service.save(away, false, ""))

            assertEquals(listOf(held), storedRecord().acceptedDeviations)
            // Lapsed, it is not warned of again; back on its date, it applies again.
            assertEquals(emptyList(), service.ready(3002, dec(11)).lapsing)
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(9)), false, ""))
            assertEquals(listOf(held), storedRecord().acceptedDeviations)
            assertEquals(listOf("Short lunch run"), service.ready(3002, dec(10)).lapsing.map { it.reason })
        }

    @Test
    fun `AC 101 a dropped plan link is mapped even when another read-back check fails`() =
        runTest {
            val intervals = Intervals()
            intervals.link = Link.DROPPED
            intervals.afterEventPut = { it.name = "Easy 5 mi (renamed)" }
            val service = service()

            val failed = assertIs<MoveSaveResult.VerificationFailed>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals(
                listOf(CheckNames.MOVE_EVENT),
                failed.report.failing
                    .map { it.name }
                    .filter { it in MOVE_CHECKS },
            )
            assertEquals(
                CheckStatus.INFO,
                failed.report.checks
                    .single { it.name == CheckNames.EVENT_LINK }
                    .status,
            )
            assertEquals(mapOf(9002L to MovedEventRecord(3002L, COACHED)), movedEvents())
        }

    @Test
    fun `AC 101 and 102 a swap maps the event whose link dropped and leaves the one linked elsewhere alone`() =
        runTest {
            val intervals = Intervals()
            intervals.linkOf[9001] = Link.DROPPED
            intervals.linkOf[9002] = Link.ELSEWHERE
            val service = service()

            val failed = assertIs<MoveSaveResult.VerificationFailed>(service.save(service.ready(3001, dec(9)), false, ""))

            assertEquals(listOf(CheckNames.EVENT_LINK), failed.report.failing.map { it.name })
            assertEquals(mapOf(9001L to MovedEventRecord(3001L, COACHED)), movedEvents())
        }

    @Test
    fun `AC 101 a workout whose event lost its plan link is found by the plan record's map, so it moves and swaps again`() =
        runTest {
            val intervals = Intervals()
            intervals.link = Link.DROPPED
            val service = service()
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(10)), false, ""))
            assertEquals(null to null, intervals.event(3002).let { it.folderId to it.workoutId })

            assertEquals(MoveEntryStatus.Enabled, service.entryStatus(FOLDER_ID, 3002))
            assertIs<MoveSaveResult.Success>(service.save(service.ready(3002, dec(11)), false, ""))
            assertEquals("2026-12-11T00:00:00", intervals.event(3002).start)
            val swap = service.ready(3001, dec(11))
            assertEquals(2, swap.check.changes.size)
            assertIs<MoveSaveResult.Success>(service.save(swap, false, ""))

            assertEquals(listOf("Easy 5 mi", "Easy 4 mi"), listOf(intervals.event(3001).name, intervals.event(3002).name))
            assertEquals(
                listOf("PUT /athlete/$COACHED/events/9001", "PUT /athlete/$COACHED/events/9002"),
                writes().takeLast(2),
            )
            assertEquals(setOf(9001L, 9002L), movedEvents().keys)
        }

    @Test
    fun `a moved event is matched only by a mapping made on the selected athlete's own calendar`() =
        runTest {
            val intervals = Intervals()
            intervals.event(3002).apply {
                folderId = null
                workoutId = null
            }
            val elsewhere = record().copy(movedEvents = mapOf(9002L to MovedEventRecord(3002L, OWNER)))

            assertEquals(
                MoveSaveResult.NotWritable(MoveService.NO_EVENT),
                service(elsewhere).let { it.save(it.ready(3002, dec(10)), false, "") },
            )
            assertEquals(emptyList(), writes())
            val own = record().copy(movedEvents = mapOf(9002L to MovedEventRecord(3002L, COACHED)))
            assertIs<MoveSaveResult.Success>(service(own).let { it.save(it.ready(3002, dec(10)), false, "") })
            assertEquals("2026-12-10T00:00:00", intervals.event(3002).start)
        }

    @Test
    fun `AC 102 a moved event read back linked to another workout fails, maps nothing and sends nothing more`() =
        runTest {
            Intervals().link = Link.ELSEWHERE
            val service = service()

            val failed = assertIs<MoveSaveResult.VerificationFailed>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals(listOf(CheckNames.EVENT_LINK), failed.report.failing.map { it.name })
            assertEquals(2, server.writes().size)
            assertEquals(
                emptyMap(),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .movedEvents,
            )
            assertTrue(server.requests.takeLastWhile { it.method != "PUT" }.all { it.method == "GET" })
        }

    @Test
    fun `AC 105 a failed read-back is written but not verified, restores nothing and maps the moved event`() =
        runTest {
            Intervals().failReadBack = true
            val service = service()

            val failure = assertIs<MoveSaveResult.Failure>(service.save(service.ready(3002, dec(10)), false, ""))

            assertEquals("GET /athlete/$OWNER/workouts", failure.failedCall)
            assertTrue("written but not verified" in failure.message, failure.message)
            assertEquals(2, server.writes().size)
            assertEquals(
                mapOf(9002L to MovedEventRecord(3002L, COACHED)),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .movedEvents,
            )
        }

    @ParameterizedTest(name = "{0}")
    @CsvSource("RACE_A, true", "RACE_B, true", "RACE_C, true", "NOTE, false", "WORKOUT, false")
    fun `AC 36 a destination on a RACE_A, RACE_B or RACE_C event is a hard block, and on another event is not`(
        category: String,
        blocked: Boolean,
    ) = runTest {
        val intervals = Intervals()
        intervals.events += Event(7001, category, "2026-12-10T00:00:00", null, "Parkrun", null, null, null)
        val service = service()

        val preview = service.ready(3002, dec(10))

        assertEquals(if (blocked) listOf("Race day (Parkrun)") else emptyList(), preview.check.hardBlocks)
        if (blocked) assertEquals(MoveSaveResult.NotWritable("Race day (Parkrun)"), service.save(preview, true, "reason"))
        assertEquals(emptyList(), writes())
    }

    @Test
    fun `AC 142 and 143 a note and another plan's workout on the destination make no swap and get no request`() =
        runTest {
            val intervals = Intervals()
            intervals.events += Event(7001, "NOTE", "2026-12-10T00:00:00", null, "Dentist", null, null, null)
            intervals.events += Event(7002, "WORKOUT", "2026-12-10T00:00:00", null, "Club run", null, 999, 99901)
            val service = service()
            val preview = service.ready(3002, dec(10))

            assertEquals(1, preview.check.changes.size)
            assertIs<MoveSaveResult.Success>(service.save(preview, false, ""))
            assertEquals(listOf("PUT /athlete/$OWNER/workouts/3002", "PUT /athlete/$COACHED/events/9002"), writes())
        }

    @Test
    fun `AC 139 no move or swap body carries an availability field`() =
        runTest {
            Intervals()
            val service = service()
            service.save(service.ready(3002, dec(10)), false, "")
            service.save(service.ready(3001, dec(10)), false, "")

            val keys = server.writes().flatMap { it.json().keys }.toSet()
            assertTrue(
                keys.isNotEmpty() && keys.none { it in setOf("training_availability", "max_training_time", "can_train_sports") },
                "$keys",
            )
        }

    private companion object {
        const val METERS_PER_MILE = 1609.344

        /** The read-back's own checks, apart from the folder's (move SPEC AC 98–104). */
        val MOVE_CHECKS = setOf(CheckNames.MOVE_WORKOUT, CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK, CheckNames.DUPLICATE_EVENT)

        fun mi(miles: Double) = miles * METERS_PER_MILE

        /** A workout's steps as intervals.icu parses them from the fixtures' `- 5mi easy` descriptions. */
        fun docOf(description: String?): String? {
            val (amount, unit, label) = Regex("""- (\d+(?:\.\d+)?)(mi|km) (\w+)""").find(description.orEmpty())?.destructured ?: return null
            val metres = amount.toDouble() * if (unit == "km") 1000.0 else METERS_PER_MILE
            return """{"steps":[{"text":"$label","distance":$metres}]}"""
        }

        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val FOLDER_ID = 300L
        const val EVENT_OFFSET = 6000L
        const val OTHER_WORKOUT_ID = 4999L
        const val OTHER_FOLDER_ID = 301L
    }
}
