package com.runningcoach.testing

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wireText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * A synthetic athlete [athleteId] on [server] with no plan applied and one workout an outside AI tool put on the calendar,
 * event [EVENT_ID]: an easy run paced far too fast for them (DOMAIN "Calendar workouts"). Six weeks of 40 km are on
 * record, and [settings] holds a 5K of 21:57 entered by hand, about VDOT 45. The event is stateful: a PUT changes its name
 * and description, and intervals.icu reads its steps back from the text.
 */
class LooseCalendar(
    private val server: FakeIntervalsServer,
    private val athleteId: String,
    private val today: LocalDate,
) {
    var name = "Easy Run"
    var description = "Easy, conversational.\n\n- Easy 8km 4:30/km-4:40/km Pace"
    var date: LocalDate = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)
    var planFolderId: Long? = null

    // How many event PUTs in a row answer 503 once applied, and whether a PUT is ignored.
    var failingPuts = 0
    var putIgnored = false
    val puts = mutableListOf<Pair<String, String>>()

    /** The current easy band's text, which a re-paced step is written at. */
    val easyBand: String = DanielsMethod().bands(Vdot.vdot(FIVE_K_M, FIVE_K_SEC)).e.wireText(DistanceUnit.KM)

    /** The athlete's settings: the hand-entered 5K their current fitness is read from. */
    val settings = AthleteSettings(manualRaceResults = listOf(ManualRaceRecord("${today.minusDays(10)}", FIVE_K_M, FIVE_K_SEC)))

    init {
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/training-plan", body = """{"training_plan_id":null,"timezone":"UTC"}""")
        server.onJson(HttpMethod.Get, "/athlete/$athleteId", body = """{"id":"$athleteId"}""")
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/folders", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/activities", body = history())
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/wellness", body = "[]")
        server.on(HttpMethod.Get, "/athlete/$athleteId/events") { respondJson("[${eventJson()}]") }
        server.on(HttpMethod.Put, "/athlete/$athleteId/events/$EVENT_ID") {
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

    private fun eventJson(): String {
        val doc = IntervalsJson.encodeToString(WorkoutDocDto.serializer(), IcuText.docDto(description, bothAmounts = true))
        val link = planFolderId?.let { ""","plan_folder_id":$it""" }.orEmpty()
        return """{"id":$EVENT_ID,"category":"WORKOUT","type":"Run","start_date_local":"${date}T00:00:00",""" +
            """"name":${JsonPrimitive(name)},"description":${JsonPrimitive(description)},"workout_doc":$doc$link}"""
    }

    private fun history(): String =
        (1..HISTORY_WEEKS)
            .flatMap { w ->
                val monday = mondayOnOrBefore(today).minusWeeks(w.toLong())
                listOf(1 to 6, 2 to 8, 3 to 6, 5 to 8, 6 to 12).map { (day, km) ->
                    val run = monday.plusDays(day.toLong())
                    """{"id":"r$run","start_date_local":"${run}T07:00:00","type":"Run","distance":${km * 1000},""" +
                        """"moving_time":${km * EASY_SEC_PER_KM},"elapsed_time":${km * EASY_SEC_PER_KM}}"""
                }
            }.joinToString(",", "[", "]")

    companion object {
        const val EVENT_ID = 9100L

        /** Every PUT attempt the client makes before it gives up on a transient failure. */
        const val PUT_ATTEMPTS = 5
        private const val FIVE_K_M = 5000.0
        private const val FIVE_K_SEC = 1317.0
        private const val HISTORY_WEEKS = 6
        private const val EASY_SEC_PER_KM = 340
    }
}
