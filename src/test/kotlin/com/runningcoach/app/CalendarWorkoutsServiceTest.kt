package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wireText
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An athlete with no plan applied and a week of workouts an outside AI tool put on the calendar (DOMAIN "Calendar
 * workouts"): the analysis checks them, and Accept edits the one calendar event, nothing else. Synthetic athlete only.
 */
class CalendarWorkoutsServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }
    private val easyBand = DanielsMethod().bands(Vdot.vdot(FIVE_K_M, FIVE_K_SEC)).e.wireText(DistanceUnit.KM)
    private val date = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)

    /** The athlete's one calendar workout, as intervals.icu holds it: an easy run paced far too fast for them. */
    private inner class Calendar {
        var name = "Easy Run"
        var description = "Easy, conversational.\n\n- Easy 8km 4:30/km-4:40/km Pace"
        var date = this@CalendarWorkoutsServiceTest.date
        var planFolderId: Long? = null

        // How many event PUTs in a row answer 503 once applied, and whether a PUT is ignored.
        var failingPuts = 0
        var putIgnored = false
        val puts = mutableListOf<Pair<String, String>>()

        init {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":null,"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = history())
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.on(HttpMethod.Get, "/athlete/$OWNER/events") { respondJson("[${eventJson()}]") }
            server.on(HttpMethod.Put, "/athlete/$OWNER/events/$EVENT_ID") {
                val body = Json.parseToJsonElement(server.requests.last().body).jsonObject
                val sent = body["name"]!!.jsonPrimitive.content to body["description"]!!.jsonPrimitive.content
                puts += sent
                if (!putIgnored) {
                    name = sent.first
                    description = sent.second
                }
                if (failingPuts > 0) {
                    failingPuts--
                    return@on respondJson("{}", HttpStatusCode.ServiceUnavailable)
                }
                respondJson(eventJson())
            }
        }

        fun eventJson(): String {
            val doc = IntervalsJson.encodeToString(WorkoutDocDto.serializer(), IcuText.docDto(description, bothAmounts = true))
            val link = planFolderId?.let { ""","plan_folder_id":$it""" }.orEmpty()
            return """{"id":$EVENT_ID,"category":"WORKOUT","type":"Run","start_date_local":"${date}T00:00:00",""" +
                """"name":${JsonPrimitive(name)},"description":${JsonPrimitive(description)},"workout_doc":$doc$link}"""
        }
    }

    // Six weeks of 40 km; the fitness anchor is a 5K of 21:57 entered by hand (VDOT about 45).
    private fun history(): String =
        (1..6)
            .flatMap { w ->
                val monday = mondayOnOrBefore(today).minusWeeks(w.toLong())
                listOf(1 to 6, 2 to 8, 3 to 6, 5 to 8, 6 to 12).map { (day, km) ->
                    val run = monday.plusDays(day.toLong())
                    """{"id":"r$run","start_date_local":"${run}T07:00:00","type":"Run","distance":${km * 1000},""" +
                        """"moving_time":${km * 340},"elapsed_time":${km * 340}}"""
                }
            }.joinToString(",", "[", "]")

    private suspend fun TestScope.session(): AthleteSession {
        store.update {
            it.copy(
                ownerAthleteId = OWNER,
                athletes =
                    mapOf(
                        OWNER to
                            AthleteSettings(manualRaceResults = listOf(ManualRaceRecord("${today.minusDays(10)}", FIVE_K_M, FIVE_K_SEC))),
                    ),
            )
        }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        return AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
    }

    private fun pace(context: AnalysisContext): Suggestion = context.suggestions.single { it.ruleId == RuleIds.PACE }

    @Test
    fun `with no plan applied the calendar workouts are checked, and the fix is a calendar edit labelled as such`() =
        runTest {
            Calendar()
            val session = session()

            val context = AnalysisService(session).analyse(null, null)

            assertNull(context.folderId)
            val check = assertNotNull(context.calendar)
            assertEquals(1, check.upcoming)
            assertEquals(false, check.withPlan)
            val suggestion = pace(context)
            assertTrue(suggestion.calendarWorkout && suggestion.writable, suggestion.reason)
            assertEquals(SuggestionAction.CalendarEdit, suggestion.action)
            assertEquals(ProposedChange.REPACE, suggestion.change)
            assertEquals(EVENT_ID, suggestion.targetWorkoutId)
            session.close()
        }

    @Test
    fun `Accept PUTs that calendar event's name and text alone, reads it back, and writes no plan, folder or workout`() =
        runTest {
            val calendar = Calendar()
            val session = session()
            val context = AnalysisService(session).analyse(null, null)
            val suggestion = pace(context)

            val result = AcceptService(session, VerificationRunner(session)).acceptCalendar(suggestion, checkNotNull(context.calendar))

            assertIs<AcceptResult.Success>(result)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "$EVENT_ID")), result.written)
            assertEquals(listOf("PUT /athlete/$OWNER/events/$EVENT_ID"), server.writes().map { "${it.method} ${it.path}" })
            val body = Json.parseToJsonElement(server.writes().single().body).jsonObject
            assertEquals(setOf("name", "description"), body.keys)
            // The note and the line's own amount are kept; only the pace changes.
            assertEquals("Easy, conversational.\n\n- Easy 8km $easyBand Pace intensity=active", calendar.description)
            session.close()
        }

    @Test
    fun `an event changed in intervals icu since the analysis, or linked to a plan since, is refused as stale with nothing written`() =
        runTest {
            val calendar = Calendar()
            val session = session()
            val context = AnalysisService(session).analyse(null, null)
            val accept = AcceptService(session, VerificationRunner(session))

            calendar.description = calendar.description.replace("8km", "10km")
            assertEquals(AcceptResult.Stale, accept.acceptCalendar(pace(context), checkNotNull(context.calendar)))
            calendar.description = calendar.description.replace("10km", "8km")
            calendar.planFolderId = 7
            assertEquals(AcceptResult.Stale, accept.acceptCalendar(pace(context), checkNotNull(context.calendar)))

            assertEquals(emptyList(), server.writes())
            session.close()
        }

    @Test
    fun `settings changed since the analysis make the Accept stale`() =
        runTest {
            Calendar()
            val session = session()
            val context = AnalysisService(session).analyse(null, null)
            store.update { p -> p.withAthlete(OWNER) { it.copy(volumeCeilingMeters = 30_000.0) } }

            val result = AcceptService(session, VerificationRunner(session)).acceptCalendar(pace(context), checkNotNull(context.calendar))

            assertEquals(AcceptResult.Stale, result)
            assertEquals(emptyList(), server.writes())
            session.close()
        }

    @Test
    fun `a PUT that failed after it may have landed is restored to the text before, as it still held the edit`() =
        runTest {
            val calendar = Calendar()
            val session = session()
            val context = AnalysisService(session).analyse(null, null)
            val suggestion = pace(context)
            // Every retry of the PUT fails, each after it landed; the restore that follows is answered.
            calendar.failingPuts = PUT_ATTEMPTS

            val result = AcceptService(session, VerificationRunner(session)).acceptCalendar(suggestion, checkNotNull(context.calendar))

            assertIs<AcceptResult.Failure>(result)
            assertTrue("Restored calendar event $EVENT_ID" in result.message, result.message)
            assertEquals(suggestion.before?.text, calendar.description)
            assertEquals(suggestion.before?.text, calendar.puts.last().second)
            session.close()
        }

    @Test
    fun `a read-back that does not hold the edit is not restored over what intervals icu holds`() =
        runTest {
            val calendar = Calendar()
            val session = session()
            val context = AnalysisService(session).analyse(null, null)
            calendar.putIgnored = true

            val result = AcceptService(session, VerificationRunner(session)).acceptCalendar(pace(context), checkNotNull(context.calendar))

            assertIs<AcceptResult.Failure>(result)
            assertTrue("did not read back as written" in result.message, result.message)
            // The event still held the text before the edit, so nothing was sent back.
            assertEquals(1, calendar.puts.size)
            session.close()
        }

    private companion object {
        const val OWNER = "i700001"
        const val EVENT_ID = 9100L
        const val PUT_ATTEMPTS = 5
        const val FIVE_K_M = 5000.0
        const val FIVE_K_SEC = 1317.0
    }
}
