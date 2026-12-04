package com.runningcoach.app

import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals

/**
 * AnalysisService judges a written plan by the intent its own generated record holds, and an external plan by none
 * (SPEC AC 180, 183, 187; PLAN 1.10 "An external record never yields an intent").
 */
class AnalysisServiceIntentTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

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
            assertEquals(listOf(1L), rule1(PlanOrigin.EXTERNAL).map { it.targetWorkoutId })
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

    /** The owner's applied folder from this Monday, whose week from today holds an 8 km easy run and a 14 km long run: over a 20 km stored peak. */
    private fun appliedFolderOverItsCeiling() {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":$APPLIED_ID,"timezone":"UTC"}""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":$APPLIED_ID,"name":"Recovery","start_date_local":"${monday}T00:00:00"}]""",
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
    }
}
