package com.runningcoach.testing

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsClient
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * A synthetic athlete [athleteId] on [server] with no plan applied and workouts an outside AI tool put on the calendar
 * (DOMAIN "Calendar workouts"): by default one, [EVENT_ID], an easy run paced far too fast for them. Six weeks of 40 km
 * are on record (none with [history] false), and [settings] holds a 5K of 21:57 entered by hand, about VDOT 45. The
 * calendar is stateful: a PUT changes an event's name and description, intervals.icu reads its steps back from the text,
 * and GET /events lists only the events its `oldest` to `newest` range holds. Each event PUT and GET takes the next
 * scripted outcome from [puts] and [gets], else answers as asked; a PUT carrying `start_date_local` moves the event to
 * that date (DOMAIN "Moving and deleting calendar workouts"), and a DELETE removes it, taking the next outcome from
 * [deletes]. With [plan], that plan's folder and workouts are the owner's (the athlete themself), and, applied
 * ([Plan.applied]), [planEvents] puts each of its workouts on the calendar, linked to it. A workout PUT changes its name
 * and description ([workoutText]), taking the next scripted outcome from [workoutPuts] as an event PUT takes one from
 * [puts]. With [ranToday] the athlete has a run dated today; [timezone] is their time zone as intervals.icu sends it.
 */
