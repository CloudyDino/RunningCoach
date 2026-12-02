package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SuggestionsHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val folderStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    private val prefsFile by lazy { dir.resolve("preferences.json") }

    init {
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/training-plan", body = """{"training_plan_id":$FOLDER_ID,"timezone":"UTC"}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$ATHLETE/folders",
            body = """[{"id":$FOLDER_ID,"name":"Spring block","start_date_local":"${folderStart}T00:00:00"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/workouts", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/activities", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/events", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """{"id":"$ATHLETE"}""")
        // An injury score this morning makes the engine ask for an injury report.
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/wellness", body = """[{"id":"$today","injury":$INJURY_SCORE}]""")
    }

    /** A new store, session and holder on [prefsFile], as after an app restart. */
    private fun TestScope.holder(): SuggestionsHolder {
        val io = StandardTestDispatcher(testScheduler)
        val services = AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(prefsFile), clock, {}, {}, io)
        val session = AthleteSession(testClient(server), ATHLETE, listOf(ATHLETE), services)
        return SuggestionsHolder(session, AnalysisService(session), AcceptService(session, VerificationRunner(session)), backgroundScope)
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

    private companion object {
        const val ATHLETE = "i900011"
        const val FOLDER_ID = 400L
        const val WORKOUT_ID = 4000L
        const val INJURY_SCORE = 3
    }
}
