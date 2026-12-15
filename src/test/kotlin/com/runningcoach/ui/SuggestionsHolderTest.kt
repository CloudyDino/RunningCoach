package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.DesktopPlanDetailsRecovery
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DesktopPreferencesAccess
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.ZonePoint
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatPace
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.testing.weekCards
import com.runningcoach.testing.weekEditIds
import com.runningcoach.testing.weekEdits
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.toJavaDayOfWeek
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What accepting [this] stores as the plan's goal, if it is a goal card with a goal to move. */
private val Suggestion.goalUpdate: GoalUpdate? get() = (action as? SuggestionAction.StoreGoal)?.update

class SuggestionsHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val folderStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))
    private val prefsFile by lazy { dir.resolve("preferences.json") }
    private var workoutsJson = "[]"
    private var activitiesJson = "[]"
    private var eventsJson = "[]"
    private var appliedPlanId: Long? = FOLDER_ID
    private var failPlanRead = false
    private var athleteJson = """{"id":"$ATHLETE"}"""
    private var folderJson =
        """{"id":$FOLDER_ID,"athlete_id":"$ATHLETE","name":"Spring block",""" +
            """"start_date_local":"${folderStart}T00:00:00"}"""

    init {
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/training-plan") {
            if (failPlanRead) {
                respondJson("{}", HttpStatusCode.BadRequest)
            } else {
                // Applied from its folder Monday, as intervals.icu reports a plan the app applied.
                respondJson("""{"training_plan_id":$appliedPlanId,"training_plan_start_date":"$folderStart","timezone":"UTC"}""")
            }
        }
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { respondJson("[$folderJson]") }
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/workouts") { respondJson(workoutsJson) }
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/activities") { request ->
            // Each read gets the activities of the dates it asks for, as intervals.icu answers.
            val range = LocalDate.parse(request.url.parameters["oldest"])..LocalDate.parse(request.url.parameters["newest"])
            val inRange =
                Json.parseToJsonElement(activitiesJson).jsonArray.filter {
                    LocalDate.parse(
                        it.jsonObject
                            .getValue("start_date_local")
                            .jsonPrimitive.content
                            .take(10),
                    ) in range
                }
            respondJson(JsonArray(inRange).toString())
        }
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/events") { respondJson(eventsJson) }
        server.on(HttpMethod.Get, "/athlete/$ATHLETE") { respondJson(athleteJson) }
        // An injury score this morning makes the engine ask for an injury report.
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/wellness", body = """[{"id":"$today","injury":$INJURY_SCORE}]""")
    }

    /** A new desktop session on [prefsFile], as after an app restart. */
    private fun TestScope.desktopSession(athletes: List<String> = listOf(ATHLETE)): AthleteSession {
        val io = StandardTestDispatcher(testScheduler)
        val services = AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(prefsFile), clock, {}, {}, io)
        return AthleteSession(testClient(server), ATHLETE, athletes, services).also { lastSession = it }
    }

    /** A new holder on the desktop session, optionally decorating only the analysed card list. */
    private fun TestScope.holder(
        athletes: List<String> = listOf(ATHLETE),
        decorate: suspend (AnalysisContext) -> AnalysisContext = { it },
    ): SuggestionsHolder {
        val session = desktopSession(athletes)
        val desktop =
            DesktopSuggestionsSession(
                session,
                AnalysisService(session),
                AcceptService(session, VerificationRunner(session)),
                ThresholdWriter(session),
                testPlanDetailsWriter(session),
                RevisionService(session, PlanWriter(session, VerificationRunner(session))),
            )
        val reviewed =
            object : SuggestionsSession by desktop {
                override suspend fun analyse(
                    folderId: Long?,
                    method: MethodId?,
                ): AnalysisContext = decorate(desktop.analyse(folderId, method))
            }
        return SuggestionsHolder(reviewed, backgroundScope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
    }

    private lateinit var lastSession: AthleteSession

    @Test
    fun `desktop Suggestions logs unexpected load failure class only`() =
        runTest {
            val logs = mutableListOf<String>()
            val services =
                AppServices(
                    { server.engine },
                    InMemorySecretStore(),
                    PreferencesStore(dir.resolve("load-log.json")),
                    clock,
                    {},
                    { logs += it },
                    StandardTestDispatcher(testScheduler),
                )
            val session = AthleteSession(testClient(server), ATHLETE, listOf(ATHLETE), services)
            val desktop =
                DesktopSuggestionsSession(
                    session,
                    AnalysisService(session),
                    AcceptService(session, VerificationRunner(session)),
                    ThresholdWriter(session),
                    testPlanDetailsWriter(session),
                    RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                )
            val failing =
                object : SuggestionsSession by desktop {
                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ): AnalysisContext = throw IllegalStateException("private load detail")
                }
            val holder = SuggestionsHolder(failing, backgroundScope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)

            holder.analyse().join()

            assertEquals(LOAD_FAILED, holder.state.value.error)
            assertEquals(listOf("Load failed: IllegalStateException"), logs)
            session.close()
        }

    /** Plan workout [WORKOUT_ID]'s one calendar event, linked to it and holding its text as [workoutsJson] lists it. */
    private fun workoutEventJson(): String {
        val workout =
            Json
                .parseToJsonElement(workoutsJson)
                .jsonArray
                .single { it.jsonObject["id"]?.jsonPrimitive?.content == "$WORKOUT_ID" }
                .jsonObject
        val date =
            folderStart.plusDays(
                workout
                    .getValue("day")
                    .jsonPrimitive.content
                    .toLong(),
            )
        val event =
            mapOf(
                "id" to JsonPrimitive(EVENT_ID),
                "category" to JsonPrimitive("WORKOUT"),
                "start_date_local" to JsonPrimitive("${date}T00:00:00"),
                "name" to workout.getValue("name"),
                "description" to workout.getValue("description"),
                "plan_folder_id" to JsonPrimitive(FOLDER_ID),
                "plan_workout_id" to JsonPrimitive(WORKOUT_ID),
            )
        return JsonArray(listOf(JsonObject(event))).toString()
    }

    /** Serves [workoutEventJson] and applies each PUT of that event to what later reads serve, as intervals.icu does. */
    private fun serveWorkoutEvent() {
        eventsJson = workoutEventJson()
        server.on(HttpMethod.Put, "/athlete/$ATHLETE/events/$EVENT_ID") { request ->
            eventsJson = withLastPut(eventsJson, EVENT_ID, request.bodyText())
            respondJson(
                Json
                    .parseToJsonElement(eventsJson)
                    .jsonArray
                    .single()
                    .toString(),
            )
        }
    }

    /**
     * Applies each PUT of workout [WORKOUT_ID] to what later reads of [workoutsJson] serve, as intervals.icu does: its steps
     * rebuilt from the description written.
     */
    private fun routeWorkoutPut() =
        server.on(HttpMethod.Put, "/athlete/$ATHLETE/workouts/$WORKOUT_ID") { request ->
            val body = request.bodyText()
            workoutsJson = withLastPut(workoutsJson, WORKOUT_ID, body)
            val sent =
                Json
                    .parseToJsonElement(body)
                    .jsonObject["description"]
                    ?.jsonPrimitive
                    ?.content
            if (sent != null) {
                val steps = IntervalsJson.encodeToJsonElement(WorkoutDocDto.serializer(), IcuText.docDto(sent))
                workoutsJson =
                    JsonArray(
                        Json.parseToJsonElement(workoutsJson).jsonArray.map {
                            val own = it.jsonObject["id"]?.jsonPrimitive?.content == "$WORKOUT_ID"
                            if (own) JsonObject(it.jsonObject + ("workout_doc" to steps)) else it
                        },
                    ).toString()
            }
            respondJson("""{"id":$WORKOUT_ID}""")
        }

    /** The JSON array [listed] with the object [id] holding every field the request body sent. */
    private fun withLastPut(
        listed: String,
        id: Long,
        body: String,
    ): String {
        val sent = Json.parseToJsonElement(body).jsonObject
        return JsonArray(
            Json.parseToJsonElement(listed).jsonArray.map {
                if (it.jsonObject["id"]?.jsonPrimitive?.content == "$id") JsonObject(it.jsonObject + sent) else it
            },
        ).toString()
    }

    @Test
    fun `AC 95 analysis with rule-triggering fixtures yields suggestions and sends no write`() =
        runTest {
            val holder = holder()

            holder.analyse().join()

            val context = assertNotNull(holder.state.value.context, "${holder.state.value}")
            assertTrue(context.suggestions.isNotEmpty())
            assertEquals(RuleIds.INJURY_CONFIRM, context.suggestions.first().ruleId)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `AC 148 analysis keeps ordinary calendar reads narrow and fetches old injury markers by category`() =
        runTest {
            val holder = holder()

            holder.analyse().join()

            assertNotNull(holder.state.value.context, "${holder.state.value}")
            val reads = server.requests.filter { it.path == "/athlete/$ATHLETE/events" }
            assertEquals(
                2,
                reads.size,
            )
            val ordinary = reads.single { it.query["category"] == null }
            assertEquals(today.minusDays(28 + EventSpans.READ_LOOKBACK_DAYS).toString(), ordinary.query["oldest"])
            assertEquals(today.plusDays(366).toString(), ordinary.query["newest"])
            val reports = reads.single { it.query["category"] == "INJURED,SICK" }
            assertEquals(today.minusDays(InjuryCalendarReport.MAX_REPORT_AGE_DAYS).toString(), reports.query["oldest"])
            assertEquals(today.toString(), reports.query["newest"])
        }

    @Test
    fun `§0e AC 97 the injury date picker offers no date after today, and a resolve date none before the injury began`() =
        runTest {
            val holder = holder()
            holder.analyse().join()
            assertNotNull(holder.state.value.context, "${holder.state.value}")
            assertNull(
                holder.state.value.context
                    ?.activeInjury,
            )

            assertTrue(injuryDateSelectable(today.toKotlinLocalDate(), today.toKotlinLocalDate(), null))
            assertTrue(injuryDateSelectable(today.minusYears(1).toKotlinLocalDate(), today.toKotlinLocalDate(), null))
            assertFalse(injuryDateSelectable(today.plusDays(1).toKotlinLocalDate(), today.toKotlinLocalDate(), null))

            val began = today.minusDays(5)
            PreferencesStore(prefsFile).update {
                it.copy(
                    athletes =
                        mapOf(
                            ATHLETE to AthleteSettings(injuryReports = listOf(InjuryReportRecord(began.toString(), "sore calf"))),
                        ),
                )
            }
            holder.analyse().join()
            assertEquals(
                began,
                holder.state.value.context
                    ?.activeInjury
                    ?.startDate
                    ?.toJavaLocalDate(),
                "${holder.state.value}",
            )
            assertTrue(injuryDateSelectable(began.toKotlinLocalDate(), today.toKotlinLocalDate(), began.toKotlinLocalDate()))
            assertTrue(injuryDateSelectable(today.toKotlinLocalDate(), today.toKotlinLocalDate(), began.toKotlinLocalDate()))
            assertFalse(injuryDateSelectable(began.minusDays(1).toKotlinLocalDate(), today.toKotlinLocalDate(), began.toKotlinLocalDate()))
            assertFalse(injuryDateSelectable(today.plusDays(1).toKotlinLocalDate(), today.toKotlinLocalDate(), began.toKotlinLocalDate()))
        }

    @Test
    fun `desktop Suggestions load errors use the account credential and coached athlete ids`() =
        runTest {
            val services = AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(prefsFile), clock, {}, {})
            val client = IntervalsClient(server.engine, ApiCredentials("oauth-token", oauth = true), IntervalsClient.BASE_URL, {}, {})
            val session =
                AthleteSession(
                    client,
                    ATHLETE,
                    listOf(ATHLETE, OTHER_ATHLETE),
                    services,
                    athleteName = { if (it == OTHER_ATHLETE) "Synthetic Runner" else "Coach" },
                )
            val graph = SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery))
            val desktop =
                DesktopSuggestionsSession(
                    session,
                    graph.analysis,
                    graph.accept,
                    graph.threshold,
                    graph.planDetails,
                    graph.revisions,
                )
            val coached = IntervalsApiException("GET", "/athlete/$OTHER_ATHLETE/events", 403, "private response")
            val owner = IntervalsApiException("GET", "/athlete/$ATHLETE/events", 403, "private response")

            assertTrue(loadErrorText(coached, desktop).contains("Synthetic Runner hasn't allowed apps"))
            assertFalse(loadErrorText(owner, desktop).contains("Coach hasn't allowed apps"))
            session.close()
        }

    @Test
    fun `desktop rejection refuses a selection change before the preferences transform`() =
        runTest {
            val store = PreferencesStore(dir.resolve("reject-epoch.json"))
            lateinit var session: AthleteSession
            val base = DesktopPreferencesAccess(store, Dispatchers.Unconfined)
            val switchingPreferences =
                object : PreferencesAccess by base {
                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
                        session.select(ATHLETE)
                        return base.update(transform)
                    }
                }
            val services =
                AppServices(
                    { server.engine },
                    InMemorySecretStore(),
                    store,
                    clock,
                    {},
                    {},
                    ioDispatcher = Dispatchers.Unconfined,
                    preferences = switchingPreferences,
                )
            session = AthleteSession(testClient(server), ATHLETE, listOf(ATHLETE, OTHER_ATHLETE), services)
            session.select(OTHER_ATHLETE)
            val graph = SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery))
            val suggestions =
                DesktopSuggestionsSession(
                    session,
                    graph.analysis,
                    graph.accept,
                    graph.threshold,
                    graph.planDetails,
                    graph.revisions,
                )

            var refused = false
            try {
                suggestions.reject(OTHER_ATHLETE, "reviewed", session.selectionEpoch)
            } catch (_: IllegalArgumentException) {
                refused = true
            }
            assertTrue(refused)
            assertTrue(
                store
                    .load()
                    .athletes[OTHER_ATHLETE]
                    ?.rejectedFingerprints
                    .orEmpty()
                    .isEmpty(),
            )
            session.close()
        }

    @Test
    fun `AC 96 a rejected fingerprint is stored and a new store and holder on the same file omit it`() =
        runTest {
            val first = holder()
            first.analyse().join()
            val rejected = checkNotNull(first.state.value.context).suggestions.first()

            first.reject(rejected).join()

            assertTrue(
                first.state.value.context!!
                    .suggestions
                    .none { it.fingerprint == rejected.fingerprint },
            )
            val stored =
                PreferencesStore(prefsFile)
                    .load()
                    .athletes[ATHLETE]
                    ?.rejectedFingerprints
                    .orEmpty()
            assertTrue(rejected.fingerprint in stored, "$stored")

            val second = holder()
            second.analyse().join()
            val again = assertNotNull(second.state.value.context, "${second.state.value}")
            assertTrue(again.suggestions.none { it.fingerprint == rejected.fingerprint }, "${again.suggestions}")
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `AC 104 accepting a suggestion whose workout is dated before today is not writable and sends no write`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val yesterday =
                Suggestion(
                    ruleId = RuleIds.rule(1),
                    reason = "Week over the ceiling.",
                    citation = "Daniels' Running Formula ch. 4",
                    targetWorkoutId = WORKOUT_ID,
                    targetDate = today.minusDays(1).toKotlinLocalDate(),
                    groupId = null,
                    writable = true,
                    before = WorkoutSnapshot("Easy 5.0 mi", null, "- Easy 50m"),
                    after = WorkoutSnapshot("Easy 4.0 mi", null, "- Easy 40m"),
                    currentValue = null,
                    proposedValue = null,
                    fingerprint = "yesterday",
                )
            val holder = holder(decorate = { it.copy(suggestions = it.suggestions + yesterday) })
            holder.analyse().join()
            assertNotNull(
                holder.state.value.context
                    ?.accept,
                "${holder.state.value}",
            )

            holder.accept(yesterday).join()

            val result = assertIs<AcceptResult.NotWritable>(holder.state.value.result, "${holder.state.value}")
            assertEquals(AcceptService.PAST_WORKOUT_REASON, result.reason)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    private val recentRace = ManualRaceRecord(today.minusDays(RACE_DAYS_AGO).toString(), RACE_M, RACE_SEC)
    private val olderSlowerRace = ManualRaceRecord(today.minusDays(OLDER_RACE_DAYS_AGO).toString(), RACE_M, SLOWER_RACE_SEC)

    private fun vdotOf(race: ManualRaceRecord): Double =
        AnchorSelector.anchorVdot(
            checkNotNull(
                AnchorSelector
                    .candidates(
                        emptyList(),
                        emptySet(),
                        listOf(DtoMapping.manualRace(race)),
                        today.toKotlinLocalDate(),
                    ).singleOrNull(),
            ),
        )

    private fun paceJson(band: PaceBand) = """"pace":{"start":${band.fastSecPerMi},"end":${band.slowSecPerMi},"units":"secs/mi"}"""

    private suspend fun TestScope.analysedOverCeiling(
        races: List<ManualRaceRecord> = emptyList(),
        pacedBy: ManualRaceRecord = recentRace,
        quality: Pair<String, PaceBand>? = null,
    ): AnalysisContext {
        val holder = overCeilingHolder(races, pacedBy, quality)
        return assertNotNull(holder.state.value.context, "${holder.state.value}")
    }

    /**
     * A holder that analysed one week with an easy run and a long run paced at [pacedBy]'s E band, over the ceiling, with a Daniels record asking for an earlier start, and [races] stored as the athlete's
     * results. [quality] adds a run of one step with that label and pace. The shared block carries [override], and the
     * record carries [peakCeiling].
     */
    private suspend fun TestScope.overCeilingHolder(
        races: List<ManualRaceRecord> = emptyList(),
        pacedBy: ManualRaceRecord = recentRace,
        quality: Pair<String, PaceBand>? = null,
        override: Double? = CEILING_M,
        peakCeiling: Double? = null,
    ): SuggestionsHolder {
        val pace = paceJson(DanielsMethod().bands(vdotOf(pacedBy)).e)

        // Each description is the one step line the workout_doc was parsed from.
        fun km(metres: Double) = "${formatDecimal(metres / METERS_PER_KM)}km"

        val qualityRun =
            quality?.let { (label, band) ->
                """,{"id":$THRESHOLD_ID,"folder_id":$FOLDER_ID,"day":4,"name":"Session","description":"- $label ${km(THRESHOLD_M)}",""" +
                    """"workout_doc":{"steps":[{"text":"$label","distance":$THRESHOLD_M,${paceJson(band)}}]}}"""
            }
        workoutsJson =
            """[{"id":$EASY_ID,"folder_id":$FOLDER_ID,"day":5,"name":"Easy run","description":"- Easy ${km(EASY_RUN_M)}",""" +
            """"workout_doc":{"steps":[{"text":"Easy","distance":$EASY_RUN_M,$pace}]}},""" +
            """{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":6,"name":"Long run","description":"- Long ${km(LONG_RUN_M)}",""" +
            """"workout_doc":{"steps":[{"text":"Long","distance":$LONG_RUN_M,$pace}]}}""" +
            qualityRun.orEmpty() + "]"
        val record =
            PlanRecord(
                folderId = FOLDER_ID,
                ownerId = ATHLETE,
                athleteId = ATHLETE,
                method = MethodId.DANIELS.name,
                requestedStartDate = folderStart.minusWeeks(1).toString(),
                peakCeiling = peakCeiling,
            )
        val sharedRecord =
            record.copy(
                volumeCeilingMeters = override,
                volumeCeilingMetersConfigured = override != null,
            )
        val encodedDescription = JsonPrimitive(PlanDetailsBlock.descriptionFor(sharedRecord, null)).toString()
        folderJson =
            """{"id":$FOLDER_ID,"athlete_id":"$ATHLETE","name":"Spring block","start_date_local":"${folderStart}T00:00:00","description":$encodedDescription}"""
        PreferencesStore(prefsFile).update {
            it.copy(
                plans = mapOf(FOLDER_ID.toString() to sharedRecord),
                athletes =
                    mapOf(
                        ATHLETE to
                            AthleteSettings(
                                manualRaceResults = races,
                            ),
                    ),
            )
        }
        val holder = holder()
        holder.analyse().join()
        return holder
    }

    @Test
    fun `AC 147 with no stored override the applied plan's stored peak ceiling holds rule 1`() =
        runTest {
            val withOverride = analysedOverCeilingRule1(CEILING_M, peakCeiling = null)
            val withPeak = analysedOverCeilingRule1(null, peakCeiling = CEILING_M)

            assertEquals(listOf(EASY_ID), withPeak.weekEditIds())
            assertEquals(withOverride.map { it.reason }, withPeak.map { it.reason })
        }

    @Test
    fun `AC 80 rule 1 never holds the applied plan to the athlete's highest past week`() =
        runTest {
            // 4 completed weeks of 22 km, below the plan's 24 km week, with a 16 km longest run.
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))
            activitiesJson =
                (1L..4L)
                    .flatMap { w ->
                        listOf(16000 to 0L, 6000 to 2L).map { (metres, day) ->
                            """{"id":"h$w$day","start_date_local":"${monday.minusWeeks(w).plusDays(day)}T07:00:00","type":"Run",""" +
                                """"distance":$metres,"moving_time":${metres / 3}}"""
                        }
                    }.joinToString(",", "[", "]")

            assertEquals(emptyList(), analysedOverCeilingRule1(null, peakCeiling = null).map { it.reason })
        }

    @Test
    fun `AC 147 a plan that is not applied is held to no ceiling, whatever peak its record stores`() =
        runTest {
            val applied = analysedOverCeilingRule1(null, peakCeiling = CEILING_M)
            appliedPlanId = null
            val holder = overCeilingHolder(override = null, peakCeiling = CEILING_M)

            holder.selectFolder(FOLDER_ID).join()

            assertEquals(listOf(EASY_ID), applied.weekEditIds())
            val context = assertNotNull(holder.state.value.context, "${holder.state.value}")
            assertEquals(FOLDER_ID, context.folderId)
            assertEquals(emptyList(), context.suggestions.filter { it.ruleId == RuleIds.rule(1) }.map { it.reason })
        }

    /**
     * The athlete's history: two 10 km runs in each of the 4 completed weeks before today's but the [emptyWeek]th, and
     * three 20 km runs in each of [olderWeeks] weeks back.
     */
    private fun history(
        emptyWeek: Long? = null,
        olderWeeks: LongRange = LongRange.EMPTY,
    ) {
        val recent =
            (1L..4L).filter { it != emptyWeek }.flatMap { w ->
                listOf(0L, 2L).map { folderStart.minusWeeks(w).plusDays(it) to 10000 }
            }
        val older = olderWeeks.flatMap { w -> listOf(0L, 2L, 4L).map { folderStart.minusWeeks(w).plusDays(it) to 20000 } }
        activitiesJson =
            (recent + older).joinToString(",", "[", "]") { (day, metres) ->
                """{"id":"h$day","start_date_local":"${day}T07:00:00","type":"Run","distance":$metres,"moving_time":${metres / 3}}"""
            }
    }

    /**
     * Rule 1's week cards on the applied plan under [record]: each of [weeks] is two easy runs of that many metres, on the
     * Friday and Sunday of its week.
     */
    private suspend fun TestScope.rule1Cuts(
        record: PlanRecord,
        vararg weeks: Int,
    ): List<Suggestion> {
        workoutsJson =
            weeks
                .toList()
                .flatMapIndexed { w, metres -> listOf(4, 6).map { day -> Triple(10 * w + day, 7 * w + day, metres) } }
                .joinToString(",", "[", "]") { (id, day, metres) ->
                    """{"id":$id,"folder_id":$FOLDER_ID,"day":$day,"name":"Easy","workout_doc":{"steps":[{"text":"Easy","distance":$metres}]}}"""
                }
        PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
        val holder = holder()
        holder.analyse().join()
        val context = assertNotNull(holder.state.value.context, "${holder.state.value}")
        return context.suggestions.weekCards()
    }

    private val externalRecord =
        PlanRecord(FOLDER_ID, ATHLETE, ATHLETE, MethodId.DANIELS.name, origin = PlanOrigin.EXTERNAL)

    @Test
    fun `AC 150 after a recent injury rule 1 allows no regain-tier rise from an established volume over a year's history`() =
        runTest {
            // Established 60 km, 28 to 30 weeks back, beyond the 26-week lookback; current 20 km, its first regain tier.
            history(olderWeeks = 28L..30L)

            // 20 km, then 30 km: the next regain tier, after the 20 km level was held.
            assertEquals(emptyList(), rule1Cuts(externalRecord, 10000, 15000).map { it.reason })

            eventsJson =
                """[{"id":7,"category":"INJURED","start_date_local":"${folderStart.minusWeeks(8)}T00:00:00",""" +
                """"end_date_local":"${folderStart.minusWeeks(8).plusDays(6)}T00:00:00","name":"Calf"}]"""
            val injured = rule1Cuts(externalRecord, 10000, 15000)

            // Only the build rise is left: 20 km plus 1 mi for each of the plan's 2 weekly runs, each cut run rounded down
            // to a whole tenth of its km.
            val week1 =
                30000.0 -
                    injured.weekEdits().sumOf { 15000.0 - checkNotNull((checkNotNull(it.after.steps).single() as LeafStep).distanceM) }
            val allowed = 20000.0 + 2 * METERS_PER_MILE
            assertTrue(week1 <= allowed && week1 > allowed - ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M), "$week1")
            assertTrue("weekly level going in is 12.4 mi" in injured.first().reason, injured.first().reason)
        }

    @Test
    fun `§0b AC 32 AC 149 an INJURED calendar event begun 120 days ago and covering today drives rule 8 from the calendar`() =
        runTest {
            eventsJson =
                """[{"id":9,"category":"INJURED","start_date_local":"${today.minusDays(120)}T00:00:00",""" +
                """"end_date_local":"${today.plusDays(5)}T00:00:00","name":"Calf"}]"""

            val suggestions = analysedOverCeiling().suggestions

            // The override replaces every other rule, the injury-report prompt included.
            assertTrue(suggestions.isNotEmpty() && suggestions.all { it.ruleId == RuleIds.rule(8) }, "$suggestions")
            assertTrue(suggestions.all { it.reason.endsWith(" (from your intervals.icu calendar)") }, "$suggestions")
        }

    @Test
    fun `§0b AC 36 a SICK event that ended over 28 days ago still sets rule 0's missed days while its return window lasts`() =
        runTest {
            // A run every day for 150 days, SICK 28 Dec to 1 Feb (36 days, ending 30 days ago): a window to 9 Mar.
            activitiesJson =
                (1L..150L).joinToString(",", "[", "]") { back ->
                    val day = today.minusDays(back)
                    """{"id":"d$back","start_date_local":"${day}T07:00:00","type":"Run","distance":8000,"moving_time":2700}"""
                }
            eventsJson =
                """[{"id":10,"category":"SICK","start_date_local":"${today.minusDays(65)}T00:00:00",""" +
                """"end_date_local":"${today.minusDays(29)}T00:00:00","name":"Flu"}]"""
            // With a goal set the layoff always gives a goal card, which states the missed days.
            storeRecord(goal = GOAL_SEC)
            val holder = holder()

            holder.analyse().join()

            val context = assertNotNull(holder.state.value.context, "${holder.state.value}")
            val rule0 = context.suggestions.filter { it.ruleId == RuleIds.rule(0) }
            assertTrue(rule0.any { "(36 days, Mon 28 Dec to Mon 1 Feb)" in it.reason }, "$rule0")
        }

    @Test
    fun `availability AC 55 to 57 a span saved through the editor's service gives the next analysis a layoff, an Away or a Limited card`() =
        runTest {
            // The calendar keeps each POSTed span event as intervals.icu would, and lists it on every read after.
            val kept = mutableListOf<JsonObject>()
            server.on(HttpMethod.Post, "/athlete/$ATHLETE/events") { request ->
                val event =
                    JsonObject(
                        Json.parseToJsonElement(request.bodyText()).jsonObject + ("id" to JsonPrimitive(700 + kept.size)),
                    )
                kept += event
                eventsJson = JsonArray(kept).toString()
                respondJson("$event")
            }

            suspend fun save(
                category: AvailabilityCategory,
                first: LocalDate,
                last: LocalDate,
                availability: Availability = Availability.UNAVAILABLE,
                capSec: Int? = null,
            ) {
                val fields =
                    SpanFields(
                        category,
                        first.toKotlinLocalDate(),
                        last.toKotlinLocalDate(),
                        availability,
                        capSec,
                        category.name.lowercase().replaceFirstChar(Char::uppercase),
                        null,
                    )
                assertIs<SpanWriteResult.Saved>(AvailabilityService(lastSession).create(fields, ATHLETE, lastSession.selectionEpoch))
            }

            // AC 55: runs every day, then Sick, Unavailable over the 10 days ending 3 days ago.
            activitiesJson =
                (1L..150L).joinToString(",", "[", "]") { back ->
                    """{"id":"d$back","start_date_local":"${today.minusDays(
                        back,
                    )}T07:00:00","type":"Run","distance":8000,"moving_time":2700}"""
                }
            storeRecord(goal = GOAL_SEC)
            val holder = holder()
            save(AvailabilityCategory.SICK, today.minusDays(12), today.minusDays(3))
            holder.analyse().join()
            val layoff = "(10 days, ${formatShortDate(today.minusDays(12))} to ${formatShortDate(today.minusDays(3))})"
            assertTrue(holder.rule(0).any { layoff in it.reason }, "${holder.rule(0)}")

            // AC 56: Holiday, Unavailable over the plan's weekend workouts.
            kept.clear()
            eventsJson = "[]"
            val planned = overCeilingHolder()
            save(AvailabilityCategory.HOLIDAY, folderStart.plusDays(5), folderStart.plusDays(6))
            planned.analyse().join()
            val away = checkNotNull(planned.state.value.context).suggestions.filter { it.ruleId == RuleIds.AWAY }
            assertTrue(away.any { it.reason.startsWith("Away ") }, "$away")

            // AC 57: Injured, Limited to 30 minutes over the Saturday easy run.
            kept.clear()
            eventsJson = "[]"
            save(AvailabilityCategory.INJURED, folderStart.plusDays(5), folderStart.plusDays(5), Availability.LIMITED, 30 * 60)
            planned.analyse().join()
            val limited = checkNotNull(planned.state.value.context).suggestions.filter { it.ruleId == RuleIds.LIMITED }
            assertTrue(limited.any { it.targetWorkoutId == EASY_ID && "30 min" in it.reason }, "$limited")
        }

    private fun SuggestionsHolder.rule(n: Int): List<Suggestion> =
        checkNotNull(state.value.context).suggestions.filter {
            it.ruleId ==
                RuleIds.rule(n)
        }

    /** A run every day for 150 days but none in the [LAYOFF_DAYS] days ending 4 days ago, so rule 0 covers today. */
    private fun layoffBeforeToday() {
        activitiesJson =
            (1L..150L).filter { it !in 4L until 4L + LAYOFF_DAYS }.joinToString(",", "[", "]") { back ->
                val day = today.minusDays(back)
                """{"id":"d$back","start_date_local":"${day}T07:00:00","type":"Run","distance":8000,"moving_time":2700}"""
            }
    }

    /** Stores the applied folder's record with [goal], or none at all without [withRecord]. */
    private fun storeRecord(
        goal: Int?,
        withRecord: Boolean = true,
    ) {
        val record = PlanRecord(FOLDER_ID, ATHLETE, ATHLETE, MethodId.DANIELS.name, goalTimeSec = goal)
        PreferencesStore(prefsFile).update {
            it.copy(
                plans = if (withRecord) mapOf(FOLDER_ID.toString() to record) else emptyMap(),
                athletes = mapOf(ATHLETE to AthleteSettings(volumeCeilingMeters = CEILING_M)),
            )
        }
    }

    private fun SuggestionsHolder.goalCard(): Suggestion =
        checkNotNull(state.value.context).suggestions.single { it.ruleId == RuleIds.rule(0) && it.targetWorkoutId == null }

    private fun storedRecord(): PlanRecord? = PreferencesStore(prefsFile).load().plans[FOLDER_ID.toString()]

    private fun persistFolderDescriptionOnPut() {
        server.on(HttpMethod.Put, "/athlete/$ATHLETE/folders/$FOLDER_ID") { request ->
            folderJson =
                JsonObject(
                    Json.parseToJsonElement(folderJson).jsonObject + Json.parseToJsonElement(request.bodyText()).jsonObject,
                ).toString()
            respondJson(folderJson)
        }
    }

    @Test
    fun `accepting the goal card keeps the local goal when shared details cannot be verified`() =
        runTest {
            layoffBeforeToday()
            storeRecord(goal = GOAL_SEC)
            val holder = holder()
            holder.analyse().join()
            val card = holder.goalCard()
            assertEquals(MOVED_GOAL_SEC, card.goalUpdate?.goalSec, card.reason)
            val settings = PreferencesStore(prefsFile).load().athletes
            val analysisReads = server.requests.size.let { n -> holder.analyse().join().let { server.requests.drop(n).map { it.path } } }
            val sent = server.requests.size

            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/folders/$FOLDER_ID", HttpStatusCode.BadGateway, "{}")
            holder.accept(card).join()

            val record = assertNotNull(storedRecord())
            assertEquals(MOVED_GOAL_SEC, record.goalTimeSec)
            assertEquals(
                GoalBeforeLayoffRecord(today.minusDays(3L + LAYOFF_DAYS).toString(), GOAL_SEC, today.minusDays(4).toString()),
                record.goalBeforeLayoff,
            )
            assertEquals(
                listOf("/athlete/$ATHLETE/folders", "/athlete/$ATHLETE/folders", "/athlete/$ATHLETE/folders/$FOLDER_ID") + analysisReads,
                server.requests.drop(sent).map { it.path },
            )
            assertEquals(listOf("/athlete/$ATHLETE/folders/$FOLDER_ID"), server.writes().map { it.path })
            assertEquals(SuggestionsHolder.PLAN_DETAILS_OUTDATED, holder.state.value.planDetailsNotice)
            assertEquals(settings, PreferencesStore(prefsFile).load().athletes)
            assertNull(holder.state.value.result)
            assertNull(holder.goalCard().goalUpdate, "${holder.goalCard()}")
        }

    @Test
    fun `setting a goal synchronizes the description and preserves user text`() =
        runTest {
            storeRecord(goal = GOAL_SEC)
            folderJson =
                """{"id":$FOLDER_ID,"athlete_id":"$ATHLETE","name":"Spring block","start_date_local":"${folderStart}T00:00:00","description":"My notes","extra":42}"""
            server.on(HttpMethod.Put, "/athlete/$ATHLETE/folders/$FOLDER_ID") { request ->
                folderJson =
                    JsonObject(
                        Json.parseToJsonElement(folderJson).jsonObject + Json.parseToJsonElement(request.bodyText()).jsonObject,
                    ).toString()
                respondJson(folderJson)
            }
            val holder = holder()
            holder.analyse().join()

            val job = holder.setGoal(GOAL_SEC - 60)
            job.join()

            val sent = Json.parseToJsonElement(server.writes().single().body).jsonObject
            assertEquals(setOf("id", "name", "description"), sent.keys)
            val description = sent.getValue("description").jsonPrimitive.content
            assertTrue(description.startsWith("My notes\n"))
            assertEquals(
                GOAL_SEC - 60,
                assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, ATHLETE, ATHLETE, FOLDER_ID)).record.goalTimeSec,
            )
            assertEquals(GOAL_SEC - 60, storedRecord()?.goalTimeSec)
            assertNull(holder.state.value.planDetailsNotice)
        }

    @Test
    fun `every write the holder runs is counted in changes, and a plain read is not`() =
        runTest {
            storeRecord(goal = GOAL_SEC)
            val holder = holder()
            holder.analyse().join()
            assertEquals(0, holder.changes.value)

            holder.setGoal(GOAL_SEC - 60).join()

            assertEquals(1, holder.changes.value)

            // Reading another folder is not a write, so nothing is told of it.
            holder.selectFolder(FOLDER_ID).join()
            assertEquals(1, holder.changes.value)
        }

    @Test
    fun `failed folder put leaves the local goal and shows a notice`() =
        runTest {
            storeRecord(goal = GOAL_SEC)
            folderJson =
                """{"id":$FOLDER_ID,"athlete_id":"$ATHLETE","name":"Spring block","start_date_local":"${folderStart}T00:00:00"}"""
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/folders/$FOLDER_ID", HttpStatusCode.BadGateway, "{}")
            val holder = holder()
            holder.analyse().join()

            val job = holder.setGoal(GOAL_SEC - 60)
            job.join()

            assertEquals(GOAL_SEC - 60, storedRecord()?.goalTimeSec)
            assertEquals(1, server.writes().size)
            assertEquals(SuggestionsHolder.PLAN_DETAILS_OUTDATED, holder.state.value.planDetailsNotice)
            assertEquals(
                GOAL_SEC - 60,
                holder.state.value.context
                    ?.record
                    ?.goalTimeSec,
            )
        }

    @Test
    fun `with no goal a layoff gives no goal card, and setting a goal gives one to accept`() =
        runTest {
            layoffBeforeToday()
            storeRecord(goal = null)
            persistFolderDescriptionOnPut()
            val holder = holder()
            holder.analyse().join()
            val rule0 = checkNotNull(holder.state.value.context).suggestions.filter { it.ruleId == RuleIds.rule(0) }
            assertTrue(rule0.none { it.targetWorkoutId == null }, "$rule0")

            holder.setGoal(GOAL_SEC).join()

            assertEquals(GOAL_SEC, storedRecord()?.goalTimeSec)
            assertEquals(MOVED_GOAL_SEC, holder.goalCard().goalUpdate?.goalSec)
            assertEquals(listOf("/athlete/$ATHLETE/folders/$FOLDER_ID"), server.writes().map { it.path })
        }

    @Test
    fun `the plan view's goal can be changed at any time, with no layoff, replacing a goal a layoff moved (§0d AC 83)`() =
        runTest {
            val moved = GoalBeforeLayoffRecord(today.minusDays(20).toString(), GOAL_SEC, today.minusDays(10).toString())
            PreferencesStore(prefsFile).update {
                val record =
                    PlanRecord(FOLDER_ID, ATHLETE, ATHLETE, MethodId.DANIELS.name, goalTimeSec = MOVED_GOAL_SEC, goalBeforeLayoff = moved)
                it.copy(plans = mapOf(FOLDER_ID.toString() to record))
            }
            val holder = holder()
            holder.analyse().join()
            val context = checkNotNull(holder.state.value.context)
            assertEquals(MOVED_GOAL_SEC, context.record?.goalTimeSec)
            assertTrue(context.suggestions.none { it.ruleId == RuleIds.rule(0) }, "${context.suggestions}")

            persistFolderDescriptionOnPut()
            val job = holder.setGoal(GOAL_SEC - 60)
            job.join()

            val record = assertNotNull(storedRecord())
            assertEquals(GOAL_SEC - 60, record.goalTimeSec)
            assertNull(record.goalBeforeLayoff)
            assertEquals(
                GOAL_SEC - 60,
                holder.state.value.context
                    ?.record
                    ?.goalTimeSec,
            )
            assertEquals(listOf("/athlete/$ATHLETE/folders/$FOLDER_ID"), server.writes().map { it.path })
        }

    @Test
    fun `setting a goal on a folder the app keeps no record for stores nothing`() =
        runTest {
            layoffBeforeToday()
            storeRecord(goal = null, withRecord = false)
            val holder = holder()
            holder.analyse().join()
            assertNull(checkNotNull(holder.state.value.context).record)

            holder.setGoal(GOAL_SEC).join()

            assertEquals(emptyMap(), PreferencesStore(prefsFile).load().plans)
            assertTrue(
                checkNotNull(holder.state.value.context).suggestions.none { it.ruleId == RuleIds.rule(0) && it.targetWorkoutId == null },
            )
        }

    @Test
    fun `setting a goal on another athlete's plan is refused visibly`() =
        runTest {
            storeRecord(goal = GOAL_SEC)
            PreferencesStore(prefsFile).update { prefs ->
                val record = checkNotNull(prefs.plans[FOLDER_ID.toString()])
                prefs.copy(plans = prefs.plans + (FOLDER_ID.toString() to record.copy(athleteId = "other-athlete")))
            }
            val foreignRecord = PreferencesStore(prefsFile).load().plans.getValue(FOLDER_ID.toString())
            val holder = holder(decorate = { it.copy(record = foreignRecord) })
            holder.analyse().join()

            val job = holder.setGoal(GOAL_SEC - 60)
            job.join()
            holder.setGoal(GOAL_SEC - 60).join()

            assertEquals(GOAL_SEC, storedRecord()?.goalTimeSec)
            assertEquals(SuggestionsHolder.GOAL_OTHER_ATHLETE, holder.state.value.error)
            assertTrue(server.writes().isEmpty())
        }

    /**
     * For [athlete], a 5K race 10 days ago as the current anchor, with its intervals, and a Ride record listed before
     * the Run sport-settings record [SETTINGS_ID], as intervals.icu often lists them; each PUT to the Run record sets
     * its threshold pace (m/s), as intervals.icu stores it. Any athlete but [ATHLETE] gets its own reads, with no plan
     * applied.
     */
    private fun raceAnchorAndRunSettings(athlete: String = ATHLETE) {
        var runPace = OLD_THRESHOLD_MPS
        val records = {
            """[{"id":$RIDE_SETTINGS_ID,"types":["Ride","VirtualRide"],"threshold_pace":$RIDE_THRESHOLD_MPS},""" +
                """{"id":$SETTINGS_ID,"types":["Run","TrailRun","VirtualRun"],"threshold_pace":$runPace}]"""
        }
        val profile = { """{"id":"$athlete","sportSettings":${records()}}""" }
        val race =
            """[{"id":"r1","start_date_local":"${today.minusDays(RACE_DAYS_AGO)}T09:00:00","type":"Run","distance":$RACE_M,""" +
                """"moving_time":${RACE_SEC.toInt()},"elapsed_time":${RACE_SEC.toInt()},"race":true,"name":"Parkrun"}]"""
        if (athlete == ATHLETE) {
            activitiesJson = race
            athleteJson = profile()
        } else {
            server.onJson(HttpMethod.Get, "/athlete/$athlete/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$athlete/activities", body = race)
            server.onJson(HttpMethod.Get, "/athlete/$athlete/events", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$athlete/wellness", body = "[]")
            server.on(HttpMethod.Get, "/athlete/$athlete") { respondJson(profile()) }
        }
        server.onJson(HttpMethod.Get, "/athlete/$athlete/activities/.+", body = """[{"id":"r1","icu_intervals":[]}]""")
        server.on(HttpMethod.Get, "/athlete/$athlete/sport-settings") { respondJson(records()) }
        server.on(HttpMethod.Put, "/athlete/$athlete/sport-settings/$SETTINGS_ID") { request ->
            runPace =
                Json
                    .parseToJsonElement(request.bodyText())
                    .jsonObject["threshold_pace"]!!
                    .jsonPrimitive.content
                    .toDouble()
            if (athlete == ATHLETE) athleteJson = profile()
            respondJson("""{"id":$SETTINGS_ID,"threshold_pace":$runPace}""")
        }
    }

    private fun SuggestionsHolder.thresholdCard(): Suggestion? =
        checkNotNull(state.value.context).suggestions.singleOrNull { it.ruleId == RuleIds.THRESHOLD }

    private fun Suggestion.thresholdWrite(): SuggestionAction.WriteThreshold = assertIs<SuggestionAction.WriteThreshold>(action, "$this")

    @Test
    fun `§0d AC 88 Accept on the threshold card only asks for confirmation, and nothing is sent until it is confirmed`() =
        runTest {
            raceAnchorAndRunSettings()
            val holder = holder()
            holder.analyse().join()
            val card = assertNotNull(holder.thresholdCard())
            // The first Run record, not the Ride record listed before it (SPEC AC 89).
            assertEquals(SETTINGS_ID, card.thresholdWrite().settingsId)
            assertEquals("Parkrun", card.threshold?.anchorName)
            val sent = server.requests.size

            holder.accept(card).join()
            assertEquals(PendingThreshold(ATHLETE, card.thresholdWrite()), holder.state.value.confirming)
            holder.cancelThreshold()
            assertNull(holder.state.value.confirming)
            holder.accept(card).join()

            assertEquals(sent, server.requests.size)

            holder.confirmThreshold().join()

            assertNull(holder.state.value.confirming)
            assertIs<AcceptResult.Success>(holder.state.value.result, "${holder.state.value}")
            val put = server.writes().single()
            assertEquals("/athlete/$ATHLETE/sport-settings/$SETTINGS_ID", put.path)
            // Analysed again against the written setting, which now matches the anchor's T pace.
            assertNull(holder.thresholdCard(), "${holder.state.value.context?.suggestions}")
        }

    @Test
    fun `§0d AC 89 with a coached athlete selected the threshold is written to that athlete's Run record, never the owner's`() =
        runTest {
            raceAnchorAndRunSettings(OTHER_ATHLETE)
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            lastSession.select(OTHER_ATHLETE)
            holder.analyse().join()
            val card = assertNotNull(holder.thresholdCard(), "${holder.state.value}")
            assertEquals(SETTINGS_ID, card.thresholdWrite().settingsId)

            holder.accept(card).join()
            assertEquals(
                OTHER_ATHLETE,
                holder.state.value.confirming
                    ?.athleteId,
            )
            holder.confirmThreshold().join()

            assertIs<AcceptResult.Success>(holder.state.value.result, "${holder.state.value}")
            assertEquals(
                listOf("PUT" to "/athlete/$OTHER_ATHLETE/sport-settings/$SETTINGS_ID"),
                server.writes().map { it.method to it.path },
            )
            assertTrue(server.requests.none { it.path.startsWith("/athlete/$ATHLETE/sport-settings") }, "${server.requests}")
        }

    @Test
    fun `a threshold confirmation is dropped, sending nothing, once another athlete is selected`() =
        runTest {
            raceAnchorAndRunSettings()
            raceAnchorAndRunSettings(OTHER_ATHLETE)
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            holder.analyse().join()
            holder.accept(assertNotNull(holder.thresholdCard())).join()

            lastSession.select(OTHER_ATHLETE)
            holder.confirmThreshold().join()

            assertNull(holder.state.value.confirming)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a threshold card made out of date by a faster hand-entered result is refused under the lock, then analysed again`() =
        runTest {
            raceAnchorAndRunSettings()
            val holder = holder()
            holder.analyse().join()
            val card = assertNotNull(holder.thresholdCard())
            holder.accept(card).join()

            // Entered in the plan builder while the dialog was open: now the default anchor, which never writes.
            PreferencesStore(prefsFile).update {
                val faster = ManualRaceRecord(today.minusDays(2).toString(), RACE_M, RACE_SEC - 60)
                it.copy(athletes = mapOf(ATHLETE to AthleteSettings(manualRaceResults = listOf(faster))))
            }
            holder.confirmThreshold().join()

            assertEquals(AcceptResult.Stale, holder.state.value.result, "${holder.state.value}")
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            val again = assertNotNull(holder.thresholdCard())
            assertEquals("Entered by hand", again.threshold?.anchorName)
            assertNull(again.action)
        }

    @Test
    fun `a threshold write confirmed while another write for the athlete runs reports Busy and sends nothing`() =
        runTest {
            raceAnchorAndRunSettings()
            val holder = holder()
            holder.analyse().join()
            holder.accept(assertNotNull(holder.thresholdCard())).join()
            val release = CompletableDeferred<Unit>()
            val other = backgroundScope.launch { lastSession.writes.runOrBusy(ATHLETE, Unit) { release.await() } }
            testScheduler.runCurrent()

            holder.confirmThreshold().join()

            assertEquals(AcceptResult.Busy, holder.state.value.result, "${holder.state.value}")
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            release.complete(Unit)
            other.join()
        }

    @Test
    fun `AC 40 rule 1 measures the first week's rise from a current volume that leaves out a holiday week`() =
        runTest {
            history(emptyWeek = 2)
            val holiday =
                """[{"id":8,"category":"HOLIDAY","start_date_local":"${folderStart.minusWeeks(2)}T00:00:00",""" +
                    """"end_date_local":"${folderStart.minusWeeks(2).plusDays(6)}T00:00:00","name":"Beach"}]"""

            // 23 km: within 20 km plus 2 runs' steps, past 15 km plus them.
            assertTrue(rule1Cuts(externalRecord, 11500).isNotEmpty())
            eventsJson = holiday
            assertEquals(emptyList(), rule1Cuts(externalRecord, 11500).map { it.reason })
        }

    /** A Limited away period stored for the athlete over the history's empty second-last week, as Settings stores it. */
    private val limitedOverEmptyWeek =
        AwayPeriodRecord("${folderStart.minusWeeks(2).plusDays(1)}", "${folderStart.minusWeeks(2).plusDays(2)}", "LIMITED", 30)

    @Test
    fun `AC 15 rule 1 measures the first week's rise from a current volume that leaves out a week under a stored away period`() =
        runTest {
            history(emptyWeek = 2)

            // 23 km: within 20 km plus 2 runs' steps, past 15 km plus them.
            assertTrue(rule1Cuts(externalRecord, 11500).isNotEmpty())
            PreferencesStore(prefsFile).update { p -> p.withAthlete(ATHLETE) { it.copy(awayPeriods = listOf(limitedOverEmptyWeek)) } }
            assertEquals(emptyList(), rule1Cuts(externalRecord, 11500).map { it.reason })
        }

    @Test
    fun `saving an away period marks the analysis stale, and analysing it when shown follows the period`() =
        runTest {
            history(emptyWeek = 2)
            assertTrue(rule1Cuts(externalRecord, 11500).isNotEmpty())
            val holder = holder()
            holder.analyse().join()
            val before = holder.state.value.context
            // Wired as the app wires them.
            val away = testAwayPeriodsHolder(lastSession, backgroundScope, holder::markStale)
            testScheduler.runCurrent()
            away.load().join()
            assertFalse(holder.state.value.stale)

            away.startAdd()
            away.setFirst(LocalDate.parse(limitedOverEmptyWeek.first).toKotlinLocalDate())
            away.setLast(LocalDate.parse(limitedOverEmptyWeek.last).toKotlinLocalDate())
            away.setAvailability(Availability.LIMITED)
            away.save().join()

            // Nothing is read until the analysis is shown.
            assertTrue(holder.state.value.stale)
            assertEquals(before, holder.state.value.context)
            holder.analyseIfStale().join()
            assertFalse(holder.state.value.stale)
            val cuts = assertNotNull(holder.state.value.context).suggestions.weekCards()
            assertEquals(emptyList(), cuts.map { it.reason })
            // An analysis that is not stale is not run again.
            val requests = server.requests.size
            holder.analyseIfStale().join()
            assertEquals(requests, server.requests.size)
        }

    @Test
    fun `AC 147 a generated plan is held to the basis its record stores, not to the history read since`() =
        runTest {
            // History says 20 km; the plan was built from a typed 30 km and starts there.
            history()
            val legacy = PlanRecord(FOLDER_ID, ATHLETE, ATHLETE, MethodId.DANIELS.name, requestedStartDate = folderStart.toString())
            val built = legacy.copy(basis = ProgressionBasisRecord(30000.0, recentLongestRun = 15000.0, currentVolumeEdited = true))

            assertTrue(rule1Cuts(legacy, 15000).isNotEmpty())
            assertEquals(emptyList(), rule1Cuts(built, 15000).map { it.reason })
        }

    /** Rule 1's suggestions for the over-ceiling week with the stored [override] and the record's [peakCeiling]. */
    private suspend fun TestScope.analysedOverCeilingRule1(
        override: Double?,
        peakCeiling: Double?,
    ): List<Suggestion> {
        val holder = overCeilingHolder(override = override, peakCeiling = peakCeiling)
        return assertNotNull(holder.state.value.context, "${holder.state.value}").suggestions.filter { it.ruleId == RuleIds.rule(1) }
    }

    @Test
    fun `a fully labelled plan gets writable workout edits without any fitness anchor`() =
        runTest {
            val context = analysedOverCeiling()

            assertTrue(context.fullyLabelled)
            assertTrue(context.suggestions.weekEdits().any { it.writable }, "${context.suggestions}")
        }

    @Test
    fun `the athlete's pending writable count follows analysis and rejects, and survives switching athletes (SPEC AC 102)`() =
        runTest {
            val holder = overCeilingHolder()
            val summary = SuggestionsSummary(backgroundScope, { error("No summary load expected") }, { it.message.orEmpty() })
            backgroundScope.launch { summary.follow(holder.state) }
            val suggestions = assertNotNull(holder.state.value.context, "${holder.state.value}").suggestions
            val writable = suggestions.filter { it.writable }
            // Advisory cards, such as the injury question, are not counted.
            assertTrue(writable.isNotEmpty() && writable.size < suggestions.size, "$suggestions")
            runCurrent()
            assertEquals(mapOf(ATHLETE to writable.size), summary.pendingWritable.value)

            holder.reject(writable.first()).join()
            runCurrent()
            assertEquals(mapOf(ATHLETE to writable.size - 1), summary.pendingWritable.value)
            holder.reject(suggestions.first { !it.writable }).join()
            runCurrent()
            assertEquals(mapOf(ATHLETE to writable.size - 1), summary.pendingWritable.value)
        }

    @Test
    fun `an athlete's pending writable count is kept, under their id, when another athlete is selected and analysed`() =
        runTest {
            raceAnchorAndRunSettings(OTHER_ATHLETE)
            // Stores the plan, ceiling and workouts the first athlete is analysed with.
            overCeilingHolder()
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            val summary = SuggestionsSummary(backgroundScope, { error("No summary load expected") }, { it.message.orEmpty() })
            backgroundScope.launch { summary.follow(holder.state) }
            holder.analyse().join()
            runCurrent()
            val count = assertNotNull(summary.pendingWritable.value[ATHLETE])

            // Selecting the other athlete analyses them while the summary keeps the first athlete's count.
            lastSession.select(OTHER_ATHLETE)
            val counts = summary.pendingWritable.first { OTHER_ATHLETE in it }

            assertEquals(count, counts[ATHLETE])
        }

    @Test
    fun `the page's state says whose it is, from the analysis and from each athlete selected`() =
        runTest {
            raceAnchorAndRunSettings(OTHER_ATHLETE)
            overCeilingHolder()
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            holder.analyse().join()
            assertEquals(ATHLETE, holder.state.value.athleteId)

            lastSession.select(OTHER_ATHLETE)
            testScheduler.runCurrent()

            assertEquals(OTHER_ATHLETE, holder.state.value.athleteId)
            assertNull(holder.state.value.context)
        }

    @Test
    fun `an analysis started for a newly selected athlete before the switch resets the page holds nothing of the last one's`() =
        runTest {
            raceAnchorAndRunSettings(OTHER_ATHLETE)
            overCeilingHolder()
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            holder.analyse().join()
            assertNotNull(holder.state.value.context)

            // Selected, and analysed (a stale mark, an event or an action), before the switch's own reset has run.
            lastSession.select(OTHER_ATHLETE)
            holder.analyse()

            assertEquals(OTHER_ATHLETE, holder.state.value.athleteId)
            assertNull(holder.state.value.context)
            assertNull(holder.state.value.replace)
            assertNull(holder.state.value.confirming)
        }

    @Test
    fun `a fully labelled plan with a T step hand-repaced to easy pace keeps writable edits`() =
        runTest {
            val e = DanielsMethod().bands(vdotOf(recentRace)).e
            val context = analysedOverCeiling(quality = StepLabels.T to e)

            assertTrue(context.fullyLabelled)
            assertTrue(context.suggestions.weekEdits().any { it.writable }, "${context.suggestions}")
        }

    @Test
    fun `a plan carrying an applied injury-cut marker keeps its edits writable`() =
        runTest {
            val e = DanielsMethod().bands(vdotOf(recentRace)).e
            val context = analysedOverCeiling(quality = "injury cut march first" to e)

            assertTrue(context.fullyLabelled)
            assertTrue(context.suggestions.weekEdits().any { it.writable }, "${context.suggestions}")
        }

    @Test
    fun `an external plan, with a paced step whose label names no zone, gets only advisory suggestions`() =
        runTest {
            val t = checkNotNull(DanielsMethod().bands(vdotOf(recentRace)).t)
            val context = analysedOverCeiling(races = listOf(recentRace), quality = "Tempo" to t)

            assertFalse(context.fullyLabelled)
            assertTrue(context.suggestions.weekEdits().isNotEmpty(), "${context.suggestions}")
            assertTrue(context.suggestions.none { it.writable }, "${context.suggestions}")
            assertTrue(context.suggestions.weekEdits().none { it.writable }, "${context.suggestions}")
        }

    @Test
    fun `threshold advice uses the current fitness anchor, not the older race the plan was paced from`() =
        runTest {
            val olderT = checkNotNull(DanielsMethod().bands(vdotOf(olderSlowerRace)).t)
            val context = analysedOverCeiling(races = listOf(recentRace), pacedBy = olderSlowerRace, quality = StepLabels.T to olderT)

            val threshold = context.suggestions.single { it.ruleId == RuleIds.THRESHOLD }
            assertEquals(formatPace(Vdot.paceSecPerMi(vdotOf(recentRace), ZonePoint.T)) + "/mi", threshold.proposedValue)
        }

    @Test
    fun `the accept context carries the raw long-run violation count and the folder's own start date`() =
        runTest {
            val accept = assertNotNull(analysedOverCeiling().accept)

            // One violating week, which the method's exceptions would exempt from the flagged count.
            assertEquals(1, accept.preEditLongRunFlagged)
            assertEquals(folderStart.toKotlinLocalDate(), accept.preEditStartDate)
        }

    @Test
    fun `selecting another folder drops the previous cards and accept context even when its analysis fails`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            val holder = holder()
            holder.analyse().join()
            assertNotNull(checkNotNull(holder.state.value.context).accept)
            failPlanRead = true

            holder.selectFolder(OTHER_FOLDER_ID).join()

            val state = holder.state.value
            assertNotNull(state.error, "$state")
            assertEquals(emptyList(), state.context?.suggestions.orEmpty())
            assertNull(state.context?.accept, "$state")
        }

    @Test
    fun `an accept started for one athlete writes for that athlete even when another is selected before it runs`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            routeWorkoutPut()
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},""" +
                """"name":"Easy 5.0 mi","description":"- Easy 50m"}]"""
            serveWorkoutEvent()
            val reviewedEdit = edit(today)
            val holder =
                holder(athletes = listOf(ATHLETE, OTHER_ATHLETE), decorate = { it.copy(suggestions = it.suggestions + reviewedEdit) })
            holder.analyse().join()

            val job = holder.accept(reviewedEdit)
            lastSession.select(OTHER_ATHLETE)
            job.join()

            val writes = server.writes().map { it.method to it.path }
            assertTrue("PUT" to "/athlete/$ATHLETE/workouts/$WORKOUT_ID" in writes, "$writes")
            assertTrue("PUT" to "/athlete/$ATHLETE/events/$EVENT_ID" in writes, "$writes")
            assertTrue(server.requests.none { OTHER_ATHLETE in it.path && it.method != "GET" }, "${server.requests}")
        }

    @Test
    fun `accepting a plan's week card from Suggestions writes each workout and its calendar event in place`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            routeWorkoutPut()
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},""" +
                """"name":"Easy 5.0 mi","description":"- Easy 50m"}]"""
            serveWorkoutEvent()
            // Cut to a paced 4 mi, which reads back with its title and pace target.
            val after = WorkoutSnapshot("Easy 4.0 mi", null, "- easy 4mi 9:20/mi-9:40/mi Pace")
            val card =
                edit(today).copy(
                    action = SuggestionAction.TrimWeek,
                    targetWorkoutId = null,
                    after = null,
                    weekEdits =
                        listOf(
                            WeekEdit(
                                workoutId = WORKOUT_ID,
                                date = today.toKotlinLocalDate(),
                                kind = WorkoutKind.EASY,
                                before = WorkoutSnapshot("Easy 5.0 mi", null, "- Easy 50m"),
                                after = after,
                                cut = METERS_PER_MILE,
                                volumeAfter = 4 * METERS_PER_MILE,
                                volumeUnit = VolumeUnit.DISTANCE_M,
                                writable = true,
                            ),
                        ),
                )
            val holder = holder(decorate = { it.copy(suggestions = it.suggestions + card) })
            holder.analyse().join()

            holder.accept(card).join()

            assertEquals(
                listOf("PUT /athlete/$ATHLETE/workouts/$WORKOUT_ID", "PUT /athlete/$ATHLETE/events/$EVENT_ID"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertIs<AcceptResult.Success>(holder.state.value.result, "${holder.state.value}")
            assertTrue(eventsJson.contains(after.text), eventsJson)
        }

    @Test
    fun `AC 3 choosing an external folder's method keeps it external, so an accept reports rule differences as INFO`() =
        runTest {
            val day = folderStart.until(today).days
            // As an outside builder writes it: its step label names no zone, so the read-back title and pace differ.
            val docJson =
                IntervalsJson.encodeToString(
                    WorkoutDocDto.serializer(),
                    WorkoutDocDto(
                        steps = listOf(StepDto(text = "Goal Pace", duration = 3000.0, pace = PaceTargetDto(540.0, 600.0, "secs/mi"))),
                    ),
                )

            fun served(
                name: String,
                description: String,
            ) = """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":$day,"name":"$name",""" +
                """"description":${JsonPrimitive(description)},"workout_doc":$docJson}]"""
            workoutsJson = served("Easy 5.0 mi", "- Easy 50m")
            server.on(HttpMethod.Put, "/athlete/$ATHLETE/workouts/$WORKOUT_ID") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                workoutsJson = served(body["name"]!!.jsonPrimitive.content, body["description"]!!.jsonPrimitive.content)
                respondJson("""{"id":$WORKOUT_ID}""")
            }
            serveWorkoutEvent()
            val reviewedEdit = edit(today)
            val holder = holder(decorate = { it.copy(suggestions = it.suggestions + reviewedEdit) })
            holder.analyse().join()
            assertNull(checkNotNull(holder.state.value.context).accept)

            holder.chooseMethod(MethodId.DANIELS).join()
            assertNotNull(checkNotNull(holder.state.value.context).accept)
            val stored = assertNotNull(PreferencesStore(prefsFile).load().plans[FOLDER_ID.toString()])
            assertEquals(PlanOrigin.EXTERNAL, stored.origin)

            holder.accept(reviewedEdit).join()

            val report =
                when (val result = holder.state.value.result) {
                    is AcceptResult.Success -> result.report
                    is AcceptResult.VerificationFailed -> result.report
                    else -> error("${holder.state.value}")
                }
            val byName = report.checks.associate { it.name to it.status }
            assertEquals(CheckStatus.INFO, byName[CheckNames.TITLE], "$report")
            assertEquals(CheckStatus.INFO, byName[CheckNames.PACE_TARGET], "$report")
            assertEquals(emptyList(), report.failing, "$report")
        }

    @Test
    fun `analysis cost - a superseded analysis is cancelled, and a stale one runs once however often its screen is shown`() =
        runTest {
            val holder = holder()
            // Each analysis reads the athlete's wellness once.
            val analyses = { server.requests.count { it.path == "/athlete/$ATHLETE/wellness" } }

            holder.analyse()
            holder.analyse().join()
            assertEquals(1, analyses(), "the first analysis is cancelled before it reads")

            holder.analyseIfStale().join()
            assertEquals(1, analyses(), "nothing changed, so showing the screen reads nothing")
            holder.markStale()
            holder.markStale()
            holder.analyseIfStale().join()
            holder.analyseIfStale().join()
            assertEquals(2, analyses(), "two changes before the screen is shown cost one analysis")
        }

    @Test
    fun `an accept that wrote the workout before failing analyses again so no stale edit stays listed`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            // Applied as intervals.icu applies it, so the restore reads back the edit it then writes back over.
            routeWorkoutPut()
            // Dated today and read as the edit's `before`, so the accept's staleness check passes.
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},""" +
                """"name":"Easy 5.0 mi","description":"- Easy 50m"}]"""
            eventsJson = workoutEventJson()
            val reviewedEdit = edit(today)
            val holder = holder(decorate = { it.copy(suggestions = it.suggestions + reviewedEdit) })
            holder.analyse().join()
            val wellnessReads = { server.requests.count { it.path == "/athlete/$ATHLETE/wellness" } }
            val before = wellnessReads()

            // The event PUT is unrouted, so it fails after the workout PUT went through, which is then restored.
            holder.accept(reviewedEdit).join()

            assertIs<AcceptResult.Failure>(holder.state.value.result, "${holder.state.value}")
            assertEquals(2, server.writes().count { it.path == "/athlete/$ATHLETE/workouts/$WORKOUT_ID" }, "${server.writes()}")
            assertEquals(before + 1, wellnessReads())
        }

    @Test
    fun `accepting an edit to a read-back workout PUTs its description with only the edited lines changed`() =
        runTest {
            val bands = DanielsMethod().bands(vdotOf(recentRace))

            // intervals.icu reads every paced step back with a distance AND a duration, whichever the description wrote.
            fun step(
                label: String,
                seconds: Int,
                band: PaceBand,
                intensity: StepIntensity,
            ) = StepDto(
                text = label,
                distance = seconds / band.midSecPerMi * METERS_PER_MILE,
                duration = seconds.toDouble(),
                intensity = intensity.wire,
                pace = PaceTargetDto(band.fastSecPerMi, band.slowSecPerMi, "secs/mi"),
            )

            fun easyMiles(miles: Int) =
                step(StepLabels.EASY, (miles * bands.e.midSecPerMi).roundToInt(), bands.e, StepIntensity.ACTIVE)
                    .copy(distance = miles * METERS_PER_MILE)
            val hills =
                StepDto(
                    reps = HILL_REPS,
                    steps =
                        listOf(
                            step(StepLabels.HILL_SPRINTS, HILL_SEC, checkNotNull(bands.r), StepIntensity.INTERVAL),
                            step(StepLabels.WALK_BACK, WALK_BACK_SEC, bands.rest, StepIntensity.REST),
                        ),
                )
            val doc = WorkoutDocDto(steps = listOf(easyMiles(3), hills, easyMiles(1)))
            val description =
                """
                Keep it conversational.

                - easy 3mi 9:20/mi-9:40/mi Pace intensity=active

                6x
                - hill sprints 10s 6:00/mi-6:30/mi Pace intensity=interval
                - walk back 90s 12:00/mi-14:00/mi Pace intensity=rest

                - easy 1mi 9:20/mi-9:40/mi Pace intensity=active
                """.trimIndent()
            val docJson = IntervalsJson.encodeToString(WorkoutDocDto.serializer(), doc)
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},"name":"Easy 4.0 mi",""" +
                """"description":${JsonPrimitive(description)},"workout_doc":$docJson}]"""
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            val injured = AthleteSettings(injuryReports = listOf(InjuryReportRecord(today.toString(), "sore calf")))
            PreferencesStore(prefsFile).update {
                it.copy(plans = mapOf(FOLDER_ID.toString() to record), athletes = mapOf(ATHLETE to injured))
            }
            routeWorkoutPut()
            serveWorkoutEvent()
            val holder = holder()
            holder.analyse().join()
            val edit = checkNotNull(holder.state.value.context).suggestions.single { it.targetWorkoutId == WORKOUT_ID }
            assertEquals(RuleIds.rule(8), edit.ruleId)
            assertTrue(edit.writable, "$edit")

            holder.accept(edit).join()

            val put = server.requests.single { it.method == "PUT" && it.path == "/athlete/$ATHLETE/workouts/$WORKOUT_ID" }
            val written =
                """
                Keep it conversational.

                - easy 3mi 9:20/mi-9:40/mi Pace intensity=active

                - easy 1mi 9:20/mi-9:40/mi Pace intensity=active
                """.trimIndent()
            assertEquals(
                written,
                Json
                    .parseToJsonElement(put.body)
                    .jsonObject["description"]!!
                    .jsonPrimitive.content,
            )
            // The analysis after it reads the workout as written, and no longer lists the edit it made.
            assertIs<AcceptResult.Success>(holder.state.value.result, "${holder.state.value}")
            val refreshed = checkNotNull(holder.state.value.context)
            assertEquals(
                written,
                refreshed.accept
                    ?.analysedWorkouts
                    ?.single { it.id == WORKOUT_ID }
                    ?.description,
            )
            assertTrue(refreshed.suggestions.none { it.fingerprint == edit.fingerprint }, "${refreshed.suggestions}")
        }

    private fun edit(date: LocalDate) =
        Suggestion(
            ruleId = RuleIds.rule(1),
            reason = "Week over the ceiling.",
            citation = "Daniels' Running Formula ch. 4",
            targetWorkoutId = WORKOUT_ID,
            targetDate = date.toKotlinLocalDate(),
            groupId = null,
            writable = true,
            before = WorkoutSnapshot("Easy 5.0 mi", null, "- Easy 50m"),
            after = WorkoutSnapshot("Easy 4.0 mi", null, "- Easy 40m"),
            currentValue = null,
            proposedValue = null,
            fingerprint = "edit-$date",
        )

    private companion object {
        const val ATHLETE = "i900011"
        const val FOLDER_ID = 400L
        const val OTHER_FOLDER_ID = 401L
        const val WORKOUT_ID = 4000L
        const val EVENT_ID = 94000L
        const val INJURY_SCORE = 3
        const val LONG_RUN_M = 16000.0
        const val EASY_ID = 4001L
        const val EASY_RUN_M = 8000.0
        const val CEILING_M = 20000.0
        const val THRESHOLD_ID = 4002L
        const val THRESHOLD_M = 1000.0
        const val RACE_DAYS_AGO = 10L
        const val RACE_M = 5000.0
        const val RACE_SEC = 1200.0
        const val OLDER_RACE_DAYS_AGO = 20L
        const val SLOWER_RACE_SEC = 1450.0
        const val OTHER_ATHLETE = "i900012"
        const val HILL_REPS = 6
        const val HILL_SEC = 10
        const val WALK_BACK_SEC = 90
        const val METERS_PER_KM = 1000.0
        const val LAYOFF_DAYS = 10L
        const val SETTINGS_ID = 77L
        const val RIDE_SETTINGS_ID = 76L

        // A Ride threshold far from any running pace, which the threshold card must never read or write.
        const val RIDE_THRESHOLD_MPS = 9.5

        // 10:44/mi, far off the T pace of a 20:00 5K.
        const val OLD_THRESHOLD_MPS = 2.5

        // A 52:00 goal, and 52:32 after one full week missed, rounded up.
        const val GOAL_SEC = 3120
        const val MOVED_GOAL_SEC = 3152
    }
}
