package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanAnchorStore
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.ZonePoint
import com.runningcoach.domain.formatPace
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestionsHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val folderStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    private val prefsFile by lazy { dir.resolve("preferences.json") }
    private var workoutsJson = "[]"
    private var failPlanRead = false

    init {
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/training-plan") {
            if (failPlanRead) {
                respondJson("{}", HttpStatusCode.BadRequest)
            } else {
                respondJson("""{"training_plan_id":$FOLDER_ID,"timezone":"UTC"}""")
            }
        }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$ATHLETE/folders",
            body = """[{"id":$FOLDER_ID,"name":"Spring block","start_date_local":"${folderStart}T00:00:00"}]""",
        )
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/workouts") { respondJson(workoutsJson) }
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/activities", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/events", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """{"id":"$ATHLETE"}""")
        // An injury score this morning makes the engine ask for an injury report.
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/wellness", body = """[{"id":"$today","injury":$INJURY_SCORE}]""")
    }

    /** A new store, session and holder on [prefsFile], as after an app restart. */
    private fun TestScope.holder(athletes: List<String> = listOf(ATHLETE)): SuggestionsHolder {
        val io = StandardTestDispatcher(testScheduler)
        val services = AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(prefsFile), clock, {}, {}, io, anchorStore)
        val session = AthleteSession(testClient(server), ATHLETE, athletes, services).also { lastSession = it }
        return SuggestionsHolder(session, AnalysisService(session), AcceptService(session, VerificationRunner(session)), backgroundScope)
    }

    private val anchorStore by lazy { PlanAnchorStore(dir.resolve("plan-anchors.json")) }
    private lateinit var lastSession: AthleteSession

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
            val holder = holder()
            holder.analyse().join()
            assertNotNull(
                holder.state.value.context
                    ?.accept,
                "${holder.state.value}",
            )
            val yesterday =
                Suggestion(
                    ruleId = RuleIds.rule(1),
                    reason = "Week over the ceiling.",
                    citation = "Daniels' Running Formula ch. 4",
                    targetWorkoutId = WORKOUT_ID,
                    targetDate = today.minusDays(1),
                    groupId = null,
                    writable = true,
                    before = WorkoutSnapshot("Easy 5.0 mi", null, "- Easy 50m"),
                    after = WorkoutSnapshot("Easy 4.0 mi", null, "- Easy 40m"),
                    currentValue = null,
                    proposedValue = null,
                    fingerprint = "yesterday",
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
            checkNotNull(AnchorSelector.candidates(emptyList(), emptySet(), listOf(DtoMapping.manualRace(race)), today).singleOrNull()),
        )

    private fun paceJson(band: PaceBand) = """"pace":{"start":${band.fastSecPerMi},"end":${band.slowSecPerMi},"units":"secs/mi"}"""

    private suspend fun TestScope.analysedOverCeiling(
        races: List<ManualRaceRecord> = emptyList(),
        pacedBy: ManualRaceRecord = recentRace,
        quality: Pair<String, PaceBand>? = null,
        easyPace: PaceBand? = null,
    ): AnalysisContext {
        val holder = overCeilingHolder(races, pacedBy, quality, easyPace)
        return assertNotNull(holder.state.value.context, "${holder.state.value}")
    }

    /**
     * A holder that analysed one week with an easy run and a long run paced at [easyPace], by default [pacedBy]'s E
     * band, over the ceiling, with a Daniels record asking for an earlier start, and [races] stored as the athlete's
     * results. [quality] adds a run of one step with that label and pace.
     */
    private suspend fun TestScope.overCeilingHolder(
        races: List<ManualRaceRecord> = emptyList(),
        pacedBy: ManualRaceRecord = recentRace,
        quality: Pair<String, PaceBand>? = null,
        easyPace: PaceBand? = null,
    ): SuggestionsHolder {
        val pace = paceJson(easyPace ?: DanielsMethod().bands(vdotOf(pacedBy)).e)
        val qualityRun =
            quality?.let { (label, band) ->
                """,{"id":$THRESHOLD_ID,"folder_id":$FOLDER_ID,"day":4,"name":"Session",""" +
                    """"workout_doc":{"steps":[{"text":"$label","distance":$THRESHOLD_M,${paceJson(band)}}]}}"""
            }
        workoutsJson =
            """[{"id":$EASY_ID,"folder_id":$FOLDER_ID,"day":5,"name":"Easy run",""" +
            """"workout_doc":{"steps":[{"text":"Easy","distance":$EASY_RUN_M,$pace}]}},""" +
            """{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":6,"name":"Long run",""" +
            """"workout_doc":{"steps":[{"text":"Long","distance":$LONG_RUN_M,$pace}]}}""" +
            qualityRun.orEmpty() + "]"
        val record =
            PlanRecord(
                folderId = FOLDER_ID,
                ownerId = ATHLETE,
                athleteId = ATHLETE,
                method = MethodId.DANIELS.name,
                requestedStartDate = folderStart.minusWeeks(1).toString(),
            )
        PreferencesStore(prefsFile).update {
            it.copy(
                plans = mapOf(FOLDER_ID.toString() to record),
                athletes =
                    mapOf(
                        ATHLETE to
                            AthleteSettings(
                                volumeCeilingMeters = CEILING_M,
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
    fun `with an anchor that matches the plan's paces a workout edit is writable`() =
        runTest {
            val context = analysedOverCeiling(races = listOf(recentRace))

            assertTrue(context.paceZonesKnown)
            assertTrue(context.suggestions.any { it.targetWorkoutId != null && it.writable }, "${context.suggestions}")
        }

    @Test
    fun `a plan paced from an older slower race is analysed against that race, not the newer one`() =
        runTest {
            val older = DanielsMethod().bands(vdotOf(olderSlowerRace))
            val context =
                analysedOverCeiling(
                    races = listOf(olderSlowerRace, recentRace),
                    pacedBy = olderSlowerRace,
                    quality = StepLabels.T to checkNotNull(older.t),
                )

            assertTrue(context.paceZonesKnown)
            assertEquals(vdotOf(olderSlowerRace), assertNotNull(context.accept).anchorVdot)
            assertTrue(context.suggestions.any { it.targetWorkoutId != null && it.writable }, "${context.suggestions}")
        }

    @Test
    fun `an easy-only plan paced from an older slower race is analysed against that race, though the newer one zones it alike`() =
        runTest {
            val context = analysedOverCeiling(races = listOf(olderSlowerRace, recentRace), pacedBy = olderSlowerRace)

            assertTrue(context.paceZonesKnown)
            assertEquals(vdotOf(olderSlowerRace), assertNotNull(context.accept).anchorVdot)
        }

    @Test
    fun `a plan carrying an applied injury-cut marker keeps its edits writable`() =
        runTest {
            val e = DanielsMethod().bands(vdotOf(recentRace)).e
            val context = analysedOverCeiling(races = listOf(recentRace), quality = "injury cut march first" to e)

            assertTrue(context.paceZonesKnown)
            assertTrue(context.suggestions.any { it.targetWorkoutId != null && it.writable }, "${context.suggestions}")
        }

    @Test
    fun `a paced step without a zone label cannot be checked, so every workout edit is advisory`() =
        runTest {
            val t = checkNotNull(DanielsMethod().bands(vdotOf(recentRace)).t)
            val context = analysedOverCeiling(races = listOf(recentRace), quality = "Tempo" to t)

            assertFalse(context.paceZonesKnown)
            val targeted = context.suggestions.filter { it.targetWorkoutId != null }
            assertTrue(targeted.isNotEmpty(), "${context.suggestions}")
            assertTrue(targeted.none { it.writable }, "$targeted")
        }

    @Test
    fun `a stored plan anchor is used after its race has aged out of the candidates`() =
        runTest {
            anchorStore.store(FOLDER_ID, vdotOf(olderSlowerRace))

            val context = analysedOverCeiling(pacedBy = olderSlowerRace)

            assertTrue(context.paceZonesKnown)
            assertEquals(vdotOf(olderSlowerRace), context.planAnchorVdot)
            assertTrue(context.suggestions.any { it.targetWorkoutId != null && it.writable }, "${context.suggestions}")
        }

    @Test
    fun `an imported plan with its own pace ranges becomes writable once the user chooses its anchor`() =
        runTest {
            val e = DanielsMethod().bands(vdotOf(recentRace)).e
            val custom = PaceBand(e.fastSecPerMi - CUSTOM_RANGE_SEC, e.slowSecPerMi + CUSTOM_RANGE_SEC)
            val holder = overCeilingHolder(races = listOf(recentRace), easyPace = custom)
            assertFalse(checkNotNull(holder.state.value.context).paceZonesKnown)

            holder.chooseAnchor(vdotOf(recentRace)).join()

            val context = assertNotNull(holder.state.value.context, "${holder.state.value}")
            assertTrue(context.paceZonesKnown)
            assertTrue(context.suggestions.any { it.targetWorkoutId != null && it.writable }, "${context.suggestions}")
            assertEquals(vdotOf(recentRace), anchorStore.anchorOf(FOLDER_ID))
        }

    @Test
    fun `threshold advice uses the current fitness anchor, not the older anchor the plan was paced from`() =
        runTest {
            anchorStore.store(FOLDER_ID, vdotOf(olderSlowerRace))

            val context = analysedOverCeiling(races = listOf(recentRace), pacedBy = olderSlowerRace)

            val threshold = context.suggestions.single { it.ruleId == RuleIds.THRESHOLD }
            assertEquals(formatPace(Vdot.paceSecPerMi(vdotOf(recentRace), ZonePoint.T)) + "/mi", threshold.proposedValue)
            assertEquals(vdotOf(olderSlowerRace), context.planAnchorVdot)
        }

    @Test
    fun `without a fitness anchor no workout edit is writable`() =
        runTest {
            val context = analysedOverCeiling()

            assertFalse(context.paceZonesKnown)
            val targeted = context.suggestions.filter { it.targetWorkoutId != null }
            assertTrue(targeted.isNotEmpty(), "${context.suggestions}")
            assertTrue(targeted.none { it.writable }, "$targeted")
        }

    @Test
    fun `an anchor whose bands read a T-labelled step as easy makes every workout edit advisory`() =
        runTest {
            val e = DanielsMethod().bands(vdotOf(recentRace)).e
            val context = analysedOverCeiling(races = listOf(recentRace), quality = StepLabels.T to e)

            assertFalse(context.paceZonesKnown)
            val targeted = context.suggestions.filter { it.targetWorkoutId != null }
            assertTrue(targeted.isNotEmpty(), "${context.suggestions}")
            assertTrue(targeted.none { it.writable }, "$targeted")
        }

    @Test
    fun `the accept context carries the raw long-run violation count and the folder's own start date`() =
        runTest {
            val accept = assertNotNull(analysedOverCeiling().accept)

            // One violating week, which the method's exceptions would exempt from the flagged count.
            assertEquals(1, accept.preEditLongRunFlagged)
            assertEquals(folderStart, accept.preEditStartDate)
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
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/$WORKOUT_ID", body = """{"id":$WORKOUT_ID}""")
            server.on(HttpMethod.Put, "/athlete/$ATHLETE/training-plan") { respondJson(server.requests.last().body) }
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},""" +
                """"name":"Easy 5.0 mi","description":"- Easy 50m"}]"""
            val holder = holder(athletes = listOf(ATHLETE, OTHER_ATHLETE))
            holder.analyse().join()

            val job = holder.accept(edit(today))
            lastSession.select(OTHER_ATHLETE)
            job.join()

            val writes = server.writes().map { it.method to it.path }
            assertTrue("PUT" to "/athlete/$ATHLETE/workouts/$WORKOUT_ID" in writes, "$writes")
            assertTrue("PUT" to "/athlete/$ATHLETE/training-plan" in writes, "$writes")
            assertTrue(server.requests.none { OTHER_ATHLETE in it.path && it.method != "GET" }, "${server.requests}")
        }

    @Test
    fun `an accept that wrote the workout before failing analyses again so no stale edit stays listed`() =
        runTest {
            val record = PlanRecord(folderId = FOLDER_ID, ownerId = ATHLETE, athleteId = ATHLETE, method = MethodId.DANIELS.name)
            PreferencesStore(prefsFile).update { it.copy(plans = mapOf(FOLDER_ID.toString() to record)) }
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/$WORKOUT_ID", body = """{"id":$WORKOUT_ID}""")
            // Dated today and read as the edit's `before`, so the accept's staleness check passes.
            workoutsJson =
                """[{"id":$WORKOUT_ID,"folder_id":$FOLDER_ID,"day":${folderStart.until(today).days},""" +
                """"name":"Easy 5.0 mi","description":"- Easy 50m"}]"""
            val holder = holder()
            holder.analyse().join()
            val wellnessReads = { server.requests.count { it.path == "/athlete/$ATHLETE/wellness" } }
            val before = wellnessReads()

            // The training-plan PUT is unrouted, so it fails after the workout PUT went through.
            holder.accept(edit(today)).join()

            val result = assertIs<AcceptResult.Failure>(holder.state.value.result, "${holder.state.value}")
            assertTrue(result.written.isNotEmpty())
            assertEquals(before + 1, wellnessReads())
        }

    private fun edit(date: LocalDate) =
        Suggestion(
            ruleId = RuleIds.rule(1),
            reason = "Week over the ceiling.",
            citation = "Daniels' Running Formula ch. 4",
            targetWorkoutId = WORKOUT_ID,
            targetDate = date,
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
        const val CUSTOM_RANGE_SEC = 12.0
        const val OTHER_ATHLETE = "i900012"
    }
}