class LooseCalendar(
    private val server: FakeIntervalsServer,
    private val athleteId: String,
    private val today: LocalDate,
    history: Boolean = true,
    private val plan: Plan? = null,
    ranToday: Boolean = false,
    timezone: String = "UTC",
    /** The athlete's intervals.icu `measurement_preference`, none when null. */
    measurementPreference: String? = null,
) {
    /**
     * A plan: folder [folderId] from the Monday [start], its [workouts] by day offset, name and description; applied, with
     * its events on the calendar, unless [applied] is false. The workouts of [stepsOnly], by index, are served with their
     * steps alone and no description, as intervals.icu reads them back, both amounts on each step, until one is written.
     */
    class Plan(
        val folderId: Long,
        val start: LocalDate,
        val workouts: List<Triple<Int, String, String>>,
        val otherFolder: Long? = null,
        val applied: Boolean = true,
        val stepsOnly: Set<Int> = emptySet(),
    ) {
        /** Workout id of [workouts]' [i]th. */
        fun workoutId(i: Int): Long = WORKOUT_BASE + i
    }

    /** One calendar event, as intervals.icu holds it. */
    class Event(
        val id: Long,
        var date: LocalDate,
        var name: String,
        var description: String?,
        var type: String? = "Run",
        var category: String = "WORKOUT",
        var planFolderId: Long? = null,
        var planWorkoutId: Long? = null,
        var time: String = "00:00:00",
        var distanceM: Double? = null,
        /** `end_date_local` as intervals.icu holds it, a local date-time; none for most workouts. */
        var end: String? = null,
    )

    /** How the next PUT answers: applied or not, and with what. */
    enum class Put { OK, IGNORED, REJECT, FAIL_APPLIED, FAIL_IGNORED, LOST_APPLIED, LOST_IGNORED }

    val events =
        mutableListOf(
            Event(EVENT_ID, mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY), "Easy Run", FAST_EASY),
        )

    /** The event Accept targets. */
    val event: Event get() = events.single { it.id == EVENT_ID }

    /** Scripted PUT outcomes, one per request (a retry takes the next); OK once empty. */
    val puts = ArrayDeque<Put>()

    /** Scripted workout PUT outcomes, one per request (a retry takes the next); OK once empty. */
    val workoutPuts = ArrayDeque<Put>()

    /** Scripted GET /events steps, one per request: false answers HTTP 400; true answers, after any change it made. */
    val gets = ArrayDeque<(LooseCalendar) -> Boolean>()

    /** Each PUT of a name and description as sent: event id, name and description. */
    val sent = mutableListOf<Triple<Long, String, String>>()

    /** Each PUT of a date as sent: event id and its body, as JSON. */
    val datesSent = mutableListOf<Pair<Long, String>>()

    /** Scripted DELETE outcomes, one per request (a retry takes the next); OK once empty. */
    val deletes = ArrayDeque<Put>()

    /** Each DELETE as sent, by event id. */
    val deleted = mutableListOf<Long>()

    /**
     * Holds the next event PUT, once applied, until completed, or with [holdPutNumber] the event PUT of that number in
     * [sent], from 1; [putStarted] completes when it is held.
     */
    var releasePut: CompletableDeferred<Unit>? = null
    var holdPutNumber: Int? = null
    val putStarted = CompletableDeferred<Unit>()

    /** The applied plan's workouts as intervals.icu holds them, by id: name and description. */
    private val planWorkouts: MutableMap<Long, Pair<String, String>> =
        plan
            ?.workouts
            ?.mapIndexed { i, (_, name, text) -> plan.workoutId(i) to (name to text) }
            ?.toMap(LinkedHashMap())
            ?: LinkedHashMap()

    /** The applied plan's workouts served with their steps alone, by id, until written. */
    private val stepsOnly: MutableSet<Long> = plan?.stepsOnly?.map(plan::workoutId)?.toMutableSet() ?: mutableSetOf()

    /** Workout [workoutId]'s description as intervals.icu now holds it. */
    fun workoutText(workoutId: Long): String? = planWorkouts[workoutId]?.second

    /** Gives workout [workoutId] the description [text], as an edit made in intervals.icu does. */
    fun editWorkout(
        workoutId: Long,
        text: String,
    ) {
        planWorkouts[workoutId] = planWorkouts.getValue(workoutId).first to text
    }

    /** The current easy band's text, which a re-paced step is written at. */
    val easyBand: String = DanielsMethod().bands(Vdot.vdot(FIVE_K_M, FIVE_K_SEC)).e.wireText(DistanceUnit.KM)

    /** The athlete's settings: the hand-entered 5K their current fitness is read from. */
    val settings = AthleteSettings(manualRaceResults = listOf(ManualRaceRecord("${today.minusDays(10)}", FIVE_K_M, FIVE_K_SEC)))

    init {
        val applied =
            plan
                ?.takeIf { it.applied }
                ?.let { """{"training_plan_id":${it.folderId},"training_plan_start_date":"${it.start}","timezone":"$timezone"}""" }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$athleteId/training-plan",
            body =
                applied ?: """{"training_plan_id":null,"timezone":"$timezone"}""",
        )
        val preference = measurementPreference?.let { ""","measurement_preference":"$it"""" }.orEmpty()
        server.onJson(HttpMethod.Get, "/athlete/$athleteId", body = """{"id":"$athleteId"$preference}""")
        val folders =
            plan
                ?.let { p -> listOfNotNull(p.folderId, p.otherFolder) }
                .orEmpty()
                .joinToString(",", "[", "]") {
                    """{"id":$it,"athlete_id":"$athleteId","name":"Plan $it","start_date_local":"${plan!!.start}T00:00:00"}"""
                }
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/folders", body = folders)
        server.on(HttpMethod.Get, "/athlete/$athleteId/workouts") { respondJson(plan?.let(::workoutsJson) ?: "[]") }
        server.on(HttpMethod.Put, "/athlete/$athleteId/workouts/\\d+") { request ->
            val id =
                request.url.encodedPath
                    .substringAfterLast('/')
                    .toLong()
            val current = planWorkouts[id] ?: return@on respondJson("{}", HttpStatusCode.NotFound)
            val body = Json.parseToJsonElement(request.bodyText()).jsonObject
            val outcome = workoutPuts.removeFirstOrNull() ?: Put.OK
            if (outcome in APPLIED) {
                planWorkouts[id] = (body["name"]?.jsonPrimitive?.content ?: current.first) to
                    (body["description"]?.jsonPrimitive?.content ?: current.second)
                stepsOnly -= id
            }
            when (outcome) {
                Put.OK, Put.IGNORED ->
                    respondJson(
                        workoutJson(checkNotNull(plan), plan.workouts.indices.single { plan.workoutId(it) == id }),
                    )
                Put.REJECT -> respondJson("{}", HttpStatusCode.BadRequest)
                Put.FAIL_APPLIED, Put.FAIL_IGNORED -> respondJson("{}", HttpStatusCode.ServiceUnavailable)
                Put.LOST_APPLIED, Put.LOST_IGNORED -> throw IOException("timed out")
            }
        }
        plan?.takeIf { it.applied }?.let { events += planEvents(it) }
        val runs = listOfNotNull(history().takeIf { history }?.removeSurrounding("[", "]"), todayRun().takeIf { ranToday })
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/activities", body = runs.joinToString(",", "[", "]"))
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/wellness", body = "[]")
        server.on(HttpMethod.Get, "/athlete/$athleteId/events") { request ->
            val answer = gets.removeFirstOrNull()?.invoke(this@LooseCalendar) ?: true
            if (!answer) return@on respondJson("{}", HttpStatusCode.BadRequest)
            val oldest = request.url.parameters["oldest"]?.let(LocalDate::parse) ?: LocalDate.MIN
            val newest = request.url.parameters["newest"]?.let(LocalDate::parse) ?: LocalDate.MAX
            // By start date alone, as intervals.icu lists them (AC 148): a span that began earlier is not listed.
            respondJson(events.filter { it.date in oldest..newest }.joinToString(",", "[", "]", transform = ::json))
        }
        server.on(HttpMethod.Put, "/athlete/$athleteId/events/\\d+") { request ->
            val id =
                request.url.encodedPath
                    .substringAfterLast('/')
                    .toLong()
            val raw = request.bodyText()
            val body = Json.parseToJsonElement(raw).jsonObject
            val name = body["name"]?.jsonPrimitive?.content
            val text = body["description"]?.jsonPrimitive?.content
            val start = body["start_date_local"]?.jsonPrimitive?.content
            val end = body["end_date_local"]?.jsonPrimitive?.content
            if (name != null && text != null) sent += Triple(id, name, text)
            if (start != null) datesSent += id to raw
            val outcome = puts.removeFirstOrNull() ?: Put.OK
            val target = events.firstOrNull { it.id == id } ?: return@on respondJson("{}", HttpStatusCode.NotFound)
            if (outcome in APPLIED) {
                name?.let { target.name = it }
                text?.let { target.description = it }
                start?.let {
                    target.date = LocalDate.parse(it.take(DATE_LENGTH))
                    target.time = it.drop(DATE_LENGTH + 1)
                }
                end?.let { target.end = it }
            }
            releasePut?.takeIf { holdPutNumber.let { n -> n == null || n == sent.size } }?.let {
                releasePut = null
                putStarted.complete(Unit)
                it.await()
            }
            when (outcome) {
                Put.OK, Put.IGNORED -> respondJson(json(target))
                Put.REJECT -> respondJson("{}", HttpStatusCode.BadRequest)
                Put.FAIL_APPLIED, Put.FAIL_IGNORED -> respondJson("{}", HttpStatusCode.ServiceUnavailable)
                Put.LOST_APPLIED, Put.LOST_IGNORED -> throw IOException("timed out")
            }
        }
    }

    init {
        server.on(HttpMethod.Delete, "/athlete/$athleteId/events/\\d+") { request ->
            val id =
                request.url.encodedPath
                    .substringAfterLast('/')
                    .toLong()
            deleted += id
            val outcome = deletes.removeFirstOrNull() ?: Put.OK
            val target = events.firstOrNull { it.id == id } ?: return@on respondJson("{}", HttpStatusCode.NotFound)
            if (outcome in setOf(Put.OK, Put.FAIL_APPLIED, Put.LOST_APPLIED)) events.remove(target)
            when (outcome) {
                Put.OK, Put.IGNORED -> respondJson("{}")
                Put.REJECT -> respondJson("{}", HttpStatusCode.BadRequest)
                Put.FAIL_APPLIED, Put.FAIL_IGNORED -> respondJson("{}", HttpStatusCode.ServiceUnavailable)
                Put.LOST_APPLIED, Put.LOST_IGNORED -> throw IOException("timed out")
            }
        }
    }

    /** Scripts every attempt of the next PUT, retries included, to answer [outcome]. */
    fun failEveryAttempt(outcome: Put) = repeat(IntervalsClient.MAX_ATTEMPTS) { puts += outcome }

    /** Scripts every attempt of the next workout PUT, retries included, to answer [outcome]. */
    fun failEveryWorkoutAttempt(outcome: Put) = repeat(IntervalsClient.MAX_ATTEMPTS) { workoutPuts += outcome }

    private fun json(e: Event): String {
        val doc =
            e.description?.let { IcuText.docDto(it, bothAmounts = true) }?.takeIf { it.steps.isNotEmpty() }?.let {
                ""","workout_doc":${IntervalsJson.encodeToString(WorkoutDocDto.serializer(), it)}"""
            }
        val link =
            e.planFolderId?.let { ""","plan_folder_id":$it""" }.orEmpty() +
                e.planWorkoutId?.let { ""","plan_workout_id":$it""" }.orEmpty()
        val type = e.type?.let { ""","type":"$it"""" }.orEmpty()
        val distance = e.distanceM?.let { ""","distance":$it""" }.orEmpty() + e.end?.let { ""","end_date_local":"$it"""" }.orEmpty()
        return """{"id":${e.id},"category":"${e.category}"$type$distance,"start_date_local":"${e.date}T${e.time}",""" +
            """"name":${JsonPrimitive(e.name)},"description":${JsonPrimitive(e.description)}${doc.orEmpty()}$link}"""
    }

    private fun planEvents(p: Plan): List<Event> =
        p.workouts.mapIndexed { i, (day, name, text) ->
            Event(
                PLAN_EVENT_BASE + i,
                p.start.plusDays(day.toLong()),
                name,
                text,
                planFolderId = p.folderId,
                planWorkoutId = p.workoutId(i),
            )
        }

    private fun workoutsJson(p: Plan): String = p.workouts.indices.joinToString(",", "[", "]") { workoutJson(p, it) }

    /** [p]'s [i]th workout as intervals.icu now holds it: its steps read back from its text, with it unless [stepsOnly]. */
    private fun workoutJson(
        p: Plan,
        i: Int,
    ): String {
        val (name, text) = planWorkouts.getValue(p.workoutId(i))
        val doc = IntervalsJson.encodeToString(WorkoutDocDto.serializer(), IcuText.docDto(text, bothAmounts = true))
        val description = JsonPrimitive(text.takeIf { p.workoutId(i) !in stepsOnly })
        return """{"id":${p.workoutId(i)},"folder_id":${p.folderId},"day":${p.workouts[i].first},"name":${JsonPrimitive(name)},""" +
            """"description":$description,"workout_doc":$doc}"""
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

    private fun todayRun(): String =
        """{"id":"rtoday","start_date_local":"${today}T07:00:00","type":"Run","distance":5000,""" +
            """"moving_time":${5 * EASY_SEC_PER_KM},"elapsed_time":${5 * EASY_SEC_PER_KM}}"""

    companion object {
        const val EVENT_ID = 9100L

        /** The PUT outcomes that change what intervals.icu holds. */
        private val APPLIED = setOf(Put.OK, Put.FAIL_APPLIED, Put.LOST_APPLIED)

        private const val DATE_LENGTH = 10
        private const val PLAN_EVENT_BASE = 9200L
        private const val WORKOUT_BASE = 300L

        /** The default event's text: a note, then 8 km of easy running paced far faster than the athlete's easy band. */
        const val FAST_EASY = "Easy, conversational.\n\n- Easy 8km 4:30/km-4:40/km Pace"
        private const val FIVE_K_M = 5000.0
        private const val FIVE_K_SEC = 1317.0
        private const val HISTORY_WEEKS = 6
        private const val EASY_SEC_PER_KM = 340
    }
}
