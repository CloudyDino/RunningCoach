package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.testing.weekEditIds
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AnalysisService judges a written plan by the intent its own generated record holds, and an external plan by none
 * (SPEC AC 180, 183, 187; PLAN 1.10 "An external record never yields an intent"); only a generated plan's race week
 * is read as known easy running, without a fallback long run (taper re-review RR-4).
 */
class AnalysisServiceIntentTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    @Test
    fun `analysis uses a shared plan anchor for plan paces but the local anchor for threshold advice`() =
        runTest {
            val localDate = today.minusDays(5)
            val activities =
                """[{"id":"local-race","start_date_local":"${localDate}T07:00:00","type":"Run","distance":10000,"moving_time":2700,""" +
                    """"elapsed_time":2700,"race":true,"name":"Local race"}]"""
            val sharedCandidate =
                AnchorCandidate(
                    AnchorSource.MANUAL,
                    kotlinx.datetime.LocalDate.parse(today.minusDays(10).toString()),
                    5000.0,
                    1200.0,
                    null,
                )
            val sharedAnchor =
                FitnessAnchorRecord(
                    "MANUAL",
                    today.minusDays(10).toString(),
                    5000.0,
                    1200.0,
                    AnchorSelector.anchorVdot(sharedCandidate),
                )
            val sharedRecord =
                PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name, peakCeiling = PEAK_M, fitnessAnchor = sharedAnchor)
            val description = PlanDetailsBlock.descriptionFor(sharedRecord, null)
            appliedFolderOverItsCeiling(activities = activities, folderDescription = description)
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities/.+",
                body = """[{"id":"local-race","race":true,"icu_intervals":[]}]""",
            )
            store.update {
                it.copy(
                    plans =
                        mapOf(
                            "$APPLIED_ID" to
                                PlanRecord(
                                    APPLIED_ID,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    peakCeiling = PEAK_M,
                                    fitnessAnchor =
                                        FitnessAnchorRecord(
                                            "MANUAL",
                                            today.minusDays(20).toString(),
                                            10000.0,
                                            3000.0,
                                            AnchorSelector.anchorVdot(
                                                AnchorCandidate(
                                                    AnchorSource.MANUAL,
                                                    kotlinx.datetime.LocalDate.parse(today.minusDays(20).toString()),
                                                    10000.0,
                                                    3000.0,
                                                    null,
                                                ),
                                            ),
                                        ),
                                ),
                        ),
                )
            }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val threshold = AnalysisService(session).analyse(null, null).suggestions.single { it.ruleId == RuleIds.THRESHOLD }
                assertEquals(localDate.toString(), threshold.threshold?.anchorDate.toString())
                assertEquals("Local race", threshold.threshold?.anchorName)
                assertTrue(threshold.threshold?.vdot != sharedAnchor.vdot)
                val local = session.analysisCurrentThresholdAnchor(OWNER, null)
                assertEquals(localDate.toString(), local?.date.toString())
            } finally {
                session.close()
            }
        }

    @Test
    fun `threshold Accept uses the real local anchor when the plan stores a projected anchor`() =
        runTest {
            val localDate = today.minusDays(5)
            val activities =
                """[{"id":"local-race","start_date_local":"${localDate}T07:00:00","type":"Run","distance":10000,"moving_time":2700,""" +
                    """"elapsed_time":2700,"race":true,"name":"Local race"}]"""
            val candidate =
                AnchorCandidate(
                    AnchorSource.RACE,
                    kotlinx.datetime.LocalDate.parse(localDate.toString()),
                    10000.0,
                    2700.0,
                    "local-race",
                )
            val projectedVdot = 41.0
            val projected =
                FitnessAnchorRecord(
                    source = AnchorSource.RACE.name,
                    date = today.minusDays(1).toString(),
                    distanceMeters = FIVE_K_M,
                    timeSeconds = Vdot.raceTimeSec(projectedVdot, FIVE_K_M),
                    vdot = projectedVdot,
                    projected = true,
                )
            val settingsId = 9001L
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER",
                body = """{"id":"$OWNER","sportSettings":[{"id":$settingsId,"types":["Run"],"threshold_pace":null}]}""",
            )
            appliedFolderOverItsCeiling(activities = activities)
            store.update {
                it.copy(
                    plans =
                        mapOf(
                            "$APPLIED_ID" to
                                PlanRecord(
                                    APPLIED_ID,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    peakCeiling = PEAK_M,
                                    fitnessAnchor = projected,
                                ),
                        ),
                )
            }
            var storedPace: String? = null
            server.on(HttpMethod.Get, "/athlete/$OWNER/sport-settings") {
                val pace = storedPace?.let { ""","threshold_pace":$it""" }.orEmpty()
                respondJson("""[{"id":$settingsId,"types":["Run"]$pace}]""")
            }
            server.on(HttpMethod.Put, "/athlete/$OWNER/sport-settings/$settingsId") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                storedPace = body.getValue("threshold_pace").jsonPrimitive.content
                respondJson("""{"id":$settingsId,"threshold_pace":$storedPace}""")
            }
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities/.+",
                body = """[{"id":"local-race","race":true,"icu_intervals":[]}]""",
            )

            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val suggestion = AnalysisService(session).analyse(null, null).suggestions.single { it.ruleId == RuleIds.THRESHOLD }
                val write = assertIs<SuggestionAction.WriteThreshold>(suggestion.action)

                assertEquals(candidate, write.anchor)
                assertEquals(localDate.toString(), suggestion.threshold?.anchorDate?.toString())
                assertIs<AcceptResult.Success>(ThresholdWriter(session).write(OWNER, write))
                assertNotNull(storedPace)
            } finally {
                session.close()
            }
        }

    @Test
    fun `a generated Post-race record exempts the applied plan from rule 1, and the same intent on an external record does not`() =
        runTest {
            appliedFolderOverItsCeiling()

            suspend fun rule1(origin: String): List<Suggestion> {
                store.update { it.copy(plans = mapOf("$APPLIED_ID" to postRaceRecord(origin))) }
                val services =
                    AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
                val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
                try {
                    return AnalysisService(session).analyse(null, null).suggestions.filter { it.ruleId == RuleIds.rule(1) }
                } finally {
                    session.close()
                }
            }

            assertEquals(emptyList(), rule1(PlanOrigin.GENERATED).map { it.reason }, "the record's Post-race intent (AC 180)")
            // An external record's intent is never read, so the week over the stored peak is cut as for any plan.
            assertEquals(listOf(1L), rule1(PlanOrigin.EXTERNAL).weekEditIds())
        }

    @Test
    fun `batch A COR-1 a plan built from estimated paces is realigned from the easy-run estimate while no effort exists`() =
        runTest {
            // Three weeks of 5 km easy runs at 10:00/mi, no race and no marked effort.
            val runs =
                (1..9).joinToString(",", "[", "]") { n ->
                    val day = today.minusDays(n * 2L)
                    """{"id":"e$n","start_date_local":"${day}T07:00:00","type":"Run","distance":5000,""" +
                        """"moving_time":1864,"elapsed_time":1864,"name":"Morning Run"}"""
                }
            appliedFolderOverItsCeiling(runs)
            val base =
                PlanRecord(
                    APPLIED_ID,
                    OWNER,
                    OWNER,
                    MethodId.DANIELS.name,
                    peakCeiling = PEAK_M,
                    origin = PlanOrigin.GENERATED,
                    planType = PlanType.BASE.name,
                    runDays = listOf("TUESDAY", "THURSDAY", "SUNDAY"),
                    longRunDay = "SUNDAY",
                )

            suspend fun realignedInput(record: PlanRecord): AnalysisInput? {
                store.update { it.copy(plans = mapOf("$APPLIED_ID" to record)) }
                val services =
                    AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
                val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
                try {
                    return AnalysisService(session).analyse(null, null).realignableInput
                } finally {
                    session.close()
                }
            }

            assertEquals(AnchorSource.EASY_RUNS, realignedInput(base.copy(pacesEstimated = true))?.anchor?.source)
            assertNull(realignedInput(base)?.anchor, "a plan built from a real effort never falls back to an estimate")
            val projectedVdot = 41.0
            val projected =
                FitnessAnchorRecord(
                    source = AnchorSource.RACE.name,
                    date = today.minusDays(10).toString(),
                    distanceMeters = FIVE_K_M,
                    timeSeconds = Vdot.raceTimeSec(projectedVdot, FIVE_K_M),
                    vdot = projectedVdot,
                    projected = true,
                )
            val realignedFromProjection = realignedInput(base.copy(fitnessAnchor = projected))
            assertNull(realignedFromProjection?.anchor, "the projected value is not a threshold anchor")
            assertEquals(AnchorSource.RACE, realignedFromProjection?.realignAnchor?.source)
            assertEquals(projectedVdot, AnchorSelector.anchorVdot(realignedFromProjection!!.realignAnchor!!), 0.02)
            assertTrue(realignedFromProjection.realignAnchorProjected)

            val newerResult =
                ManualRaceRecord(
                    today.minusDays(1).toString(),
                    FIVE_K_M,
                    Vdot.raceTimeSec(35.0, FIVE_K_M),
                )
            store.update { it.copy(athletes = mapOf(OWNER to AthleteSettings(manualRaceResults = listOf(newerResult)))) }
            val newerEffort = realignedInput(base.copy(fitnessAnchor = projected))
            assertEquals(AnchorSource.MANUAL, newerEffort?.realignAnchor?.source)
            assertEquals(35.0, AnchorSelector.anchorVdot(newerEffort!!.realignAnchor!!), 0.02)
            assertFalse(newerEffort.realignAnchorProjected)
        }

    @Test
    fun `a shared easy-run estimate does not become a threshold anchor`() =
        runTest {
            val runs =
                (1..9).joinToString(",", "[", "]") { n ->
                    val day = today.minusDays(n * 2L)
                    """{"id":"e$n","start_date_local":"${day}T07:00:00","type":"Run","distance":5000,""" +
                        """"moving_time":1864,"elapsed_time":1864,"name":"Morning Run"}"""
                }
            val candidate =
                AnchorCandidate(
                    AnchorSource.EASY_RUNS,
                    kotlinx.datetime.LocalDate.parse(today.minusDays(2).toString()),
                    5000.0,
                    1864.0,
                    null,
                )
            val anchor =
                FitnessAnchorRecord(
                    "EASY_RUNS",
                    candidate.date.toString(),
                    candidate.distanceM,
                    candidate.timeSec,
                    AnchorSelector.anchorVdot(candidate),
                )
            appliedFolderOverItsCeiling(activities = runs)
            store.update {
                it.copy(
                    plans =
                        mapOf(
                            "$APPLIED_ID" to
                                PlanRecord(
                                    APPLIED_ID,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    peakCeiling = PEAK_M,
                                    pacesEstimated = true,
                                    fitnessAnchor = anchor,
                                ),
                        ),
                )
            }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, null)
                assertTrue(context.suggestions.none { it.ruleId == RuleIds.THRESHOLD })
            } finally {
                session.close()
            }
        }

    @Test
    fun `analysis ignores a folder whose owner does not match the account`() =
        runTest {
            val shared =
                PlanDetailsBlock.descriptionFor(
                    PlanRecord(
                        APPLIED_ID,
                        OWNER,
                        OWNER,
                        MethodId.DANIELS.name,
                        volumeCeilingMeters = 25000.0,
                        volumeCeilingMetersConfigured = true,
                    ),
                    null,
                )
            appliedFolderOverItsCeiling(folderDescription = shared, folderAthleteId = "i900099")
            store.update {
                it.copy(plans = mapOf("$APPLIED_ID" to PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name)))
            }

            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, null)
                assertNull(context.folderId)
                assertNull(context.record)
                assertNull(AnalysisService(session).effectiveCeiling(OWNER, APPLIED_ID, emptyList(), store.load()))
            } finally {
                session.close()
            }
        }

    @Test
    fun `method selection does not replace another athlete's plan record`() =
        runTest {
            appliedFolderOverItsCeiling()
            val foreign =
                PlanRecord(
                    APPLIED_ID,
                    OWNER,
                    "i900099",
                    MethodId.SINGLES.name,
                    movedEvents = mapOf(9001L to MovedEventRecord(1L, "i900099")),
                    acceptedDeviations =
                        listOf(AcceptedDeviationRecord(1L, today.toString(), "Rule 1", reason = "Keep this")),
                    deletedWorkouts =
                        mapOf(
                            2L to
                                DeletedWorkoutRecord(
                                    today.toString(),
                                    "i900099",
                                    9002L,
                                    DeletionState.COMPLETE,
                                ),
                        ),
                )
            store.update { it.copy(plans = mapOf("$APPLIED_ID" to foreign)) }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, MethodId.DANIELS)

                assertTrue(context.methodKnown)
                assertEquals(MethodId.SINGLES, context.accept?.method?.id)
                assertNull(context.record)
                assertEquals(foreign, store.load().plans.getValue("$APPLIED_ID"))
            } finally {
                session.close()
            }
        }

    @Test
    fun `remote goal baseline advances beside a pending ceiling and keeps Accept current`() =
        runTest {
            val previous =
                PlanRecord(
                    APPLIED_ID,
                    OWNER,
                    OWNER,
                    MethodId.DANIELS.name,
                    requestedStartDate = today.minusWeeks(4).toString(),
                    goalTimeSec = 3600,
                    volumeCeilingMeters = 20000.0,
                    volumeCeilingMetersConfigured = true,
                    origin = PlanOrigin.EXTERNAL,
                )
            val baseline = SharedPlanDetailsBaseline.from(previous)
            val local =
                previous.copy(
                    volumeCeilingMeters = 24000.0,
                    sharedDetailsBaseline = baseline,
                    sharedDetailsPending = setOf(PlanDetailsBlock.VOLUME_CEILING_METERS),
                )
            val shared = previous.copy(goalTimeSec = 3500)
            appliedFolderOverItsCeiling(folderDescription = PlanDetailsBlock.descriptionFor(shared, null))
            store.update { it.copy(plans = mapOf("$APPLIED_ID" to local)) }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, null)
                val saved = store.load().plans.getValue("$APPLIED_ID")
                val accept = assertNotNull(context.accept)

                assertEquals(3500, saved.goalTimeSec)
                assertEquals(3500, saved.sharedDetailsBaseline?.goalTimeSec)
                assertEquals(20000.0, saved.sharedDetailsBaseline?.volumeCeilingMeters)
                assertEquals(24000.0, saved.volumeCeilingMeters)
                assertEquals(setOf(PlanDetailsBlock.VOLUME_CEILING_METERS), saved.sharedDetailsPending)
                assertNotNull(session.analysedFolder(accept, OWNER))
            } finally {
                session.close()
            }
        }

    @Test
    fun `analysis finds active normal injury markers beyond the ordinary calendar lookback`() =
        runTest {
            val started = today.minusDays(400)
            val event =
                """[{"id":91,"category":"INJURED","start_date_local":"${started}T00:00:00","end_date_local":"${started.plusDays(
                    1,
                )}T00:00:00","name":"Old injury","training_availability":"NORMAL","external_id":"${InjuryCalendarReport.activeId(
                    "old-report",
                )}"}]"""
            appliedFolderOverItsCeiling(events = event)
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, null)

                assertEquals(started.toString(), context.activeInjury?.startDate.toString())
                assertTrue(
                    server.requests.any {
                        it.path == "/athlete/$OWNER/events" &&
                            it.query["category"] == "INJURED,SICK" &&
                            java.time.LocalDate.parse(it.query.getValue("oldest")) < started
                    },
                )
            } finally {
                session.close()
            }
        }

    @Test
    fun `analysis does not treat a future-dated active injury marker as current`() =
        runTest {
            val starts = today.plusDays(2)
            val event =
                """[{"id":92,"category":"INJURED","start_date_local":"${starts}T00:00:00","end_date_local":"${starts.plusDays(
                    1,
                )}T00:00:00","name":"Future injury","training_availability":"NORMAL","external_id":"${InjuryCalendarReport.activeId(
                    "future-report",
                )}"}]"""
            appliedFolderOverItsCeiling(events = event)
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val context = AnalysisService(session).analyse(null, null)

                assertNull(context.activeInjury)
                assertTrue(context.suggestions.none { it.ruleId == RuleIds.rule(8) })
            } finally {
                session.close()
            }
        }

    @Test
    fun `a shared injury report reaches the applied plan realignment input`() =
        runTest {
            val start = today.minusDays(2)
            val event =
                """[{"id":93,"category":"INJURED","start_date_local":"${start}T00:00:00","end_date_local":"${today.plusDays(
                    1,
                )}T00:00:00","name":"Current injury","training_availability":"NORMAL","external_id":"${InjuryCalendarReport.activeId(
                    "realign-report",
                )}"}]"""
            appliedFolderOverItsCeiling(events = event)
            store.update {
                it.copy(
                    plans =
                        mapOf(
                            "$APPLIED_ID" to
                                PlanRecord(
                                    APPLIED_ID,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    peakCeiling = PEAK_M,
                                    origin = PlanOrigin.GENERATED,
                                    planType = PlanType.BASE.name,
                                    runDays = listOf("TUESDAY", "THURSDAY", "SUNDAY"),
                                    longRunDay = "SUNDAY",
                                ),
                        ),
                )
            }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            try {
                val input = AnalysisService(session).analyse(null, null).realignableInput

                assertTrue(input?.injuryReports?.any { it.startDate.toString() == start.toString() && it.fromCalendar } == true)
                assertTrue(input?.athleteBasis?.recentInjury == true)
            } finally {
                session.close()
            }
        }

    @Test
    fun `move AC 146 a stored accepted deviation hides its rule's suggestion on every analysis and stays in the record`() =
        runTest {
            appliedFolderOverItsCeiling()
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            // Workout 1, the week's 8 km easy run on day 4, accepted over the ceiling for its week.
            val deviation =
                AcceptedDeviationRecord(1, "${monday.plusDays(4)}", checkNotNull(Rule.R1.checkName), "$monday", "Race-week trip")
            val record = postRaceRecord(PlanOrigin.EXTERNAL).copy(acceptedDeviations = listOf(deviation))
            store.update { it.copy(plans = mapOf("$APPLIED_ID" to record)) }
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)

            try {
                repeat(2) {
                    val rule1 = AnalysisService(session).analyse(null, null).suggestions.filter { it.ruleId == RuleIds.rule(1) }
                    assertEquals(emptyList(), rule1.map { it.targetWorkoutId }, "analysis ${it + 1}")
                    assertEquals(
                        listOf(deviation),
                        store
                            .load()
                            .plans
                            .getValue("$APPLIED_ID")
                            .acceptedDeviations,
                    )
                }
            } finally {
                session.close()
            }
        }

    @Test
    fun aLeftoverWorkoutFromAFormerPlanCannotCompleteTheCurrentPlansSameWorkoutId() {
        val date = kotlinx.datetime.LocalDate(2027, 3, 4)
        val current =
            CalendarEvent(
                1,
                CalendarEvent.WORKOUT,
                date,
                "Current",
                77,
                1,
                type = "Run",
            )
        val former =
            CalendarEvent(
                2,
                CalendarEvent.WORKOUT,
                date,
                "Former",
                78,
                1,
                type = "Run",
            )
        val moved =
            CalendarEvent(
                3,
                CalendarEvent.WORKOUT,
                date,
                "Moved current",
                null,
                null,
                type = "Run",
            )

        assertEquals(
            mapOf(1L to 1L, 3L to 2L),
            workoutIdsByEvent(77, listOf(current, former, moved), mapOf(3L to 2L)),
        )
    }

    @Test
    fun `move AC 133 a run of an event a move left without its plan link is paired with the workout the record maps it to`() =
        runTest {
            // Hill sprints done three days ago, an injury of 3 the morning after, and hill sprints planned in two days: rule 7
            // drops the later ones only once the run is paired with the earlier workout.
            val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1)
            val done = today.minusDays(3)
            val hills = """{"steps":[{"text":"Easy","distance":5000},{"text":"${StepLabels.HILL_SPRINTS}","duration":10}]}"""
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":$APPLIED_ID,"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":$APPLIED_ID,"athlete_id":"$OWNER","name":"Spring","start_date_local":"${start}T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body =
                    listOf(1L to done, 2L to today.plusDays(2)).joinToString(",", "[", "]") { (id, date) ->
                        val day = ChronoUnit.DAYS.between(start, date)
                        """{"id":$id,"folder_id":$APPLIED_ID,"day":$day,"name":"Hills $id","workout_doc":$hills}"""
                    },
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """[{"id":"r1","start_date_local":"${done}T07:00:00","type":"Run","distance":6000,"moving_time":1800,""" +
                        """"paired_event_id":$MOVED_EVENT_ID}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = """[{"id":"${done.plusDays(1)}","injury":3}]""")

            suspend fun rule7(
                movedEvents: Map<Long, MovedEventRecord>,
                eventFolderId: Long? = null,
            ): List<Long?> {
                val record = PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name, movedEvents = movedEvents)
                store.update { it.copy(plans = mapOf("$APPLIED_ID" to record)) }
                val link = eventFolderId?.let { ""","plan_folder_id":$it,"plan_workout_id":1""" }.orEmpty()
                server.onJson(
                    HttpMethod.Get,
                    "/athlete/$OWNER/events",
                    body = """[{"id":$MOVED_EVENT_ID,"category":"WORKOUT","start_date_local":"${done}T00:00:00","name":"Hills 1"$link}]""",
                )
                val services =
                    AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
                val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
                try {
                    return AnalysisService(session).analyse(null, null).suggestions.filter { it.ruleId == RuleIds.rule(7) }.map {
                        it.targetWorkoutId
                    }
                } finally {
                    session.close()
                }
            }

            assertEquals(emptyList(), rule7(emptyMap()))
            // Mapped on another athlete's calendar, it pairs nothing here.
            assertEquals(emptyList(), rule7(mapOf(MOVED_EVENT_ID to MovedEventRecord(1, "i900099"))))
            assertEquals(listOf(2L), rule7(mapOf(MOVED_EVENT_ID to MovedEventRecord(1, OWNER))))
            // A linked workout from the previously applied plan is not paired by a matching workout id.
            assertEquals(emptyList(), rule7(emptyMap(), APPLIED_ID + 1))
        }

    @Test
    fun `a generated record's race week takes no fallback long run, and an external record's keeps it (RR-4)`() {
        // A label-less race week, the folder's second: easy 2, 8 and 2 mi before a 10K on its Saturday.
        val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val raceDate = start.plusDays(12)
        val easy = { miles: Double ->
            LeafStep(StepLabels.EASY, null, miles * METERS_PER_MILE, DistanceUnit.MI, DanielsMethod().bands(50.0).e, StepIntensity.ACTIVE)
        }
        val workouts =
            listOf(7 to 2.0, 9 to 8.0, 10 to 2.0).map { (day, miles) ->
                PlanWorkout(day.toLong(), APPLIED_ID, day, "Run", null, WorkoutDoc(listOf(easy(miles))))
            }
        val folder = FolderSnapshot(APPLIED_ID, "Spring", start)
        val kinds = { origin: String ->
            val record = PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name, raceDate = raceDate.toString(), origin = origin)
            AnalysisService.classify(folder, workouts, record).workouts.map { it.kind }
        }

        assertEquals(List(3) { WorkoutKind.EASY }, kinds(PlanOrigin.GENERATED), "a generated race week's easy runs")
        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.LONG, WorkoutKind.EASY), kinds(PlanOrigin.EXTERNAL), "an external one's")
        assertTrue(AnalysisService.classify(folder, workouts, null).external, "a folder without a record is external")
    }

    /** A Daniels record holding a Post-race intent and a 12.4 mi peak, written with [origin]. */
    private fun postRaceRecord(origin: String) =
        PlanRecord(
            APPLIED_ID,
            OWNER,
            OWNER,
            MethodId.DANIELS.name,
            peakCeiling = PEAK_M,
            origin = origin,
            planType = PlanType.POST_RACE.name,
        )

    /**
     * The owner's applied folder from this Monday, whose week from today holds an 8 km easy run and a 14 km long run: over
     * a 20 km stored peak; the owner's [activities] as listed.
     */
    private fun appliedFolderOverItsCeiling(
        activities: String = "[]",
        events: String = "[]",
        folderDescription: String? = null,
        folderAthleteId: String = OWNER,
    ) {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":$APPLIED_ID,"timezone":"UTC"}""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = activities)
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = events)
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":$APPLIED_ID,"athlete_id":"$folderAthleteId","name":"Recovery","start_date_local":"${monday}T00:00:00"${
                folderDescription?.let { ",\"description\":${JsonPrimitive(it)}" }.orEmpty()
            }}]""",
        )
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/workouts",
            body =
                listOf(1 to "Easy" to 8000, 2 to "Long" to 14000).joinToString(",", "[", "]") { (idName, metres) ->
                    val (id, name) = idName
                    """{"id":$id,"folder_id":$APPLIED_ID,"day":${id * 2 + 2},"name":"$name",""" +
                        """"workout_doc":{"steps":[{"text":"$name","distance":$metres}]}}"""
                },
        )
    }

    private companion object {
        const val OWNER = "i900041"
        const val APPLIED_ID = 77L
        const val PEAK_M = 20000.0
        const val MOVED_EVENT_ID = 5001L
    }
}
