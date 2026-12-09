package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDate
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deleting a planned workout (availability SPEC AC 82–110, 130; SPEC-1, 4, 5) against a stateful synthetic intervals.icu:
 * the owner's folder from Mon 7 Dec 2026 applied to the coached athlete, whose today is Tue 8 Dec 2026, every request
 * asserted on the request log.
 */
class WorkoutDeleteServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val start = LocalDate.of(2026, 12, 7)

    // The app clock reads [now] whenever it is read, so a test may move it on past midnight.
    private var now: Instant = start.plusDays(1).atTime(8, 0).toInstant(ZoneOffset.UTC)

    private fun clockIn(zone: ZoneId): Clock =
        object : Clock() {
            override fun getZone(): ZoneId = zone

            override fun withZone(zone: ZoneId): Clock = clockIn(zone)

            override fun instant(): Instant = now
        }

    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    // What the app logged.
    private val logged = mutableListOf<String>()

    private class Workout(
        val id: Long,
        val day: Int,
        val name: String,
        val miles: Double,
        val label: String,
    )

    private class Event(
        val id: Long,
        var category: String,
        val start: String,
        var name: String,
        var folderId: Long?,
        var workoutId: Long?,
        val end: String? = null,
        val availability: String? = null,
        val externalId: String? = null,
    )

    /** How a removal answers: OK, refused with a 400 having done nothing, or refused with a 400 having landed. */
    private enum class Removal { OK, REFUSED, LANDED }

    /**
     * The owner's folder [FOLDER_ID] applied to the coached athlete: AC 58's Daniels base weeks from Mon 7 Dec 2026
     * ([3, 10], [8, 6, 6, 10], [3, 10], [8, 6, 6, 10], [8, 10] mi: Tue, Wed and Fri easy runs, a Sunday long run), each
     * with its linked WORKOUT event.
     */
    private inner class Intervals {
        var appliedId: Long? = FOLDER_ID
        var ownerApplied: Long? = null
        var timezone: String? = "UTC"
        var runToday = false
        var failEventReads = false
        var history = emptyList<String>()

        // The reads that answer a 400 ("training-plan", "folders", "workouts", "events", "activities"), each by its last path segment.
        val failing = mutableSetOf<String>()

        // Runs as an event removal arrives, before it is answered, so a test can look at the store or cut the reads then.
        var beforeEventRemoval: () -> Unit = {}
        val eventRemovals = ArrayDeque<Removal>()
        val workoutRemovals = ArrayDeque<Removal>()

        val workouts =
            listOf(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))
                .flatMapIndexed { w, runs ->
                    val easyDays = listOf(1, 2, 4)
                    runs.dropLast(1).mapIndexed { i, mi -> w * 7 + easyDays[i] to mi } + (w * 7 + 6 to runs.last())
                }.mapIndexed { i, (day, mi) ->
                    val long = day % 7 == 6
                    Workout(3001L + i, day, if (long) "Long Run $mi mi" else "Easy $mi mi", mi, if (long) "long" else "easy")
                }.toMutableList()
        val events =
            workouts
                .map { Event(it.id + EVENT_OFFSET, "WORKOUT", "${start.plusDays(it.day.toLong())}T00:00:00", it.name, FOLDER_ID, it.id) }
                .toMutableList()

        init {
            server.on(HttpMethod.Get, "/athlete/$COACHED/training-plan") {
                if ("training-plan" in failing) return@on respondJson("{}", HttpStatusCode.BadRequest)
                respondJson("""{"training_plan_id":$appliedId,"training_plan_start_date":"$start","timezone":${JsonPrimitive(timezone)}}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") { respondJson("""{"training_plan_id":$ownerApplied}""") }
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                if ("folders" in failing) return@on respondJson("{}", HttpStatusCode.BadRequest)
                respondJson("""[{"id":$FOLDER_ID,"name":"Winter base","start_date_local":"${start}T00:00:00"}]""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") {
                if ("workouts" in failing) return@on respondJson("{}", HttpStatusCode.BadRequest)
                respondJson(
                    workouts.joinToString(",", "[", "]") {
                        """{"id":${it.id},"folder_id":$FOLDER_ID,"day":${it.day},"name":"${it.name}","description":"- ${it.miles}mi """ +
                            """${it.label}","workout_doc":{"steps":[{"text":"${it.label}","distance":${it.miles * METERS_PER_MILE}}]}}"""
                    },
                )
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/events") { request ->
                if (failEventReads || "events" in failing) return@on respondJson("{}", HttpStatusCode.BadRequest)
                val oldest = request.url.parameters["oldest"].orEmpty()
                val newest = request.url.parameters["newest"] ?: "9999"
                val categories =
                    request.url.parameters["category"]
                        ?.split(",")
                        ?.toSet()
                val listed =
                    events.filter { event ->
                        event.start.substringBefore('T') in oldest..newest &&
                            (categories == null || event.category in categories)
                    }
                respondJson(
                    listed.joinToString(",", "[", "]", transform = ::eventJson),
                )
            }

            server.on(HttpMethod.Get, "/athlete/$COACHED/activities") {
                if ("activities" in failing) return@on respondJson("{}", HttpStatusCode.BadRequest)
                val today = LocalDate.ofInstant(now, ZoneOffset.UTC)
                val todays = if (runToday) listOf("""{"id":"r1","start_date_local":"${today}T06:30:00","type":"Run"}""") else emptyList()
                respondJson((history + todays).joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Delete, "/athlete/$COACHED/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                beforeEventRemoval()
                removal(eventRemovals) { events.removeIf { it.id == id } }
            }
            server.on(HttpMethod.Delete, "/athlete/$OWNER/workouts/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                removal(workoutRemovals) { workouts.removeIf { it.id == id } }
            }
        }

        private fun eventJson(event: Event) =
            """{"id":${event.id},"category":${JsonPrimitive(event.category)},"start_date_local":${JsonPrimitive(event.start)},""" +
                """"end_date_local":${JsonPrimitive(event.end)},"name":${JsonPrimitive(event.name)},""" +
                """"training_availability":${JsonPrimitive(event.availability)},"external_id":${JsonPrimitive(event.externalId)},""" +
                """"plan_folder_id":${event.folderId},"plan_workout_id":${event.workoutId}}"""

        private fun io.ktor.client.engine.mock.MockRequestHandleScope.removal(
            queue: ArrayDeque<Removal>,
            apply: () -> Unit,
        ) = when (queue.removeFirstOrNull() ?: Removal.OK) {
            Removal.OK -> {
                apply()
                respondJson("{}")
            }
            Removal.REFUSED -> respondJson("{}", HttpStatusCode.BadRequest)
            Removal.LANDED -> {
                apply()
                respondJson("{}", HttpStatusCode.BadRequest)
            }
        }

        fun event(workoutId: Long) = events.single { it.id == workoutId + EVENT_OFFSET }
    }

    private fun record(athleteId: String = COACHED) =
        PlanRecord(FOLDER_ID, OWNER, athleteId, MethodId.DANIELS.name, requestedStartDate = start.toString(), planType = "BASE")

    private lateinit var session: AthleteSession

    private fun service(record: PlanRecord? = record()): WorkoutDeleteService {
        store.update {
            it.copy(
                plans = listOfNotNull(record).associateBy { r -> r.folderId.toString() },
                athleteNames = mapOf(OWNER to "Ada Owner", COACHED to "Bea Coached"),
            )
        }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clockIn(ZoneOffset.UTC), {}, { logged += it })
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return WorkoutDeleteService(session)
    }

    private suspend fun WorkoutDeleteService.ready(workoutId: Long): DeletePreview =
        assertIs<DeletePreviewResult.Ready>(check(FOLDER_ID, workoutId)).preview

    private fun writes() = server.writes().map { "${it.method} ${it.path}" }

    private fun stored(): PlanRecord = store.load().plans.getValue(FOLDER_ID.toString())

    private fun dec(day: Int) = LocalDate.of(2026, 12, day)

    // Fri 1 Jan 2027's 6 mi run: AC 58's, whose week is then left with too short a share for its long run.
    private val friday = 3011L

    @Test
    fun `AC 87, 93, 94, 100 and 104 to 106 the check reads only, then the event then the folder workout go, read back gone`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(friday)
            assertTrue(
                server.writes().isEmpty(),
                "${server.writes()}",
            )
            assertEquals(LocalDate.of(2027, 1, 1), preview.date.toJavaLocalDate())
            assertEquals(friday + EVENT_OFFSET, preview.eventId)

            val result = assertIs<DeleteResult.Success>(service.confirm(preview))

            assertEquals(
                listOf("DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}", "DELETE /athlete/$OWNER/workouts/$friday"),
                writes(),
            )
            assertTrue(server.writes().all { it.query.isEmpty() && it.body.isEmpty() }, "${server.writes()}")
            assertEquals(
                listOf(CheckNames.EVENT_REMOVED to CheckStatus.PASS, CheckNames.WORKOUT_REMOVED to CheckStatus.PASS),
                result.report.checks.map { it.name to it.status },
            )
            assertTrue(intervals.workouts.none { it.id == friday } && intervals.events.none { it.workoutId == friday })
            assertEquals(
                mapOf(friday to DeletedWorkoutRecord("2027-01-01", COACHED, friday + EVENT_OFFSET, DeletionState.COMPLETE)),
                stored().deletedWorkouts,
            )
        }

    @Test
    fun `AC 108 to 110 recording drops the workout's moves and deviations and accepts each listed finding as Deleted workout`() =
        runTest {
            Intervals()
            val involving =
                AcceptedDeviationRecord(
                    friday - 1,
                    "2026-12-30",
                    "Limited day",
                    reason = "Short",
                    targets =
                        mapOf(
                            friday to "2027-01-01",
                        ),
                )
            val other = AcceptedDeviationRecord(3002, "2026-12-09", "Limited day", reason = "Kept")
            val service =
                service(
                    record().copy(
                        movedWorkouts = mapOf(friday to "2027-01-01", 3002L to "2026-12-09"),
                        movedEvents = mapOf(friday + EVENT_OFFSET to MovedEventRecord(friday, COACHED)),
                        acceptedDeviations = listOf(involving, other),
                    ),
                )
            val preview = service.ready(friday)
            val share = preview.check.violations.single { it.label == "Long run within its share of each week" }

            assertIs<DeleteResult.Success>(service.confirm(preview))

            val record = stored()
            assertEquals(mapOf(3002L to "2026-12-09"), record.movedWorkouts)
            assertEquals(emptyMap(), record.movedEvents)
            val slot = share.workoutIds.single()
            assertEquals(
                listOf(other) +
                    AcceptedDeviationRecord(
                        slot,
                        share.targets.getValue(slot).toString(),
                        share.label,
                        share.weekMonday.toString(),
                        PlanDeviations.DELETION_REASON,
                        share.targets.mapValues { it.value.toString() },
                    ),
                record.acceptedDeviations.filter { it.label == share.label || it == other },
            )
            assertTrue(record.acceptedDeviations.none { it.workoutId == friday || friday in it.targets })
        }

    @Test
    fun `AC 95 and SPEC-4 an event changed since the check sends nothing and the check shows again`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(friday)
            intervals.event(friday).name = "Easy 6 mi (edited)"

            val result = assertIs<DeleteResult.Stale>(service.confirm(preview))

            assertEquals(preview.workoutId, result.refreshedPreview.workoutId)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(emptyMap(), stored().deletedWorkouts)
        }

    @Test
    fun `AC 96 and 130 with no WORKOUT event of this folder on the date nothing is sent`() =
        runTest {
            for (change in listOf("gone", "a note", "another folder")) {
                val intervals = Intervals()
                val service = service()
                val preview = service.ready(friday)
                when (change) {
                    "gone" -> intervals.events.remove(intervals.event(friday))
                    "a note" -> intervals.event(friday).category = "NOTE"
                    else -> intervals.event(friday).folderId = OTHER_FOLDER_ID
                }

                assertEquals(DeleteResult.NotWritable(WorkoutDeleteService.NO_EVENT), service.confirm(preview), change)
                assertTrue(server.writes().isEmpty(), "$change: ${server.writes()}")
            }
        }

    @Test
    fun `AC 97 a workout whose date passed at athlete-local midnight before the confirmation is not deleted`() =
        runTest {
            Intervals()
            val service = service()
            // Tue 8 Dec's own workout, checked at 23:30 and confirmed after midnight.
            now = dec(8).atTime(23, 30).toInstant(ZoneOffset.UTC)
            val preview = service.ready(3001)
            assertEquals(emptyList(), preview.check.hardBlocks)
            now = dec(9).atTime(0, 5).toInstant(ZoneOffset.UTC)

            assertEquals(DeleteResult.NotWritable(MoveCheck.PAST), service.confirm(preview))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 98 another athlete selected since the check, even the same one again, sends nothing`() =
        runTest {
            Intervals()
            val service = service()
            val preview = service.ready(friday)
            session.select(OWNER)
            assertEquals(DeleteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE), service.confirm(preview, COACHED))
            session.select(COACHED)
            assertEquals(DeleteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE), service.confirm(preview))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 99 while another write for the athlete is in flight nothing is sent`() =
        runTest {
            Intervals()
            val service = service()
            val preview = service.ready(friday)

            val result = session.writes.runOrBusy(COACHED, null) { service.confirm(preview) }

            assertEquals(DeleteResult.Busy, result)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 101 an event removal that failed, the event still there, removes nothing else and records nothing`() =
        runTest {
            val intervals = Intervals()
            intervals.eventRemovals += Removal.REFUSED
            val service = service()

            val result = assertIs<DeleteResult.Failure>(service.confirm(service.ready(friday)))

            assertTrue(result.message.startsWith(WorkoutDeleteService.COULD_NOT_REMOVE), result.message)
            assertEquals(listOf("DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}"), writes())
            assertEquals(emptyMap(), stored().deletedWorkouts)
        }

    @Test
    fun `AC 102 an event removal that failed but landed goes on to the folder workout`() =
        runTest {
            val intervals = Intervals()
            intervals.eventRemovals += Removal.LANDED
            val service = service()

            assertIs<DeleteResult.Success>(service.confirm(service.ready(friday)))

            assertEquals(
                listOf("DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}", "DELETE /athlete/$OWNER/workouts/$friday"),
                writes(),
            )
        }

    @Test
    fun `AC 103 and SPEC-5 a folder removal that failed records the deletion, leaves it unfinished, and a retry finishes it`() =
        runTest {
            val intervals = Intervals()
            intervals.workoutRemovals += Removal.REFUSED
            val service = service()

            val result = assertIs<DeleteResult.FolderFailed>(service.confirm(service.ready(friday)))

            assertTrue(result.message.startsWith(WorkoutDeleteService.NOT_FROM_FOLDER), result.message)
            assertEquals(DeletionState.EVENT_REMOVED, stored().deletedWorkouts.getValue(friday).state)
            assertTrue(intervals.workouts.any { it.id == friday })

            assertIs<DeleteResult.Success>(service.retry(FOLDER_ID, friday))

            assertEquals(DeletionState.COMPLETE, stored().deletedWorkouts.getValue(friday).state)
            assertEquals(listOf("DELETE /athlete/$OWNER/workouts/$friday"), writes().takeLast(1))
            assertEquals(3, writes().size)
        }

    @Test
    fun `SPEC-1 a read failing under the lock before anything is removed sends nothing and stores nothing`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val preview = service.ready(friday)
            intervals.failEventReads = true

            val result = assertIs<DeleteResult.Failure>(service.confirm(preview))

            assertTrue(result.message.endsWith(WorkoutDeleteService.NOTHING_REMOVED), result.message)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(emptyMap(), stored().deletedWorkouts)
        }

    @Test
    fun `SPEC-5 the next load settles each unfinished deletion from reads alone`() =
        runTest {
            val intervals = Intervals()
            val entry = { id: Long, state: String ->
                val date =
                    start.plusDays(
                        intervals.workouts
                            .single { it.id == id }
                            .day
                            .toLong(),
                    )
                id to DeletedWorkoutRecord("$date", COACHED, id + EVENT_OFFSET, state)
            }
            val deletions =
                mapOf(entry(3002, DeletionState.PENDING), entry(3003, DeletionState.PENDING), entry(3005, DeletionState.EVENT_REMOVED))
            // 3002's removal never went out; 3003's event went, and its folder workout too; 3005's folder workout stayed.
            intervals.events.remove(intervals.event(3003))
            intervals.workouts.removeIf { it.id == 3003L }
            intervals.events.remove(intervals.event(3005))
            val service = service(record().copy(deletedWorkouts = deletions))

            service.reconcile()

            val settled = stored().deletedWorkouts
            assertNull(settled[3002])
            assertEquals(DeletionState.COMPLETE, settled.getValue(3003).state)
            assertEquals(DeletionState.EVENT_REMOVED, settled.getValue(3005).state)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 80 to 85 the entry is disabled with why for the race, today's after today's run, no record, a shared plan or no time zone`() =
        runTest {
            val intervals = Intervals()
            assertEquals(MoveEntryStatus.Enabled, service().entryStatus(FOLDER_ID, friday))
            // An external plan with a record is deletable as a generated one is (AC 85).
            assertEquals(MoveEntryStatus.Enabled, service(record().copy(origin = PlanOrigin.EXTERNAL)).entryStatus(FOLDER_ID, friday))
            assertEquals(
                MoveEntryStatus.Disabled(WorkoutDeleteService.NO_RECORD),
                service(null).entryStatus(FOLDER_ID, friday),
            )
            intervals.runToday = true
            assertEquals(MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY), service().entryStatus(FOLDER_ID, 3001))
            assertEquals(MoveEntryStatus.Enabled, service().entryStatus(FOLDER_ID, friday))
            intervals.ownerApplied = FOLDER_ID
            assertEquals(
                MoveEntryStatus.Disabled("This plan is also applied to Ada Owner; deleting would leave their calendar out of step."),
                service().entryStatus(FOLDER_ID, friday),
            )
            intervals.ownerApplied = null
            intervals.timezone = null
            assertEquals(MoveEntryStatus.Disabled(WorkoutDeleteService.NO_TIME_ZONE), service().entryStatus(FOLDER_ID, friday))
            intervals.timezone = "UTC"
            intervals.appliedId = OTHER_FOLDER_ID
            assertEquals(MoveEntryStatus.Disabled(WorkoutDeleteService.NOT_APPLIED), service().entryStatus(FOLDER_ID, friday))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `an external delete uses an old injury report to exclude covered zero weeks from its history basis`() =
        runTest {
            val intervals = Intervals()
            intervals.history =
                listOf(
                    """{"id":"history-run","start_date_local":"${start.minusDays(20)}T07:00:00",""" +
                        """"type":"Run","distance":${10 * METERS_PER_MILE},"moving_time":5400}""",
                )
            val external = record().copy(origin = PlanOrigin.EXTERNAL, requestedStartDate = null)
            intervals.events +=
                Event(
                    8000,
                    "INJURED",
                    "${start.minusDays(400)}T00:00:00",
                    "Old injury",
                    null,
                    null,
                    "${start.plusDays(1)}T00:00:00",
                    "NORMAL",
                    "runningcoach:injury:v1:active:old-report",
                )

            service(external).ready(friday)
            val activity =
                RunActivity(
                    "history-run",
                    LocalDateTime(2026, 12, 18, 7, 0),
                    "Run",
                    10 * METERS_PER_MILE,
                    5400,
                    5400,
                    false,
                    null,
                )
            val noReportBasis =
                historyBasis(
                    listOf(activity),
                    kotlinx.datetime.LocalDate(2027, 1, 1),
                    VolumeUnit.DISTANCE_M,
                    AthleteSettings(),
                    emptyList(),
                    emptyList(),
                )
            val reportBasis =
                historyBasis(
                    listOf(activity),
                    kotlinx.datetime.LocalDate(2027, 1, 1),
                    VolumeUnit.DISTANCE_M,
                    AthleteSettings(),
                    emptyList(),
                    listOf(
                        InjuryReport(
                            kotlinx.datetime.LocalDate.parse(start.minusDays(400).toString()),
                            "Old injury",
                            null,
                            fromCalendar = true,
                        ),
                    ),
                )
            assertTrue(checkNotNull(reportBasis.currentVolume) > checkNotNull(noReportBasis.currentVolume))
            assertFalse(noReportBasis.recentInjury)
            assertTrue(reportBasis.recentInjury)

            val reads = server.requests.filter { it.path == "/athlete/$COACHED/events" }
            val ordinary = reads.last { it.query["category"] == null }
            assertEquals(start.plusDays(1).minusDays(28 + 365).toString(), ordinary.query["oldest"])
            val reports = reads.last { it.query["category"] == "INJURED,SICK" }
            assertEquals(start.plusDays(1).minusDays(3650).toString(), reports.query["oldest"])
            assertEquals(start.plusDays(1).toString(), reports.query["newest"])
        }

    /** Workout [id]'s deletion as stored in [state], of the event its fixture gave it, on its date. */
    private fun Intervals.deletion(
        id: Long,
        state: String,
        accepted: List<AcceptedDeviationRecord> = emptyList(),
    ) = id to
        DeletedWorkoutRecord(
            "${start.plusDays(workouts.single { it.id == id }.day.toLong())}",
            COACHED,
            id + EVENT_OFFSET,
            state,
            accepted,
        )

    @Test
    fun `SEC-1 a retry sends nothing while the workout's event is still there, moved, mapped or under its stored id`() =
        runTest {
            val intervals = Intervals()
            val event = intervals.event(friday)
            intervals.events.remove(event)
            val service =
                service(
                    record().copy(
                        deletedWorkouts = mapOf(intervals.deletion(friday, DeletionState.EVENT_REMOVED)),
                        movedEvents = mapOf(UNLINKED_EVENT to MovedEventRecord(friday, COACHED)),
                    ),
                )
            val stillThere =
                mapOf(
                    "linked, moved to Tue 5 Jan" to Event(event.id, "WORKOUT", "2027-01-05T00:00:00", event.name, FOLDER_ID, friday),
                    "unlinked, mapped by the record" to Event(UNLINKED_EVENT, "WORKOUT", "2027-01-05T00:00:00", event.name, null, null),
                    "unlinked, the deleted event's id" to Event(event.id, "WORKOUT", event.start, event.name, null, null),
                )
            for ((case, there) in stillThere) {
                intervals.events += there
                assertEquals(DeleteResult.NotWritable(WorkoutDeleteService.EVENT_STILL_THERE), service.retry(FOLDER_ID, friday), case)
                intervals.events.remove(there)
            }
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(DeletionState.EVENT_REMOVED, stored().deletedWorkouts.getValue(friday).state)

            // With no such event the folder workout goes.
            assertIs<DeleteResult.Success>(service.retry(FOLDER_ID, friday))
            assertEquals(listOf("DELETE /athlete/$OWNER/workouts/$friday"), writes())
        }

    @Test
    fun `SEC-1 a retry rechecks the race, a past date and today's run, and sends nothing when a read under the lock fails`() =
        runTest {
            val intervals = Intervals()
            listOf(3001L, friday).forEach { intervals.events.remove(intervals.event(it)) }
            val deletions =
                mapOf(intervals.deletion(3001, DeletionState.EVENT_REMOVED), intervals.deletion(friday, DeletionState.EVENT_REMOVED))
            val race = service(record().copy(planType = "RACE", raceDate = "2027-01-01", deletedWorkouts = deletions))
            assertEquals(DeleteResult.NotWritable("The race is fixed."), race.retry(FOLDER_ID, friday))

            val service = service(record().copy(deletedWorkouts = deletions))
            intervals.runToday = true
            assertEquals(DeleteResult.NotWritable("You've already run today; today's workout stays."), service.retry(FOLDER_ID, 3001))
            intervals.runToday = false
            for (read in listOf("training-plan", "folders", "workouts", "events", "activities")) {
                intervals.failing += read
                val result = assertIs<DeleteResult.Failure>(service.retry(FOLDER_ID, 3001), read)
                assertTrue(result.message.endsWith(WorkoutDeleteService.NOTHING_REMOVED), "$read: ${result.message}")
                intervals.failing -= read
            }
            now = dec(9).atTime(8, 0).toInstant(ZoneOffset.UTC)
            assertEquals(
                DeleteResult.NotWritable("This workout's date has passed; remove it in intervals.icu."),
                service.retry(FOLDER_ID, 3001),
            )

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(deletions, stored().deletedWorkouts)
        }

    @Test
    fun `SEC-1 a pending deletion whose event was moved to another date is dropped, not settled as removed`() =
        runTest {
            val intervals = Intervals()
            val event = intervals.event(friday)
            intervals.events.remove(event)
            intervals.events += Event(event.id, "WORKOUT", "2027-01-05T00:00:00", event.name, FOLDER_ID, friday)
            val service = service(record().copy(deletedWorkouts = mapOf(intervals.deletion(friday, DeletionState.PENDING))))

            assertTrue(service.reconcile())

            assertEquals(emptyMap(), stored().deletedWorkouts)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `COR-3 settling a pending deletion whose event is gone records it as a confirmed deletion is, and logs it`() =
        runTest {
            val intervals = Intervals()
            intervals.events.remove(intervals.event(friday))
            val accepted =
                AcceptedDeviationRecord(
                    3012,
                    "2027-01-03",
                    "Long run within its share of each week",
                    "2026-12-28",
                    PlanDeviations.DELETION_REASON,
                )
            val involving =
                AcceptedDeviationRecord(
                    friday - 1,
                    "2026-12-30",
                    "Limited day",
                    reason = "Short",
                    targets =
                        mapOf(
                            friday to "2027-01-01",
                        ),
                )
            val other = AcceptedDeviationRecord(3002, "2026-12-09", "Limited day", reason = "Kept")
            val service =
                service(
                    record().copy(
                        movedWorkouts = mapOf(friday to "2027-01-01", 3002L to "2026-12-09"),
                        movedEvents = mapOf(friday + EVENT_OFFSET to MovedEventRecord(friday, COACHED)),
                        acceptedDeviations = listOf(involving, other),
                        deletedWorkouts = mapOf(intervals.deletion(friday, DeletionState.PENDING, listOf(accepted))),
                    ),
                )

            assertTrue(service.reconcile())

            val record = stored()
            assertEquals(mapOf(intervals.deletion(friday, DeletionState.EVENT_REMOVED)), record.deletedWorkouts)
            assertEquals(mapOf(3002L to "2026-12-09"), record.movedWorkouts)
            assertEquals(emptyMap(), record.movedEvents)
            assertEquals(listOf(other, accepted), record.acceptedDeviations)
            assertTrue(logged.any { "$friday" in it && "settled" in it }, "$logged")
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `COR-1 an event removal no read can tell the outcome of keeps the workout in the plan, and a read once back settles it`() =
        runTest {
            val intervals = Intervals()
            intervals.eventRemovals += Removal.REFUSED
            // The network goes as the removal is sent: it fails, and so does the read that would tell whether it landed.
            intervals.beforeEventRemoval = { intervals.failEventReads = true }
            val service = service()

            val result = assertIs<DeleteResult.Failure>(service.confirm(service.ready(friday)))

            assertTrue(result.message.startsWith(WorkoutDeleteService.NOT_KNOWN), result.message)
            assertEquals(DeletionState.PENDING, stored().deletedWorkouts.getValue(friday).state)
            // Every reader still has it, as the calendar still shows it, and it may be deleted again.
            assertTrue(assertNotNull(session.readPlan(FOLDER_ID, COACHED)).plan.workouts.any { it.workout.id == friday })
            assertEquals(MoveEntryStatus.Enabled, service.entryStatus(FOLDER_ID, friday))
            // Still offline, nothing settles.
            assertFalse(service.reconcile())
            assertEquals(DeletionState.PENDING, stored().deletedWorkouts.getValue(friday).state)

            intervals.failEventReads = false
            assertTrue(service.reconcile())

            assertEquals(emptyMap(), stored().deletedWorkouts)
            assertEquals(listOf("DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}"), writes())
        }

    @Test
    fun `RR-1 an event moved to another date while its removal failed is not taken for gone, and its folder workout stays`() =
        runTest {
            val intervals = Intervals()
            intervals.eventRemovals += Removal.REFUSED
            // Moved in intervals.icu, three years on, as the removal goes out.
            intervals.beforeEventRemoval = {
                val event = intervals.event(friday)
                intervals.events.remove(event)
                intervals.events += Event(event.id, "WORKOUT", "2030-01-04T00:00:00", event.name, FOLDER_ID, friday)
            }
            val service = service()

            val result = assertIs<DeleteResult.Failure>(service.confirm(service.ready(friday)))

            assertTrue(result.message.startsWith(WorkoutDeleteService.COULD_NOT_REMOVE), result.message)
            assertEquals(listOf("DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}"), writes())
            assertTrue(intervals.workouts.any { it.id == friday })
            assertEquals(emptyMap(), stored().deletedWorkouts)
        }

    @Test
    fun `RR-1 the folder workout stays while another event of the workout is anywhere, or while no read can tell`() =
        runTest {
            val intervals = Intervals()
            // Another event linked to the workout, far from its date.
            intervals.events += Event(9999, "WORKOUT", "2029-06-01T00:00:00", "Easy 6.0 mi", FOLDER_ID, friday)
            val service = service()

            val linked = assertIs<DeleteResult.FolderFailed>(service.confirm(service.ready(friday)))

            assertEquals(WorkoutDeleteService.EVENT_STILL_THERE, linked.message)
            assertEquals(DeletionState.EVENT_REMOVED, stored().deletedWorkouts.getValue(friday).state)
            // A retry, and a settling, finish nothing while it is there.
            assertEquals(DeleteResult.NotWritable(WorkoutDeleteService.EVENT_STILL_THERE), service.retry(FOLDER_ID, friday))
            assertFalse(service.reconcile())

            // The removal answered, but no read tells whether any event of the workout is left: it stays pending.
            val other = 3012L
            intervals.beforeEventRemoval = { intervals.failEventReads = true }
            val unread = assertIs<DeleteResult.Failure>(service.confirm(service.ready(other)))
            assertTrue(unread.message.startsWith(WorkoutDeleteService.NOT_KNOWN), unread.message)
            assertEquals(DeletionState.PENDING, stored().deletedWorkouts.getValue(other).state)

            assertEquals(
                listOf(
                    "DELETE /athlete/$COACHED/events/${friday + EVENT_OFFSET}",
                    "DELETE /athlete/$COACHED/events/${other + EVENT_OFFSET}",
                ),
                writes(),
            )
            assertTrue(intervals.workouts.any { it.id == friday } && intervals.workouts.any { it.id == other })
        }

    @Test
    fun `RR-1 a pending deletion whose event moved years ahead is dropped, and a removed one is not completed while it is there`() =
        runTest {
            val intervals = Intervals()
            val event = intervals.event(friday)
            intervals.events.remove(event)
            intervals.events += Event(event.id, "WORKOUT", "2029-12-28T00:00:00", event.name, FOLDER_ID, friday)
            val deletions = mapOf(intervals.deletion(friday, DeletionState.PENDING), intervals.deletion(3001, DeletionState.EVENT_REMOVED))
            intervals.workouts.removeIf { it.id == 3001L }
            val service = service(record().copy(deletedWorkouts = deletions))

            assertTrue(service.reconcile())

            // Friday's event is there, moved: nothing was removed. 3001's event is still there too, so its deletion is not
            // complete, though its folder workout is gone.
            assertEquals(mapOf(3001L to DeletionState.EVENT_REMOVED), stored().deletedWorkouts.mapValues { it.value.state })
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `SPEC-1 any read under the lock failing before the event removal sends nothing and stores nothing`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            // Today's workout, so today's runs are read too.
            for (read in listOf("training-plan", "folders", "workouts", "events", "activities")) {
                val preview = service.ready(3001)
                intervals.failing += read
                val result = assertIs<DeleteResult.Failure>(service.confirm(preview), read)
                intervals.failing -= read
                assertTrue(result.message.endsWith(WorkoutDeleteService.NOTHING_REMOVED), "$read: ${result.message}")
                assertTrue(server.writes().isEmpty(), "$read: ${server.writes()}")
                assertEquals(emptyMap(), stored().deletedWorkouts, read)
            }
            // The plan record unreadable.
            val preview = service.ready(3001)
            dir.resolve("preferences.json").writeText("{ not json")
            assertIs<DeleteResult.Failure>(service.confirm(preview))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `SPEC-5 the pending deletion, with the findings it accepts, is stored before the event removal goes out`() =
        runTest {
            val intervals = Intervals()
            var atRemoval: DeletedWorkoutRecord? = null
            intervals.beforeEventRemoval = {
                atRemoval =
                    store
                        .load()
                        .plans
                        .getValue("$FOLDER_ID")
                        .deletedWorkouts[friday]
            }
            val service = service()
            val preview = service.ready(friday)

            assertIs<DeleteResult.Success>(service.confirm(preview))

            val pending = assertNotNull(atRemoval)
            assertEquals(DeletionState.PENDING, pending.state)
            assertEquals(friday + EVENT_OFFSET, pending.eventId)
            assertEquals(preview.check.violations.sumOf { it.workoutIds.size }, pending.accepted.size)
            assertTrue(pending.accepted.isNotEmpty() && pending.accepted.all { it.reason == PlanDeviations.DELETION_REASON }, "$pending")
            // Once complete it holds them no more; the plan's own deviations do.
            assertEquals(emptyList(), stored().deletedWorkouts.getValue(friday).accepted)
            assertTrue(stored().acceptedDeviations.containsAll(pending.accepted))
        }

    @Test
    fun `SPEC-5 and SEC-2 a settling whose reads fail leaves each deletion as it was, writes nothing and logs it`() =
        runTest {
            val intervals = Intervals()
            intervals.events.remove(intervals.event(3005))
            val deletions = mapOf(intervals.deletion(3002, DeletionState.PENDING), intervals.deletion(3005, DeletionState.EVENT_REMOVED))
            val service = service(record().copy(deletedWorkouts = deletions))

            for (read in listOf("events", "workouts", "folders", "training-plan")) {
                intervals.failing += read
                assertFalse(service.reconcile(), read)
                intervals.failing -= read
                assertEquals(deletions, stored().deletedWorkouts, read)
            }

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertTrue(logged.any { "not settled" in it }, "$logged")
        }

    @Test
    fun `AC 95 and SPEC-4 any input the check was bound to, changed since, sends nothing`() =
        runTest {
            val intervals = Intervals()
            val service = service()
            val withRecord = { change: (PlanRecord) -> PlanRecord ->
                store.update { p -> p.copy(plans = p.plans.mapValues { (_, r) -> change(r) }) }
            }
            // Each change, what it should give, and how it is undone; the check is shown again before each.
            val cases =
                listOf(
                    Triple("the event's name", { intervals.event(friday).name += " (edited)" }, {
                        intervals.event(friday).name = intervals.event(friday).name.removeSuffix(" (edited)")
                    }),
                    Triple(
                        "another workout of its week",
                        {
                            val i = intervals.workouts.indexOfFirst { it.id == friday - 1 }
                            intervals.workouts[i] = intervals.workouts[i].let { Workout(it.id, it.day, it.name, it.miles + 1, it.label) }
                        },
                        {
                            val i = intervals.workouts.indexOfFirst { it.id == friday - 1 }
                            intervals.workouts[i] = intervals.workouts[i].let { Workout(it.id, it.day, it.name, it.miles - 1, it.label) }
                        },
                    ),
                    Triple(
                        "the plan record's map",
                        { withRecord { it.copy(movedEvents = mapOf(UNLINKED_EVENT to MovedEventRecord(3002, COACHED))) } },
                        { withRecord { it.copy(movedEvents = emptyMap()) } },
                    ),
                    Triple(
                        "the event's id",
                        {
                            val e = intervals.event(friday)
                            intervals.events.remove(e)
                            intervals.events += Event(UNLINKED_EVENT, e.category, e.start, e.name, e.folderId, e.workoutId)
                        },
                        {
                            val e = intervals.events.single { it.id == UNLINKED_EVENT }
                            intervals.events.remove(e)
                            intervals.events += Event(friday + EVENT_OFFSET, e.category, e.start, e.name, e.folderId, e.workoutId)
                        },
                    ),
                )
            for ((case, change, undo) in cases) {
                val preview = service.ready(friday)
                change()
                assertIs<DeleteResult.Stale>(service.confirm(preview), case)
                undo()
                assertTrue(server.writes().isEmpty(), "$case: ${server.writes()}")
                assertEquals(emptyMap(), stored().deletedWorkouts, case)
            }
            // A change that blocks the deletion now: no longer the applied plan, the plan links gone, today's run done.
            val refused =
                listOf(
                    Triple("the applied plan", WorkoutDeleteService.NOT_APPLIED, { on: Boolean ->
                        intervals.appliedId =
                            if (on) OTHER_FOLDER_ID else FOLDER_ID
                    }),
                    Triple(
                        "the event's plan links",
                        WorkoutDeleteService.NO_EVENT,
                        { on: Boolean ->
                            intervals.event(friday).let {
                                it.folderId = if (on) null else FOLDER_ID
                                it.workoutId =
                                    if (on) null else friday
                            }
                        },
                    ),
                )
            for ((case, reason, set) in refused) {
                val preview = service.ready(friday)
                set(true)
                assertEquals(DeleteResult.NotWritable(reason), service.confirm(preview), case)
                set(false)
            }
            val today = service.ready(3001)
            intervals.runToday = true
            assertEquals(DeleteResult.NotWritable("You've already run today; today's workout stays."), service.confirm(today))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertEquals(emptyMap(), stored().deletedWorkouts)
        }

    @Test
    fun `AC 94 an event with no plan links is matched through the plan record's map, and that very event is deleted`() =
        runTest {
            val intervals = Intervals()
            val linked = intervals.event(friday)
            intervals.events.remove(linked)
            intervals.events += Event(UNLINKED_EVENT, "WORKOUT", linked.start, linked.name, null, null)
            // Another unlinked WORKOUT event on the date, which nothing maps, is not it.
            intervals.events += Event(UNLINKED_EVENT + 1, "WORKOUT", linked.start, "Extra", null, null)
            val service = service(record().copy(movedEvents = mapOf(UNLINKED_EVENT to MovedEventRecord(friday, COACHED))))
            val preview = service.ready(friday)
            assertEquals(UNLINKED_EVENT, preview.eventId)

            assertIs<DeleteResult.Success>(service.confirm(preview))

            assertEquals(
                listOf("DELETE /athlete/$COACHED/events/$UNLINKED_EVENT", "DELETE /athlete/$OWNER/workouts/$friday"),
                writes(),
            )
            assertTrue(intervals.events.any { it.id == UNLINKED_EVENT + 1 })
            assertEquals(emptyMap(), stored().movedEvents)
        }

    @Test
    fun `AC 79, 80, 84 and 97 the race, a past workout and an invalid time zone disable the entry with the specified words`() =
        runTest {
            val intervals = Intervals()
            val race = service(record().copy(planType = "RACE", raceDate = "2027-01-01"))
            assertEquals(MoveEntryStatus.Disabled("The race is fixed."), race.entryStatus(FOLDER_ID, friday))
            assertEquals(MoveEntryStatus.Enabled, race.entryStatus(FOLDER_ID, friday - 1))

            // Tue 8 Dec's workout, once Wed 9 Dec has come.
            now = dec(9).atTime(8, 0).toInstant(ZoneOffset.UTC)
            assertEquals(MoveEntryStatus.Disabled("Dates before today can't be changed."), service().entryStatus(FOLDER_ID, 3001))
            now = dec(8).atTime(8, 0).toInstant(ZoneOffset.UTC)

            intervals.timezone = "Not/A_Zone"
            assertEquals(
                MoveEntryStatus.Disabled("Set your time zone in intervals.icu to delete workouts."),
                service().entryStatus(FOLDER_ID, friday),
            )
            intervals.timezone = "UTC"
            intervals.runToday = true
            assertEquals(
                MoveEntryStatus.Disabled("You've already run today; today's workout stays."),
                service().entryStatus(FOLDER_ID, 3001),
            )
            assertEquals(
                MoveEntryStatus.Disabled("Choose this plan's method to delete its workouts."),
                service(null).entryStatus(FOLDER_ID, friday),
            )
            intervals.appliedId = OTHER_FOLDER_ID
            assertEquals(
                MoveEntryStatus.Disabled("Only the applied plan's workouts can be deleted."),
                service().entryStatus(FOLDER_ID, friday),
            )
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val FOLDER_ID = 300L
        const val OTHER_FOLDER_ID = 301L
        const val EVENT_OFFSET = 6000L
        const val UNLINKED_EVENT = 7999L
        const val METERS_PER_MILE = 1609.344
    }
}
