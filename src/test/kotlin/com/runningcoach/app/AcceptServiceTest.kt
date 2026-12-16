package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.DesktopPreferencesAccess
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.TitleDeriver
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.leaves
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.syntheticSuggestion
import com.runningcoach.testing.testClient
import com.runningcoach.ui.DesktopAcceptPolicy
import com.runningcoach.ui.DesktopSuggestionsSession
import com.runningcoach.ui.SharedGeneratorHolder
import com.runningcoach.ui.SuggestionsHolder
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AcceptServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val method = DanielsMethod()

    // One paced, timed easy step, so the read-back passes every step check; with the distance intervals.icu derives for it.
    private val doc = WorkoutDocDto(steps = listOf(pacedStep("Easy")))
    private val derivedTitle = TitleDeriver.derive(checkNotNull(DtoMapping.doc(doc)), null, method.titleStyle)
    private val workoutDate = FOLDER_START.plusDays(WORKOUT_DAY.toLong())

    /** A stateful stand-in for the owner's folder [FOLDER_ID] and the coached athlete's applied plan. */
    private inner class Intervals(
        var appliedPlanId: Long? = FOLDER_ID,
        var appliedStart: String? = FOLDER_START.toString(),
        private val failWorkoutPut: Boolean = false,
        var workoutDay: Int = WORKOUT_DAY,
        workoutDoc: WorkoutDocDto = doc,
    ) {
        var workoutName = derivedTitle
        var description: String? = null

        // The steps served: as constructed, then rebuilt from each description written, as intervals.icu parses it.
        var workoutDoc = workoutDoc
        var otherWorkout = false
        var otherWorkoutDay = 0
        var unreadablePut = false
        var failEvents = false

        // The athlete's events of the edited workout: its own one, with or without its plan links, then linked copies.
        var matchingEvents = 1
        var eventLinked = true
        var eventPlanWorkoutId = WORKOUT_ID
        var eventName: String? = derivedTitle
        private var eventOwnDescription: String? = null
        private var eventDescriptionSet = false

        // As the plan applied it, the event holds the workout's description until it is set or the workout is written.
        var eventDescription: String?
            get() = if (eventDescriptionSet) eventOwnDescription else description
            set(value) {
                eventOwnDescription = value
                eventDescriptionSet = true
            }

        // The event's steps, rebuilt from each description written to it.
        var eventDoc = workoutDoc
        var otherEventServed = true

        // A status every event PUT answers instead of applying it, or whether an OK one is not applied.
        var eventPutStatus: HttpStatusCode? = null
        var eventPutIgnored = false

        // Whether the next event PUT is applied but answered with an unreadable success body.
        var eventPutUnreadable = false
        val eventPutStarted = CompletableDeferred<Unit>()

        // Holds the first event PUT, once applied, until completed.
        var releaseEventPut: CompletableDeferred<Unit>? = null
        var putStarted = CompletableDeferred<Unit>()
        var releasePut: CompletableDeferred<Unit>? = null
        val verifyStarted = CompletableDeferred<Unit>()
        var releaseVerify: CompletableDeferred<Unit>? = null

        init {
            server.on(HttpMethod.Get, "/athlete/$COACHED/training-plan") {
                val start = appliedStart?.let { "\"$it\"" } ?: "null"
                respondJson("""{"training_plan_id":$appliedPlanId,"training_plan_start_date":$start,"timezone":"UTC"}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                releaseVerify?.let {
                    verifyStarted.complete(Unit)
                    it.await()
                }
                respondJson(
                    """[{"id":$FOLDER_ID,"athlete_id":"$OWNER","name":"Spring block","start_date_local":"${FOLDER_START}T00:00:00"}]""",
                )
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") {
                val docJson = IntervalsJson.encodeToString(WorkoutDocDto.serializer(), this@Intervals.workoutDoc)
                respondJson(
                    """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":$workoutDay,"name":"$workoutName",""" +
                        """"description":${JsonPrimitive(description)},"workout_doc":$docJson}""" +
                        (if (otherWorkout) ",${otherWorkoutJson()}]" else "]"),
                )
            }
            server.on(HttpMethod.Put, "/athlete/$OWNER/workouts/$WORKOUT_ID") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                putStarted.complete(Unit)
                if (!failWorkoutPut) {
                    // The event keeps the description it was applied with.
                    if (!eventDescriptionSet) eventDescription = description
                    workoutName = body["name"]!!.jsonPrimitive.content
                    body["description"]?.let {
                        description = it.jsonPrimitive.content
                        this@Intervals.workoutDoc = IcuText.docDto(it.jsonPrimitive.content, bothAmounts = true)
                    }
                }
                // Held once applied, as a request that landed before its answer came back.
                releasePut?.await()
                if (failWorkoutPut) return@on respondJson("{}", HttpStatusCode.ServiceUnavailable)
                respondJson(if (unreadablePut) "not json" else """{"id":$WORKOUT_ID}""")
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/events") {
                if (failEvents) return@on respondJson("{}", HttpStatusCode.BadRequest)
                val own = (0 until matchingEvents).map { eventJson(EVENT_ID + 2 * it, linked = eventLinked || it > 0) }
                respondJson((own + listOfNotNull(otherEvent().takeIf { otherWorkout && otherEventServed })).joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Put, "/athlete/$COACHED/events/\\d+") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                if (eventPutStatus == null && !eventPutIgnored) {
                    eventName = body["name"]!!.jsonPrimitive.content
                    eventDescription = body["description"]!!.jsonPrimitive.content
                    eventDoc = IcuText.docDto(body["description"]!!.jsonPrimitive.content, bothAmounts = true)
                }
                releaseEventPut?.let {
                    releaseEventPut = null
                    eventPutStarted.complete(Unit)
                    it.await()
                }
                eventPutStatus?.let { return@on respondJson("{}", it) }
                if (eventPutUnreadable) {
                    eventPutUnreadable = false
                    return@on respondJson("not json")
                }
                respondJson(eventJson(EVENT_ID, eventLinked))
            }
        }

        private fun eventJson(
            id: Long,
            linked: Boolean,
        ): String {
            val date = FOLDER_START.plusDays(workoutDay.toLong())
            val links = if (linked) ""","plan_folder_id":$FOLDER_ID,"plan_workout_id":$eventPlanWorkoutId""" else ""
            return """{"id":$id,"category":"WORKOUT","start_date_local":"${date}T00:00:00","name":${JsonPrimitive(eventName)},""" +
                """"description":${JsonPrimitive(eventDescription)}$links}"""
        }

        private fun otherWorkoutJson() = """{"id":$OTHER_WORKOUT_ID,"folder_id":$FOLDER_ID,"day":$otherWorkoutDay,"name":"Easy"}"""

        private fun otherEvent(): String {
            val date = FOLDER_START.plusDays(otherWorkoutDay.toLong())
            return """{"id":${EVENT_ID + 1},"category":"WORKOUT","start_date_local":"${date}T00:00:00",""" +
                """"name":"Easy","plan_folder_id":$FOLDER_ID,"plan_workout_id":$OTHER_WORKOUT_ID}"""
        }
    }

    private lateinit var session: AthleteSession

    private fun service(services: AppServices = services()): AcceptService {
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return AcceptService(session, VerificationRunner(session))
    }

    private fun services(
        io: CoroutineDispatcher = Dispatchers.IO,
        preferences: PreferencesAccess? = null,
    ): AppServices {
        val store = PreferencesStore(dir.resolve("preferences.json"))
        return AppServices(
            { server.engine },
            InMemorySecretStore(),
            store,
            clock,
            {},
            {},
            io,
            preferences = preferences ?: DesktopPreferencesAccess(store, io),
        )
    }

    private fun suggestion(name: String = derivedTitle) =
        syntheticSuggestion(
            ruleId = "§6 rule 1",
            reason = "Week over the ceiling.",
            citation = "Daniels' Running Formula ch. 4",
            targetWorkoutId = WORKOUT_ID,
            targetDate = workoutDate,
            // As the analysis read the served workout, so the accept's staleness check passes.
            before = RulesEngine.snapshot(analysed().single()),
            after = WorkoutSnapshot(name, null, "- Easy 30m 9:00/mi-10:00/mi Pace"),
            fingerprint = "accept-test",
        )

    private val context =
        AcceptContext(
            folderId = FOLDER_ID,
            method = method,
            raceDate = null,
            expectedWorkoutCount = 1,
            preEditLongRunFlagged = 0,
            preEditStartDate = FOLDER_START.toKotlinLocalDate(),
            analysedWorkouts = analysed(),
        )

    /** The folder as an analysis read it from [Intervals] with [day] and [description]. */
    private fun analysed(
        day: Int = WORKOUT_DAY,
        description: String? = null,
        workoutDoc: WorkoutDocDto = doc,
    ) = listOf(PlanWorkout(WORKOUT_ID, FOLDER_ID, day, derivedTitle, description, DtoMapping.doc(workoutDoc)))

    // As an outside builder writes it: the step's label names no zone, so the folder is not labelled as the app writes it.
    private val externalDoc = WorkoutDocDto(steps = listOf(pacedStep("Goal Pace")))

    /** Accepts a renamed edit on a folder served with [externalDoc], so the read-back title differs from the derived one. */
    private suspend fun acceptRenamedOnExternalDoc(record: PlanRecord? = null): AcceptResult {
        Intervals(workoutDoc = externalDoc)
        val analysedWorkouts = analysed(workoutDoc = externalDoc)
        // Its step keeps the outside builder's label, which intervals.icu reads back from the written text.
        val edit =
            suggestion(name = "Saturday Goal Pace").copy(
                before = RulesEngine.snapshot(analysedWorkouts.single()),
                after = WorkoutSnapshot("Saturday Goal Pace", null, "- Goal Pace 30m 9:00/mi-10:00/mi Pace"),
            )
        return service().accept(edit, context.copy(analysedWorkouts = analysedWorkouts, analysedRecord = record))
    }

    private fun indexOf(
        method: String,
        path: String,
    ) = server.requests.indexOfFirst { it.method == method && it.path == path }

    @Test
    fun `AC 82 (2a-features) accepting a Limited card sends one workout PUT and its event PUT, no POST, no DELETE and no folder`() =
        runTest {
            // The served run, 30 min easy, on a day a 20 min LIMITED away period covers: shortened to its cap.
            val text = "- Easy 30m 9:00/mi-10:00/mi Pace intensity=active"
            Intervals().description = text
            val workouts = analysed(description = text)
            val plan = WorkoutClassifier.classify(FolderSnapshot(FOLDER_ID, "Spring block", FOLDER_START), workouts, method, null)
            val limited =
                CalendarSpan(-1, SpanKind.AWAY, workoutDate, workoutDate, "", null, Availability.LIMITED, capSec = LIMITED_CAP_SEC)
            val card =
                RulesEngine
                    .analyse(
                        AnalysisInput(
                            today = today.toKotlinLocalDate(),
                            plan = plan,
                            methodKnown = true,
                            runsPerWeek = 1,
                            volumeCeiling = null,
                            activities = emptyList(),
                            activitiesFrom = today.toKotlinLocalDate(),
                            wellness = emptyList(),
                            injuryReports = emptyList(),
                            anchorVdot = null,
                            thresholdPaceSetting = null,
                            raceDate = null,
                            completedWorkouts = emptyList(),
                            rejectedFingerprints = emptySet(),
                            calendarSpans = listOf(limited),
                        ),
                    ).single { it.ruleId == RuleIds.LIMITED }
            assertTrue(card.writable, "$card")

            val result = service().accept(card, context.copy(analysedWorkouts = workouts))

            assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `missing safety history before Accept refuses the edit`() =
        runTest {
            Intervals()
            val backing = DesktopPreferencesAccess(PreferencesStore(dir.resolve("preferences.json")), Dispatchers.IO)
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences = throw PreferencesAccessException("safety history is missing")
                }
            val result = assertIs<AcceptResult.Failure>(service(services(preferences = access)).accept(suggestion(), context))
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertTrue(result.written.isEmpty())
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `unavailable safety history during verification reports the completed Accept`() =
        runTest {
            Intervals()
            val backing = DesktopPreferencesAccess(PreferencesStore(dir.resolve("preferences.json")), Dispatchers.IO)
            var reads = 0
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences {
                        if (++reads > 1) throw PreferencesAccessException("safety history is missing")
                        return backing.load()
                    }
                }
            val result = assertIs<AcceptResult.Failure>(service(services(preferences = access)).accept(suggestion(), context))
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertTrue(result.written.isNotEmpty())
            assertTrue("written but could not be verified" in result.message)
            assertTrue(server.writes().isNotEmpty())
        }

    @Test
    fun `AC 97 accept puts the workout under the owner then the coached athlete's event in place, and never re-applies`() =
        runTest {
            val intervals = Intervals()

            assertIs<AcceptResult.Success>(service().accept(suggestion(), context))

            val workoutPut = indexOf("PUT", "/athlete/$OWNER/workouts/$WORKOUT_ID")
            val eventPut = indexOf("PUT", "/athlete/$COACHED/events/$EVENT_ID")
            val eventsGet = server.requests.take(workoutPut).indexOfLast { it.path == "/athlete/$COACHED/events" }
            assertTrue(eventsGet in 0 until workoutPut, "${server.requests}")
            assertTrue(workoutPut < eventPut, "${server.requests}")
            // The event keeps its id, date and category; only its name and description change, its links sent as held.
            val body = Json.parseToJsonElement(server.requests[eventPut].body).jsonObject
            assertEquals(setOf("name", "description", "plan_folder_id", "plan_workout_id"), body.keys)
            assertEquals(
                listOf("$FOLDER_ID", "$WORKOUT_ID"),
                listOf("plan_folder_id", "plan_workout_id").map { body[it]!!.jsonPrimitive.content },
            )
            assertEquals(derivedTitle to "- Easy 30m 9:00/mi-10:00/mi Pace", intervals.eventName to intervals.eventDescription)
            assertTrue(server.writes().none { it.path.endsWith("/training-plan") || it.method != "PUT" }, "${server.writes()}")
        }

    @ParameterizedTest
    @ValueSource(strings = ["none", "2027-03-03", LATER_MONDAY])
    fun `accept on the applied plan edits in place whatever its applied start, Monday, another day or none`(applied: String) =
        runTest {
            Intervals(appliedStart = applied.takeUnless { it == "none" })

            val result = service().accept(suggestion(), context)

            // The read-back may report the applied start; the edit itself never depends on it.
            assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `AC 141 accept on a plan started on a Wednesday dates the edit from the folder Monday and edits its event in place`() =
        runTest {
            // The app applied the plan it created from its folder Monday (PlanWriter), so that is its applied start.
            Intervals(appliedStart = FOLDER_START.toString())
            val wednesday = FOLDER_START.plusDays(2)
            val record =
                PlanRecord(
                    folderId = FOLDER_ID,
                    ownerId = OWNER,
                    athleteId = COACHED,
                    method = MethodId.DANIELS.name,
                    requestedStartDate = wednesday.toString(),
                )
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            // The analysis dates the edit's workout as the classifier reads it with the stored Wednesday start.
            val folder = FolderSnapshot(FOLDER_ID, "Spring block", FOLDER_START)
            val targetDate =
                WorkoutClassifier
                    .classify(folder, analysed(), method, null, requestedStartDate = wednesday.toKotlinLocalDate())
                    .workouts
                    .single()
                    .date
                    .toJavaLocalDate()
            assertEquals(FOLDER_START.plusDays(WORKOUT_DAY.toLong()), targetDate)

            val edit = suggestion().copy(targetDate = targetDate.toKotlinLocalDate())
            val result = assertIs<AcceptResult.Success>(service().accept(edit, context.copy(analysedRecord = record)))

            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertEquals(
                CheckStatus.PASS,
                result.report.checks
                    .single { it.name == CheckNames.START_ALIGNMENT }
                    .status,
                "${result.report}",
            )
        }

    @Test
    fun `AC 137 an accept's read-back fails start alignment when the stored start date is not in the folder's first week`() =
        runTest {
            Intervals()
            val record = record(requestedStartDate = FOLDER_START.plusDays(9).toString())
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.VerificationFailed>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(listOf(CheckNames.START_ALIGNMENT), result.failingChecks, "${result.report}")
            val alignment = result.report.checks.single { it.name == CheckNames.START_ALIGNMENT }
            assertTrue(FOLDER_START.plusDays(9).toString() in alignment.detail, alignment.detail)
        }

    @Test
    fun `AC 136 an accept's read-back of a plan with no stored start date aligns it on its folder Monday`() =
        runTest {
            Intervals()
            val record = record(requestedStartDate = null)
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            val alignment = result.report.checks.single { it.name == CheckNames.START_ALIGNMENT }
            assertEquals(CheckStatus.PASS, alignment.status, alignment.detail)
        }

    @Test
    fun `AC 138 an accept's read-back does not report a plan day before the stored start date missing from the calendar`() =
        runTest {
            // The calendar has no event for the edited workout's day's other run, which falls before the stored Friday start.
            Intervals().apply {
                otherWorkout = true
                otherWorkoutDay = WORKOUT_DAY
                otherEventServed = false
            }
            val friday = FOLDER_START.plusDays(4)
            check(workoutDate < friday)
            val record = record(requestedStartDate = friday.toString())
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val other = PlanWorkout(OTHER_WORKOUT_ID, FOLDER_ID, WORKOUT_DAY, "Easy", null, null)
            val analysedTwo = context.copy(expectedWorkoutCount = 2, analysedWorkouts = analysed() + other, analysedRecord = record)

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), analysedTwo))

            val calendar = result.report.checks.single { it.name == CheckNames.CALENDAR }
            assertEquals(CheckStatus.PASS, calendar.status, calendar.detail)
        }

    /** The app's own record of folder [FOLDER_ID], with [requestedStartDate] as its stored start date. */
    private fun record(requestedStartDate: String?) =
        PlanRecord(
            folderId = FOLDER_ID,
            ownerId = OWNER,
            athleteId = COACHED,
            method = MethodId.DANIELS.name,
            requestedStartDate = requestedStartDate,
        )

    @Test
    fun `AC 98 accept writes no event but the edited workout's own, by id, and creates or removes none`() =
        runTest {
            Intervals().otherWorkout = true

            service().accept(suggestion(), context.copy(expectedWorkoutCount = 2, analysedWorkouts = analysed() + otherWorkout()))

            val eventWrites = server.writes().filter { "/events" in it.path }
            assertEquals(listOf("PUT /athlete/$COACHED/events/$EVENT_ID"), eventWrites.map { "${it.method} ${it.path}" })
            assertTrue(eventWrites.all { it.query.isEmpty() }, "$eventWrites")
        }

    /** The workout [Intervals] serves beside the edited one once its `otherWorkout` is set, on day 0. */
    private fun otherWorkout() = PlanWorkout(OTHER_WORKOUT_ID, FOLDER_ID, 0, "Easy", null, null)

    @Test
    fun `AC 99 accept on a folder that is not the applied plan sends the workout PUT and no training-plan PUT`() =
        runTest {
            Intervals(appliedPlanId = OTHER_FOLDER_ID)

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), context))

            assertEquals(listOf("PUT" to "/athlete/$OWNER/workouts/$WORKOUT_ID"), server.writes().map { it.method to it.path })
            assertEquals(listOf(WrittenObject(WrittenObject.WORKOUT, WORKOUT_ID.toString())), result.written)
        }

    @ParameterizedTest
    @ValueSource(strings = ["moved workout", "moved event"])
    fun `an Accept on the applied plan whose record holds a moved workout or event edits in place and re-applies nothing`(moved: String) =
        runTest {
            Intervals()
            val record =
                when (moved) {
                    // A move whose event kept both plan links records the workout alone (AC 153).
                    "moved workout" -> record(null).copy(movedWorkouts = mapOf(OTHER_WORKOUT_ID to "$workoutDate"))
                    else -> record(null).copy(movedEvents = mapOf(EVENT_ID + 1 to MovedEventRecord(OTHER_WORKOUT_ID, COACHED)))
                }
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `an Accept on a moved workout whose event dropped its links finds it by the record's map and edits it, adding none`() =
        runTest {
            val intervals = Intervals().apply { eventLinked = false }
            val record = record(null).copy(movedEvents = mapOf(EVENT_ID to MovedEventRecord(WORKOUT_ID, COACHED)))
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            // Sent as it holds them: no links to send, so none are added.
            assertEquals(setOf("name", "description"), Json.parseToJsonElement(server.writes().last().body).jsonObject.keys)
            assertEquals("- Easy 30m 9:00/mi-10:00/mi Pace", intervals.eventDescription)
            assertEquals(
                CheckStatus.PASS,
                result.report.checks
                    .single { it.name == CheckNames.CALENDAR }
                    .status,
                "${result.report}",
            )
        }

    @ParameterizedTest
    @ValueSource(ints = [0, 2])
    fun `an Accept on the applied plan whose workout has no calendar event or two is refused before any write`(count: Int) =
        runTest {
            Intervals().matchingEvents = count

            val result = service().accept(suggestion(), context)

            assertEquals(AcceptResult.NotWritable(AcceptService.eventCountReason(count)), result)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `an Accept on the applied plan whose calendar cannot be read is refused before any write`() =
        runTest {
            Intervals().failEvents = true

            assertEquals(AcceptResult.NotWritable(AcceptService.EVENTS_UNREAD_REASON), service().accept(suggestion(), context))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a failed event PUT restores a workout of steps alone to its encoded steps and leaves the event alone`() =
        runTest {
            val intervals = Intervals().apply { eventPutStatus = HttpStatusCode.BadRequest }

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals("PUT /athlete/$COACHED/events/$EVENT_ID", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertTrue("Restored workout $WORKOUT_ID" in result.message, result.message)
            val puts = server.writes().filter { it.method == "PUT" }
            assertEquals(
                listOf(
                    "/athlete/$OWNER/workouts/$WORKOUT_ID",
                    "/athlete/$COACHED/events/$EVENT_ID",
                    "/athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                puts.map { it.path },
            )
            // Written as the app encodes its steps, from which intervals.icu rebuilds the same steps.
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
            assertEquals(derivedTitle to null, intervals.eventName to intervals.eventDescription)
            assertEquals(doc, intervals.eventDoc)
        }

    @Test
    fun `an Accept cancelled during its event PUT restores the event and the workout of steps alone before it ends`() =
        runTest {
            val intervals = Intervals().apply { releaseEventPut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.eventPutStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                server.writes().map { "${it.method} ${it.path}" },
            )
            // The event's restore sends its name, its encoded steps and its links as it held them.
            val restore = Json.parseToJsonElement(server.writes()[2].body).jsonObject
            assertEquals(setOf("name", "description", "plan_folder_id", "plan_workout_id"), restore.keys)
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
            assertStepsRestored(intervals.eventName, intervals.eventDescription, intervals.eventDoc)
            assertTrue(COACHED !in session.writes.inFlight.value)
        }

    @Test
    fun `an event that does not read back as written restores the workout and leaves the event still holding its text`() =
        runTest {
            val notes = "- Easy 35m 9:00/mi-10:00/mi Pace"
            val intervals =
                Intervals().apply {
                    description = notes
                    eventDescription = notes
                    eventPutIgnored = true
                }
            val edit = suggestion().copy(before = WorkoutSnapshot(derivedTitle, null, notes))

            val result =
                assertIs<AcceptResult.Failure>(service().accept(edit, context.copy(analysedWorkouts = analysed(description = notes))))

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertEquals(emptyList(), result.written)
            // Read before its restore, the event still holds its text, so only the workout is written back.
            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertTrue("Calendar event $EVENT_ID still held the text before the edit." in result.message, result.message)
            assertTrue("Restored workout $WORKOUT_ID" in result.message, result.message)
            assertEquals(notes to notes, intervals.description to intervals.eventDescription)
        }

    /**
     * That [name], [description] and [steps] are the served workout's as an analysis read it, steps alone ([served]): its
     * name and its steps encoded as the app writes them, from which intervals.icu rebuilt the same steps, every label,
     * intensity, time, distance and pace as the app reads them.
     */
    private fun assertStepsRestored(
        name: String?,
        description: String?,
        steps: WorkoutDocDto,
        served: WorkoutDocDto = doc,
    ) {
        val before = RulesEngine.snapshot(analysed(workoutDoc = served).single())
        assertEquals(before.name to before.text, name to description)
        assertEquals(DtoMapping.doc(served), DtoMapping.doc(steps))
    }

    @Test
    fun `a workout of steps alone whose event does not read back as written is restored to its encoded steps`() =
        runTest {
            val intervals = Intervals().apply { eventPutIgnored = true }

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
            assertEquals(doc, intervals.eventDoc)
        }

    @Test
    fun `an event PUT that landed but failed is restored with the workout to the encoded steps, last written first`() =
        runTest {
            val intervals = Intervals().apply { eventPutUnreadable = true }

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals("PUT /athlete/$COACHED/events/$EVENT_ID", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertTrue("Restored calendar event $EVENT_ID and workout $WORKOUT_ID" in result.message, result.message)
            assertStepsRestored(intervals.eventName, intervals.eventDescription, intervals.eventDoc)
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
        }

    @Test
    fun `an event with no name gets an empty one back, its name sent on restore rather than left out`() =
        runTest {
            val intervals =
                Intervals().apply {
                    workoutName = ""
                    eventName = null
                    eventPutUnreadable = true
                }
            val unnamed = analysed().map { it.copy(name = "") }
            val edit = suggestion(name = "Easy run").copy(before = RulesEngine.snapshot(unnamed.single()))

            assertIs<AcceptResult.Failure>(service().accept(edit, context.copy(analysedWorkouts = unnamed)))

            val restore = server.writes()[2]
            assertEquals("PUT /athlete/$COACHED/events/$EVENT_ID", "${restore.method} ${restore.path}")
            assertEquals(
                "",
                Json
                    .parseToJsonElement(restore.body)
                    .jsonObject["name"]
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals("" to "", intervals.eventName to intervals.workoutName)
        }

    @Test
    fun `an Accept on the applied plan's workout of steps the encoder cannot write is refused before any write`() =
        runTest {
            // A distance with no unit, as intervals.icu reads one back: no text writes it exactly.
            val unencodable = WorkoutDocDto(steps = listOf(StepDto(text = "Goal Pace", distance = 5000.0)))
            Intervals(workoutDoc = unencodable)
            val workouts = analysed(workoutDoc = unencodable)
            val edit = suggestion().copy(before = RulesEngine.snapshot(workouts.single()))

            val result = service().accept(edit, context.copy(analysedWorkouts = workouts))

            assertEquals(AcceptResult.NotWritable(AcceptService.UNRESTORABLE_REASON), result)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @ParameterizedTest
    @ValueSource(strings = ["name", "description"])
    fun `an Accept whose calendar event was changed apart from its workout is refused before any write`(changed: String) =
        runTest {
            Intervals().apply {
                if (changed == "name") eventName = "Easy, moved to the evening" else eventDescription = "- Easy 40m 9:00/mi-10:00/mi Pace"
            }

            assertEquals(AcceptResult.NotWritable(AcceptService.EVENT_CHANGED_REASON), service().accept(suggestion(), context))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a workout changed elsewhere before its restore is left as it is and reported as not restored`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val intervals =
                Intervals().apply {
                    eventPutStatus = HttpStatusCode.BadRequest
                    releaseEventPut = release
                }

            val pending = async { service().accept(suggestion(), context) }
            intervals.eventPutStarted.await()
            intervals.description = "Changed in intervals.icu"
            release.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals(listOf(WrittenObject(WrittenObject.WORKOUT, "$WORKOUT_ID")), result.written)
            assertTrue("Workout $WORKOUT_ID was changed in intervals.icu since this Accept wrote it" in result.message, result.message)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertEquals("Changed in intervals.icu", intervals.description)
        }

    @Test
    fun `an Accept cancelled during a workout PUT that landed restores the workout and writes no event`() =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.putStarted.await()
            pending.cancel()
            // Lets the restoring PUT through; the cancelled one is never answered.
            intervals.releasePut!!.complete(Unit)
            pending.join()

            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$OWNER/workouts/$WORKOUT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
            assertTrue(COACHED !in session.writes.inFlight.value)
        }

    @ParameterizedTest
    @ValueSource(strings = ["plan", "start"])
    fun `a plan applied by another client while the workout PUT is held restores the workout and writes no event`(changed: String) =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.putStarted.await()
            if (changed == "plan") intervals.appliedPlanId = OTHER_FOLDER_ID else intervals.appliedStart = LATER_MONDAY
            intervals.releasePut!!.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("GET /athlete/$COACHED/training-plan", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertTrue("changed during the Accept" in result.message, result.message)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$OWNER/workouts/$WORKOUT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
        }

    @ParameterizedTest
    @ValueSource(strings = ["name", "description", "link"])
    fun `RR-1 an event changed while the workout PUT is held is not written, and the workout is restored`(changed: String) =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.putStarted.await()
            when (changed) {
                "name" -> intervals.eventName = "Easy, moved to the evening"
                "description" -> intervals.eventDescription = "- Easy 40m 9:00/mi-10:00/mi Pace"
                else -> intervals.eventPlanWorkoutId = OTHER_WORKOUT_ID
            }
            val event = Triple(intervals.eventName, intervals.eventDescription, intervals.eventPlanWorkoutId)
            intervals.releasePut!!.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertTrue(result.message.startsWith("This workout was changed in intervals.icu; analyse again."), result.message)
            assertTrue("Restored workout $WORKOUT_ID" in result.message, result.message)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$OWNER/workouts/$WORKOUT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
            assertEquals(event, Triple(intervals.eventName, intervals.eventDescription, intervals.eventPlanWorkoutId))
        }

    @Test
    fun `RR-1 an event that already holds the edit when read again, as one following its workout would, is still written`() =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.putStarted.await()
            intervals.eventDescription = "- Easy 30m 9:00/mi-10:00/mi Pace"
            intervals.releasePut!!.complete(Unit)

            assertIs<AcceptResult.Success>(pending.await())
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `RR-1 an event that cannot be read again before its PUT is not written, and the workout is restored`() =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }

            val pending = async { service().accept(suggestion(), context) }
            intervals.putStarted.await()
            intervals.failEvents = true
            intervals.releasePut!!.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertEquals(emptyList(), result.written)
            assertTrue("so the calendar event was not written" in result.message, result.message)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$OWNER/workouts/$WORKOUT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
        }

    @ParameterizedTest
    @ValueSource(strings = ["workout", "unlinked"])
    fun `RR-3 an event whose plan link changed before its restore read is left, and reported as changed since`(link: String) =
        runTest {
            val release = CompletableDeferred<Unit>()
            val intervals =
                Intervals().apply {
                    releaseEventPut = release
                    eventPutUnreadable = true
                }

            val pending = async { service().accept(suggestion(), context) }
            intervals.eventPutStarted.await()
            if (link == "workout") intervals.eventPlanWorkoutId = OTHER_WORKOUT_ID else intervals.eventLinked = false
            release.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("PUT /athlete/$COACHED/events/$EVENT_ID", result.failedCall)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "$EVENT_ID")), result.written)
            assertTrue(
                "Calendar event $EVENT_ID was changed in intervals.icu since this Accept wrote it, so it was not restored." in
                    result.message,
                result.message,
            )
            assertTrue("Restored workout $WORKOUT_ID" in result.message, result.message)
            // Only the workout is written back; the event keeps the edit and its changed link.
            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                    "PUT /athlete/$COACHED/events/$EVENT_ID",
                    "PUT /athlete/$OWNER/workouts/$WORKOUT_ID",
                ),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertEquals("- Easy 30m 9:00/mi-10:00/mi Pace", intervals.eventDescription)
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc)
        }

    @ParameterizedTest
    @ValueSource(strings = ["km distance, three decimals", "km distance alone", "sub-second pace", "per-km pace", "sub-second repeat"])
    fun `RR-2 an applied plan's workout of steps alone its encoded text would not restore exactly is refused before any write`(
        case: String,
    ) = runTest {
        val lossy =
            when (case) {
                // intervals.icu's read of these, which writes back as a rounded time, or a distance to two decimals.
                "km distance, three decimals" -> IcuText.docDto("- Easy 5.005km 9:00/mi-10:00/mi Pace", bothAmounts = true)
                "km distance alone" -> IcuText.docDto("- Easy 5.005km 9:00/mi-10:00/mi Pace")
                "sub-second pace" -> WorkoutDocDto(steps = listOf(pacedStep("Easy", fast = 540.4)))
                "per-km pace" -> IcuText.docDto("- Easy 30m 5:35/km-6:13/km Pace", bothAmounts = true)
                else ->
                    WorkoutDocDto(
                        steps =
                            listOf(
                                StepDto(
                                    reps = 4,
                                    steps = listOf(pacedStep("I", 390.0, 405.0, 180.0), pacedStep("walk", 1080.0, 1440.6, 90.0)),
                                ),
                            ),
                    )
            }
        Intervals(workoutDoc = lossy)
        val workouts = analysed(workoutDoc = lossy)
        val edit = suggestion().copy(before = RulesEngine.snapshot(workouts.single()))

        val result = service().accept(edit, context.copy(analysedWorkouts = workouts))

        assertEquals(AcceptResult.NotWritable(AcceptService.UNRESTORABLE_REASON), result)
        assertTrue(server.writes().isEmpty(), "${server.writes()}")
    }

    @Test
    fun `RR-2 a workout of steps alone with repeats, strides and walks is edited and restored step for step`() =
        runTest {
            val served = IcuText.docDto(EncodedStepsTest.SESSION, bothAmounts = true)
            val intervals = Intervals(workoutDoc = served).apply { eventPutUnreadable = true }
            val workouts = analysed(workoutDoc = served)
            val edit = suggestion().copy(before = RulesEngine.snapshot(workouts.single()))

            val result = assertIs<AcceptResult.Failure>(service().accept(edit, context.copy(analysedWorkouts = workouts)))

            assertTrue("Restored calendar event $EVENT_ID and workout $WORKOUT_ID" in result.message, result.message)
            assertStepsRestored(intervals.workoutName, intervals.description, intervals.workoutDoc, served)
            assertStepsRestored(intervals.eventName, intervals.eventDescription, intervals.eventDoc, served)
        }

    @ParameterizedTest
    @CsvSource("DANIELS, MI", "DANIELS, KM", "SINGLES, MI", "SINGLES, KM")
    fun `RR-2 a workout the app generated is still edited in place, for each method in mi and km`(
        id: MethodId,
        unit: DistanceUnit,
    ) = runTest {
        val method = PlanFixtures.methods().single { it.id == id }
        val request = PlanFixtures.requestAtMiles(method, miles = 30, weeks = 12, runsPerWeek = 5, raceDistanceM = 10000.0)
        val plan = PlanFixtures.planAt(request.copy(distanceUnit = unit), checkNotNull(request.volumeCeiling))
        // Its session with the most steps, as intervals.icu lists it once written: its description and the steps read from it.
        val generated =
            plan.written().maxBy {
                it.doc
                    ?.leaves()
                    .orEmpty()
                    .size
            }
        val text = checkNotNull(generated.description)
        val served = IcuText.docDto(text, bothAmounts = true)
        Intervals(workoutDoc = served).description = text
        val workouts = analysed(description = text, workoutDoc = served)
        val edit = suggestion().copy(before = RulesEngine.snapshot(workouts.single()))

        val result = service().accept(edit, context.copy(analysedWorkouts = workouts))

        assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
        assertEquals(
            listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
            server.writes().map { "${it.method} ${it.path}" },
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["MI", "KM"])
    fun `an Accept writes the plan's own unit into the event as into the workout, mi or km`(unit: String) =
        runTest {
            val intervals = Intervals()
            val text = if (unit == "KM") "- Easy 5km 5:35/km-6:13/km Pace" else "- Easy 3.1mi 9:00/mi-10:00/mi Pace"
            val record = record(null).copy(distanceUnit = DistanceUnit.KM.name.takeIf { unit == "KM" })
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val edit = suggestion().copy(after = WorkoutSnapshot(derivedTitle, null, text))

            val result = service().accept(edit, context.copy(analysedRecord = record))

            assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
            val (workoutBody, eventBody) =
                server.writes().map {
                    Json
                        .parseToJsonElement(
                            it.body,
                        ).jsonObject["description"]!!
                        .jsonPrimitive.content
                }
            assertEquals(listOf(text, text, text), listOf(workoutBody, eventBody, intervals.eventDescription))
        }

    @ParameterizedTest
    @ValueSource(strings = [DeletionState.EVENT_REMOVED, DeletionState.COMPLETE])
    fun `an Accept on the applied plan whose record holds a deletion edits in place, the deleted workout gone or not`(state: String) =
        runTest {
            Intervals()
            val deleted = DeletedWorkoutRecord("$workoutDate", COACHED, EVENT_ID + 1, state)
            val record = record(null).copy(deletedWorkouts = mapOf(OTHER_WORKOUT_ID to deleted))
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            // Nothing re-applies the plan, so nothing can bring the deleted workout back.
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `move AC 144 an Accept on a plan that is not applied puts its workout whatever its record's moves, and re-applies nothing`() =
        runTest {
            Intervals(appliedPlanId = OTHER_FOLDER_ID)
            val record = record(null).copy(movedWorkouts = mapOf(OTHER_WORKOUT_ID to "$workoutDate"))
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(listOf("PUT" to "/athlete/$OWNER/workouts/$WORKOUT_ID"), server.writes().map { it.method to it.path })
        }

    @Test
    fun `move AC 152 an accepted edit drops the deviations accepted for the workout it rewrites, and keeps the others`() =
        runTest {
            Intervals(appliedPlanId = OTHER_FOLDER_ID)
            val edited = AcceptedDeviationRecord(WORKOUT_ID, workoutDate.toString(), "Back-to-back hard days", null, "Club night")
            val other = AcceptedDeviationRecord(OTHER_WORKOUT_ID, workoutDate.toString(), "Limited day", null, "Short day")
            val record =
                PlanRecord(FOLDER_ID, OWNER, COACHED, MethodId.DANIELS.name, acceptedDeviations = listOf(edited, other))
            val store = PreferencesStore(dir.resolve("preferences.json"))
            store.update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(
                listOf(other),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .acceptedDeviations,
            )
        }

    @Test
    fun `move C COR-8 an Accept's report neither lists nor is waived by the deviations its edit drops, its rule's targets too`() =
        runTest {
            Intervals(appliedPlanId = OTHER_FOLDER_ID)
            val edited = AcceptedDeviationRecord(WORKOUT_ID, workoutDate.toString(), "Back-to-back hard days", null, "Club night")
            // Accepted for another workout's move, its rule targeting the workout the edit rewrites.
            val targeting =
                AcceptedDeviationRecord(
                    OTHER_WORKOUT_ID,
                    workoutDate.toString(),
                    "Long run within its share of each week",
                    null,
                    "Short week",
                    mapOf(WORKOUT_ID to workoutDate.toString()),
                )
            val other = AcceptedDeviationRecord(OTHER_WORKOUT_ID, workoutDate.toString(), "Limited day", null, "Short day")
            val record = PlanRecord(FOLDER_ID, OWNER, COACHED, MethodId.DANIELS.name, acceptedDeviations = listOf(edited, targeting, other))
            val store = PreferencesStore(dir.resolve("preferences.json"))
            store.update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), context.copy(analysedRecord = record)))

            assertEquals(
                listOf(other),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .acceptedDeviations,
            )
            assertEquals(
                listOf(
                    "workout $OTHER_WORKOUT_ID on $workoutDate: Limited day — Short day (lapsed: workout $OTHER_WORKOUT_ID is on another date)",
                ),
                result.report.checks
                    .filter { it.name == CheckNames.ACCEPTED_DEVIATION }
                    .map { it.detail },
            )
        }

    @Test
    fun `move AC 149 and 152 an accepted Rule 4 edit drops its workout's deviations and keeps every other under its own id`() =
        runTest {
            // A Rule 4 Accept rewrites its workout in place, under the same id: no session gets a new id, so every other
            // workout's deviation, lapsed ones too, is carried through untouched, and the rewritten one's are dropped.
            Intervals()
            val edited = AcceptedDeviationRecord(WORKOUT_ID, workoutDate.toString(), "Race taper", null, "Tune-up race")
            val editedLapsed = AcceptedDeviationRecord(WORKOUT_ID, "${workoutDate.minusDays(1)}", "Limited day", null, "Moved since")
            val other = AcceptedDeviationRecord(OTHER_WORKOUT_ID, "${workoutDate.plusDays(2)}", "Race taper", null, "Club relay")
            val otherLapsed = AcceptedDeviationRecord(OTHER_WORKOUT_ID, "${workoutDate.plusDays(1)}", "Limited day", null, "Short day")
            val record =
                PlanRecord(
                    FOLDER_ID,
                    OWNER,
                    COACHED,
                    MethodId.DANIELS.name,
                    acceptedDeviations = listOf(edited, other, editedLapsed, otherLapsed),
                )
            val store = PreferencesStore(dir.resolve("preferences.json"))
            store.update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val rule4 =
                syntheticSuggestion(
                    ruleId = RuleIds.rule(4),
                    reason = "Interval (I) work within three weeks of race week peaks VO2max too late: run these reps at T pace instead.",
                    citation = "Daniels' Running Formula ch. 4",
                    targetWorkoutId = WORKOUT_ID,
                    targetDate = workoutDate,
                    before = RulesEngine.snapshot(analysed().single()),
                    after = WorkoutSnapshot(derivedTitle, null, "- Easy 30m 9:00/mi-10:00/mi Pace"),
                    fingerprint = "rule-4-accept",
                )

            val result = assertIs<AcceptResult.Success>(service().accept(rule4, context.copy(analysedRecord = record)))

            assertEquals(null, result.warning)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertEquals(
                listOf(other, otherLapsed),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .acceptedDeviations,
            )
        }

    @Test
    fun `move AC 152 a preferences failure dropping the edited workout's deviations still verifies, and says so`() =
        runTest {
            Intervals()
            val edited = AcceptedDeviationRecord(WORKOUT_ID, workoutDate.toString(), "Back-to-back hard days", null, "Club night")
            val record = PlanRecord(FOLDER_ID, OWNER, COACHED, MethodId.DANIELS.name, acceptedDeviations = listOf(edited))
            val store = PreferencesStore(dir.resolve("preferences.json"))
            store.update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val service = service()
            // The preferences file still reads, but nothing can be written beside it.
            assertTrue(dir.toFile().setWritable(false))
            val result =
                try {
                    service.accept(suggestion(), context.copy(analysedRecord = record))
                } finally {
                    dir.toFile().setWritable(true)
                }

            val success = assertIs<AcceptResult.Success>(result)
            assertEquals(AcceptService.DEVIATIONS_NOT_DROPPED, success.warning)
            assertEquals(
                listOf("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", "PUT /athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertTrue(success.report.checks.isNotEmpty())
            assertEquals(
                listOf(WrittenObject(WrittenObject.WORKOUT, "$WORKOUT_ID"), WrittenObject(WrittenObject.EVENT, "$EVENT_ID")),
                success.written,
            )
            assertEquals(
                listOf(edited),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .acceptedDeviations,
            )
        }

    @Test
    fun `AC 100 a workout PUT failing after all retries is a failure naming the call and no event PUT`() =
        runTest {
            Intervals(failWorkoutPut = true)

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", result.failedCall)
            assertEquals(emptyList(), result.written)
            // A 503 may follow a write the server applied, so the workout is read back: it still holds its text.
            assertEquals(emptyList(), result.uncertain)
            assertTrue("Workout $WORKOUT_ID still held the text before the edit." in result.message, result.message)
            assertEquals(MAX_ATTEMPTS, server.writes().count { it.path == "/athlete/$OWNER/workouts/$WORKOUT_ID" })
            assertEquals(MAX_ATTEMPTS, server.writes().size, "${server.writes()}")
        }

    @Test
    fun `AC 100 on a plan that is not applied a workout PUT failing after all retries is uncertain, nothing read back`() =
        runTest {
            Intervals(appliedPlanId = OTHER_FOLDER_ID, failWorkoutPut = true)

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals(listOf(WrittenObject(WrittenObject.WORKOUT, WORKOUT_ID.toString())), result.uncertain)
            assertEquals(MAX_ATTEMPTS, server.writes().size, "${server.writes()}")
        }

    @Test
    fun `AC 101 a second write for the athlete is Busy until verification ends while another athlete is not blocked`() =
        runTest {
            val intervals = Intervals().apply { releasePut = CompletableDeferred() }
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val accept = service(services(testDispatcher))
            val writer = PlanWriter(session, VerificationRunner(session))
            val holder =
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        AnalysisService(session),
                        accept,
                        ThresholdWriter(session),
                        testPlanDetailsWriter(session),
                        RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                    ),
                    backgroundScope,
                    DesktopAcceptPolicy,
                    com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                )
            val plan = PlanFixtures.plan(PlanFixtures.request(method), 1.2)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")

            val first = async { accept.accept(suggestion(), context) }
            intervals.putStarted.await()
            val sentBefore = server.requests.size

            assertEquals(AcceptResult.Busy, accept.accept(suggestion(), context))
            assertEquals(CreateResult.Busy, writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(sentBefore, server.requests.size)
            assertTrue(COACHED in session.writes.inFlight.value)
            holder.state.first { it.writing }

            // The owner's own write runs; its folder POST reaches the server (unrouted, so it fails there).
            val ownerResult = writer.create(plan, CreateMode.CREATE_ONLY, athleteId = OWNER)
            assertIs<CreateResult.Failure>(ownerResult)
            assertTrue(server.writes().any { it.method == "POST" && it.path == "/athlete/$OWNER/folders" })

            // Held on a verification-only read: the athlete stays locked until verification ends.
            intervals.releaseVerify = CompletableDeferred()
            intervals.releasePut!!.complete(Unit)
            intervals.verifyStarted.await()
            val sentInVerification = server.requests.size
            assertEquals(AcceptResult.Busy, accept.accept(suggestion(), context))
            assertEquals(sentInVerification, server.requests.size)
            assertTrue(COACHED in session.writes.inFlight.value)
            holder.state.first { it.writing }

            intervals.releaseVerify!!.complete(Unit)
            val done = first.await()
            assertIs<AcceptResult.Success>(done, "$done")
            assertTrue(COACHED !in session.writes.inFlight.value)
            holder.state.first { !it.writing }
        }

    @Test
    fun `AC 101 an Accept while a create for the athlete is in flight is Busy, sends nothing and both holders show writing`() =
        runTest {
            Intervals()
            val folderPostStarted = CompletableDeferred<Unit>()
            val releaseFolderPost = CompletableDeferred<Unit>()
            server.on(HttpMethod.Post, "/athlete/$OWNER/folders") {
                folderPostStarted.complete(Unit)
                releaseFolderPost.await()
                respondJson("""{"error":"rejected"}""", HttpStatusCode.UnprocessableEntity)
            }
            val accept = service(services(StandardTestDispatcher(testScheduler)))
            val writer = PlanWriter(session, VerificationRunner(session))
            val suggestions =
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        AnalysisService(session),
                        accept,
                        ThresholdWriter(session),
                        testPlanDetailsWriter(session),
                        RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                    ),
                    backgroundScope,
                    DesktopAcceptPolicy,
                    com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                )
            val generator =
                SharedGeneratorHolder(
                    com.runningcoach.ui.AppGeneratorSession(session, { com.runningcoach.ui.loadErrorText(it, session) }, {}),
                    writer,
                    backgroundScope,
                    StandardTestDispatcher(testScheduler),
                    planDetailsWriter = testPlanDetailsWriter(session),
                )
            val plan = PlanFixtures.plan(PlanFixtures.request(method), 1.2)

            val create = async { writer.create(plan, CreateMode.CREATE_ONLY) }
            folderPostStarted.await()
            val sentBefore = server.requests.size

            assertEquals(AcceptResult.Busy, accept.accept(suggestion(), context))
            assertEquals(sentBefore, server.requests.size)
            assertEquals(setOf(COACHED), session.writes.inFlight.value)
            suggestions.state.first { it.writing }
            generator.state.first { it.writing }

            releaseFolderPost.complete(Unit)
            assertIs<CreateResult.Failure>(create.await())
            assertEquals(emptySet(), session.writes.inFlight.value)
            suggestions.state.first { !it.writing }
            generator.state.first { !it.writing }
        }

    @Test
    fun `a folder changed by another client since the analysis is not overwritten`() =
        runTest {
            val intervals = Intervals()
            val accept = service()

            intervals.workoutName = "Edited elsewhere"
            assertEquals(AcceptResult.Stale, accept.accept(suggestion(), context))
            intervals.workoutName = derivedTitle
            intervals.workoutDay = WORKOUT_DAY + 1
            assertEquals(AcceptResult.Stale, accept.accept(suggestion(), context))
            intervals.workoutDay = WORKOUT_DAY
            intervals.description = "Added a note"
            assertEquals(AcceptResult.Stale, accept.accept(suggestion(), context))
            intervals.description = null
            intervals.otherWorkout = true
            assertEquals(AcceptResult.Stale, accept.accept(suggestion(), context))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `athlete settings changed since the analysis make the accept stale, a rejected fingerprint does not`() =
        runTest {
            Intervals()
            val accept = service()
            val prefs = session.services.prefs

            prefs.update { it.copy(athletes = mapOf(COACHED to AthleteSettings(volumeCeilingMeters = CHANGED_CEILING_M))) }
            assertEquals(AcceptResult.Stale, accept.accept(suggestion(), context))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            prefs.update { it.copy(athletes = mapOf(COACHED to AthleteSettings(rejectedFingerprints = setOf("other")))) }
            assertIs<AcceptResult.Success>(accept.accept(suggestion(), context))
        }

    @Test
    fun `accepting sends the suggestion's edited description as it stands, notes included`() =
        runTest {
            val notes = "Keep the heart rate under 150.\n\n- Easy 30m 9:00/mi-10:00/mi Pace\n\nFinish relaxed."
            Intervals().apply { description = notes }
            val edit =
                suggestion().copy(
                    before = WorkoutSnapshot(derivedTitle, null, notes),
                    after = WorkoutSnapshot(derivedTitle, null, notes.replace("30m", "25m")),
                )

            service().accept(edit, context.copy(analysedWorkouts = analysed(description = notes)))

            val put = server.requests.first { it.method == "PUT" && it.path == "/athlete/$OWNER/workouts/$WORKOUT_ID" }
            val body = Json.parseToJsonElement(put.body).jsonObject
            assertEquals(checkNotNull(edit.after).text, body["description"]!!.jsonPrimitive.content)
        }

    @Test
    fun `accepting an edit on a folder with no plan record puts that one workout, its other description lines untouched`() =
        runTest {
            val lines =
                listOf("Easy aerobic run  ", "", "Notes:\tstay relaxed ", "- Bring water", "", "- Easy 30m 9:00/mi-10:00/mi Pace", "")
            val description = lines.joinToString("\n")
            Intervals().apply {
                this.description = description
                otherWorkout = true
                otherWorkoutDay = WORKOUT_DAY + 1
            }
            val edit =
                suggestion().copy(
                    before = WorkoutSnapshot(derivedTitle, null, description),
                    after = WorkoutSnapshot(derivedTitle, null, description.replace("30m", "25m")),
                )
            val other = PlanWorkout(OTHER_WORKOUT_ID, FOLDER_ID, WORKOUT_DAY + 1, "Easy", null, null)

            val result =
                service().accept(
                    edit,
                    context.copy(expectedWorkoutCount = 2, analysedWorkouts = analysed(description = description) + other),
                )

            assertTrue(PreferencesStore(dir.resolve("preferences.json")).load().plans.isEmpty())
            assertIs<AcceptResult.Success>(result, "$result")
            val workoutPuts = server.writes().filter { it.method == "PUT" && "/workouts" in it.path }
            assertEquals(listOf("/athlete/$OWNER/workouts/$WORKOUT_ID"), workoutPuts.map { it.path })
            val body = Json.parseToJsonElement(workoutPuts.single().body).jsonObject
            assertEquals(derivedTitle, body["name"]!!.jsonPrimitive.content)
            val written = body["description"]!!.jsonPrimitive.content.split("\n")
            assertEquals(lines.size, written.size)
            assertEquals(lines.filterNot { "30m" in it }, written.filterNot { "25m" in it })
        }

    @Test
    fun `a read failing after the writes is a failure listing what was written, restoring nothing`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val intervals = Intervals().apply { releaseEventPut = release }

            // The reads before the event PUT are answered; every later one fails.
            val pending = async { service().accept(suggestion(), context) }
            intervals.eventPutStarted.await()
            intervals.failEvents = true
            release.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertEquals(
                listOf(
                    WrittenObject(WrittenObject.WORKOUT, WORKOUT_ID.toString()),
                    WrittenObject(WrittenObject.EVENT, EVENT_ID.toString()),
                ),
                result.written,
            )
            assertEquals(2, server.writes().size, "${server.writes()}")
        }

    @Test
    fun `move AC 152 a read failing after the writes still drops the written workout's deviations, and keeps the others`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val intervals = Intervals().apply { releaseEventPut = release }
            val edited = AcceptedDeviationRecord(WORKOUT_ID, workoutDate.toString(), "Back-to-back hard days", null, "Club night")
            val other = AcceptedDeviationRecord(OTHER_WORKOUT_ID, workoutDate.toString(), "Limited day", null, "Short day")
            val record = PlanRecord(FOLDER_ID, OWNER, COACHED, MethodId.DANIELS.name, acceptedDeviations = listOf(edited, other))
            val store = PreferencesStore(dir.resolve("preferences.json"))
            store.update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            // The reads before the event PUT are answered; every later one fails, so the edit is written but unverified.
            val pending = async { service().accept(suggestion(), context.copy(analysedRecord = record)) }
            intervals.eventPutStarted.await()
            intervals.failEvents = true
            release.complete(Unit)
            val result = assertIs<AcceptResult.Failure>(pending.await())

            assertEquals("GET /athlete/$COACHED/events", result.failedCall)
            assertTrue(!result.message.endsWith(AcceptService.DEVIATIONS_NOT_DROPPED), result.message)
            assertEquals(
                listOf(other),
                store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .acceptedDeviations,
            )
        }

    @Test
    fun `a workout PUT answered with an unreadable success body is listed as written and nothing follows it`() =
        runTest {
            Intervals().apply { unreadablePut = true }

            val result = assertIs<AcceptResult.Failure>(service().accept(suggestion(), context))

            assertEquals("PUT /athlete/$OWNER/workouts/$WORKOUT_ID", result.failedCall)
            assertEquals(listOf(WrittenObject(WrittenObject.WORKOUT, WORKOUT_ID.toString())), result.written)
            assertTrue(server.writes().none { it.path.endsWith("/training-plan") }, "${server.writes()}")
        }

    @Test
    fun `AC 104 an undated or past-dated accept is not writable and sends no write`() =
        runTest {
            Intervals()
            val accept = service()

            listOf(null, today.minusDays(1)).forEach { date ->
                val result = accept.accept(suggestion().copy(targetDate = date?.toKotlinLocalDate()), context)

                assertEquals(AcceptResult.NotWritable(AcceptService.PAST_WORKOUT_REASON), result, "date $date")
            }
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 104 an accept dated today is still written`() =
        runTest {
            val day = FOLDER_START.until(today).days
            Intervals(workoutDay = day)

            val result =
                service().accept(suggestion().copy(targetDate = today.toKotlinLocalDate()), context.copy(analysedWorkouts = analysed(day)))

            assertTrue(result is AcceptResult.Success || result is AcceptResult.VerificationFailed, "$result")
            assertTrue(server.writes().any { it.method == "PUT" && it.path == "/athlete/$OWNER/workouts/$WORKOUT_ID" })
        }

    @Test
    fun `AC 102 the accept result lists the workout and its calendar event`() =
        runTest {
            Intervals()

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(), context))

            assertEquals(
                listOf(
                    WrittenObject(WrittenObject.WORKOUT, WORKOUT_ID.toString()),
                    WrittenObject(WrittenObject.EVENT, EVENT_ID.toString()),
                ),
                result.written,
            )
            assertTrue(result.report.passed, "${result.report}")
        }

    @Test
    fun `AC 103 a failing read-back check is verification-failed by name with no write after the verification GETs`() =
        runTest {
            Intervals()
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = OWNER, athleteId = COACHED, method = MethodId.DANIELS.name)
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result =
                assertIs<AcceptResult.VerificationFailed>(
                    service().accept(suggestion(name = "Not the derived title"), context.copy(analysedRecord = record)),
                )

            assertTrue(CheckNames.TITLE in result.failingChecks, "${result.failingChecks}")
            assertEquals(result.report.failing.map { it.name }, result.failingChecks)
            assertEquals(2, result.written.size)
            assertEquals(
                listOf("PUT" to "/athlete/$OWNER/workouts/$WORKOUT_ID", "PUT" to "/athlete/$COACHED/events/$EVENT_ID"),
                server.writes().map { it.method to it.path },
            )
            val afterWrites = server.requests.drop(indexOf("PUT", "/athlete/$COACHED/events/$EVENT_ID") + 1)
            assertTrue(afterWrites.any { it.path == "/athlete/$OWNER/folders" }, "$afterWrites")
            assertTrue(afterWrites.all { it.method == "GET" }, "$afterWrites")
        }

    @Test
    fun `AC 3 a record-less folder of outside-builder steps reports its title and pace differences as INFO, never FAIL`() =
        runTest {
            val result = assertIs<AcceptResult.Success>(acceptRenamedOnExternalDoc())

            val info =
                result.report.checks
                    .filter { it.status == CheckStatus.INFO }
                    .map { it.name }
            assertEquals(listOf(CheckNames.TITLE, CheckNames.PACE_TARGET), info)
            assertTrue(result.report.checks.none { it.status == CheckStatus.FAIL }, "${result.report}")
        }

    @Test
    fun `AC 3 a record-less folder labelled as the app writes it is still external, its title difference INFO, never FAIL`() =
        runTest {
            Intervals()
            assertTrue(WorkoutClassifier.isFullyLabelled(analysed()))

            val result = assertIs<AcceptResult.Success>(service().accept(suggestion(name = "Not the derived title"), context))

            assertEquals(
                CheckStatus.INFO,
                result.report.checks
                    .single { it.name == CheckNames.TITLE }
                    .status,
            )
            assertTrue(result.report.checks.none { it.status == CheckStatus.FAIL }, "${result.report}")
        }

    @Test
    fun `AC 3 the same unlabelled folder with an app-written plan record still fails its title and pace checks`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = OWNER, athleteId = COACHED, method = MethodId.DANIELS.name)
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.VerificationFailed>(acceptRenamedOnExternalDoc(record))

            assertEquals(listOf(CheckNames.TITLE, CheckNames.PACE_TARGET), result.failingChecks)
            assertTrue(result.report.checks.none { it.status == CheckStatus.INFO }, "${result.report}")
        }

    @Test
    fun `AC 3 the same folder with a chosen method's external record still reports its title and pace differences as INFO`() =
        runTest {
            val record =
                PlanRecord(
                    folderId = FOLDER_ID,
                    ownerId = OWNER,
                    athleteId = COACHED,
                    method = MethodId.DANIELS.name,
                    origin = PlanOrigin.EXTERNAL,
                )
            PreferencesStore(dir.resolve("preferences.json")).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }

            val result = assertIs<AcceptResult.Success>(acceptRenamedOnExternalDoc(record))

            val info =
                result.report.checks
                    .filter { it.status == CheckStatus.INFO }
                    .map { it.name }
            assertEquals(listOf(CheckNames.TITLE, CheckNames.PACE_TARGET), info)
            assertTrue(result.report.checks.none { it.status == CheckStatus.FAIL }, "${result.report}")
        }

    /**
     * A [label]led step of [sec] at [fast]-[slow] seconds per mile, as intervals.icu reports a paced step: its time and the
     * distance it derives at the band's middle pace.
     */
    private fun pacedStep(
        label: String,
        fast: Double = EASY_FAST,
        slow: Double = EASY_SLOW,
        sec: Double = EASY_SEC,
    ) = StepDto(
        text = label,
        distance = sec / ((fast + slow) / 2 / METERS_PER_MILE),
        duration = sec,
        pace = PaceTargetDto(fast, slow, "secs/mi"),
    )

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val FOLDER_ID = 300L
        const val OTHER_FOLDER_ID = 301L
        const val WORKOUT_ID = 3000L
        const val OTHER_WORKOUT_ID = 3001L
        const val CHANGED_CEILING_M = 40000.0
        const val EVENT_ID = 9000L
        const val WORKOUT_DAY = 3
        const val EASY_SEC = 1800.0
        const val EASY_FAST = 540.0
        const val EASY_SLOW = 600.0
        const val LIMITED_CAP_SEC = 1200
        const val MAX_ATTEMPTS = 5
        const val LATER_MONDAY = "2027-03-08"
        val FOLDER_START = PlanFixtures.TODAY.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    }
}
