package com.runningcoach.testing.upstream

import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AthleteTrainingAvailabilityDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalDto
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64

/** Path prefix of every intervals.icu API route; OAuth token exchange lives at [OAUTH_TOKEN_PATH] outside it. */
const val API_PREFIX = "/api/v1"
const val OAUTH_TOKEN_PATH = "/api/oauth/token"

/** Origin the fake answers for; adapters refuse every other host, so a test can never reach the network. */
const val FAKE_ORIGIN = "https://intervals.icu"

/**
 * A request as intervals.icu receives it. [path] is the full, still percent-encoded URL path (for example
 * `/api/v1/athlete/i1/events/7`); header names compare case-insensitively.
 */
data class UpstreamRequest(
    val method: String,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
) {
    /** [path] without [API_PREFIX], the form script matchers use. */
    val route: String get() = path.removePrefix(API_PREFIX)

    val isWrite: Boolean get() = method != "GET"

    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

data class UpstreamResponse(
    val status: Int,
    val body: String = "",
    val headers: Map<String, String> = JSON_HEADERS,
) {
    val isSuccess: Boolean get() = status in 200..299

    companion object {
        val JSON_HEADERS = mapOf("Content-Type" to "application/json")

        fun json(
            body: String,
            status: Int = 200,
        ) = UpstreamResponse(status, body)
    }
}

/** A dropped connection, DNS, TLS or CORS failure; adapters rethrow it as their platform's transport error. */
class UpstreamTransportFailure(
    message: String,
) : Exception(message)

/**
 * One request the fake received and, once [completed], what the caller got: an HTTP [status] or a transport [failure].
 * [servedStatus] is what the stateful fake itself answered, before any script replaced the response; [committed] is
 * true when that was a successful write whose change was kept.
 */
data class UpstreamExchange(
    val sequence: Int,
    val request: UpstreamRequest,
    val status: Int? = null,
    /** The body the caller got with [status]. */
    val responseBody: String? = null,
    val failure: String? = null,
    val completed: Boolean = false,
    val servedStatus: Int? = null,
    val committed: Boolean = false,
    val unknownFields: List<String> = emptyList(),
) {
    /** The write changed upstream state, whatever response (if any) the caller saw. */
    val landed: Boolean get() = committed
}

/**
 * A synthetic intervals.icu credential. [secret] is never a real key or token. It can read its [ownerId] and every
 * athlete in [coached]; an OAuth credential is refused (403) for a coached athlete who has not allowed coach apps.
 */
data class FakeCredential(
    val secret: String,
    val ownerId: String,
    val coached: Set<String> = emptySet(),
    val oauth: Boolean = false,
) {
    /** The exact `Authorization` header the desktop client sends for this credential. */
    val authorization: String
        get() = if (oauth) "Bearer $secret" else "Basic " + Base64.Default.encode("API_KEY:$secret".encodeToByteArray())

    override fun toString(): String = "FakeCredential(owner=$ownerId, oauth=$oauth, secret=***)"
}

data class FakeAthlete(
    val id: String,
    val name: String? = null,
    val timezone: String? = "Europe/London",
    val trainingAvailability: List<AthleteTrainingAvailabilityDto>? = null,
    /** intervals.icu Settings → Apps: whether OAuth apps authorised by a coach may read and write this athlete. */
    val allowsCoachApps: Boolean = true,
)

data class AppliedPlan(
    val folderId: Long,
    val startDate: String,
)

/** A pending single-use OAuth authorization code and the credential its exchange returns. */
data class FakeOAuthGrant(
    val clientId: String,
    val code: String,
    val verifier: String,
    val credential: FakeCredential,
    val scope: String = "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE",
)

/**
 * Everything the fake stores, as immutable values so a test can snapshot, compare or restore it. Calendar and library
 * maps are keyed by athlete id, then object id. Wellness records are raw JSON objects whose `id` is the date.
 */
data class UpstreamState(
    val athletes: Map<String, FakeAthlete> = emptyMap(),
    val credentials: List<FakeCredential> = emptyList(),
    val sportSettings: Map<String, List<SportSettingsDto>> = emptyMap(),
    val activities: Map<String, List<ActivityDto>> = emptyMap(),
    val activityIntervals: Map<String, List<IntervalDto>> = emptyMap(),
    val wellness: Map<String, List<JsonObject>> = emptyMap(),
    val events: Map<String, Map<Long, EventDto>> = emptyMap(),
    val folders: Map<String, Map<Long, FolderDto>> = emptyMap(),
    val folderExtraFields: Map<String, Map<Long, JsonObject>> = emptyMap(),
    val workouts: Map<String, Map<Long, WorkoutDto>> = emptyMap(),
    val trainingPlans: Map<String, AppliedPlan> = emptyMap(),
    val oauthGrants: List<FakeOAuthGrant> = emptyList(),
    val nextId: Long = 10_000,
) {
    fun withAthlete(athlete: FakeAthlete) = copy(athletes = athletes + (athlete.id to athlete))

    fun withCredential(credential: FakeCredential) = copy(credentials = credentials + credential)

    fun withSportSettings(
        athleteId: String,
        vararg settings: SportSettingsDto,
    ) = copy(sportSettings = sportSettings + (athleteId to sportSettings[athleteId].orEmpty() + settings))

    fun withActivities(
        athleteId: String,
        vararg added: ActivityDto,
    ) = copy(activities = activities + (athleteId to activities[athleteId].orEmpty() + added))

    fun withIntervals(
        activityId: String,
        intervals: List<IntervalDto>,
    ) = copy(activityIntervals = activityIntervals + (activityId to intervals))

    fun withWellness(
        athleteId: String,
        vararg records: JsonObject,
    ) = copy(wellness = wellness + (athleteId to wellness[athleteId].orEmpty() + records))

    fun withEvent(
        athleteId: String,
        event: EventDto,
    ) = copy(events = events + (athleteId to events[athleteId].orEmpty() + (event.id to event)))

    fun withoutEvent(
        athleteId: String,
        eventId: Long,
    ) = copy(events = events + (athleteId to events[athleteId].orEmpty() - eventId))

    /** Changes stored event [eventId] as another client (the intervals.icu UI, an integration) would. */
    fun editEvent(
        athleteId: String,
        eventId: Long,
        change: (EventDto) -> EventDto,
    ): UpstreamState = withEvent(athleteId, change(event(athleteId, eventId)))

    fun event(
        athleteId: String,
        eventId: Long,
    ): EventDto = requireNotNull(events[athleteId]?.get(eventId)) { "No event $eventId for $athleteId" }

    fun withFolder(
        ownerId: String,
        folder: FolderDto,
    ) = copy(folders = folders + (ownerId to folders[ownerId].orEmpty() + (folder.id to folder)))

    fun withFolderExtraFields(
        ownerId: String,
        folderId: Long,
        fields: JsonObject,
    ) = copy(folderExtraFields = folderExtraFields + (ownerId to folderExtraFields[ownerId].orEmpty() + (folderId to fields)))

    fun withWorkout(
        ownerId: String,
        workout: WorkoutDto,
    ) = copy(workouts = workouts + (ownerId to workouts[ownerId].orEmpty() + (workout.id to workout)))

    fun withoutWorkout(
        ownerId: String,
        workoutId: Long,
    ) = copy(workouts = workouts + (ownerId to workouts[ownerId].orEmpty() - workoutId))

    fun editWorkout(
        ownerId: String,
        workoutId: Long,
        change: (WorkoutDto) -> WorkoutDto,
    ): UpstreamState =
        withWorkout(ownerId, change(requireNotNull(workouts[ownerId]?.get(workoutId)) { "No workout $workoutId for $ownerId" }))

    fun withAppliedPlan(
        athleteId: String,
        plan: AppliedPlan?,
    ) = copy(trainingPlans = if (plan == null) trainingPlans - athleteId else trainingPlans + (athleteId to plan))

    fun withOAuthGrant(grant: FakeOAuthGrant) = copy(oauthGrants = oauthGrants + grant)

    /** Every event of [athleteId], ordered by start then id. */
    fun eventsOf(athleteId: String): List<EventDto> =
        events[athleteId]
            .orEmpty()
            .values
            .sortedWith(compareBy({ it.startDateLocal }, { it.id }))

    fun workoutsOf(
        ownerId: String,
        folderId: Long,
    ): List<WorkoutDto> =
        workouts[ownerId]
            .orEmpty()
            .values
            .filter { it.folderId == folderId }
            .sortedBy { it.id }

    /** The library that holds folder [folderId], whoever owns it. */
    fun folderOwner(folderId: Long): String? = folders.entries.firstOrNull { folderId in it.value }?.key
}

/** Optional behaviour that differs from a plain store; each default mirrors what the current client assumes. */
data class UpstreamOptions(
    /** The workouts endpoint has been seen returning other folders' workouts despite `folderId`; the client filters them. */
    val leakOtherFolderWorkouts: Boolean = false,
    /** Applying a plan adds one WORKOUT calendar event per folder workout, linked by plan folder and workout ids. */
    val materializeAppliedPlans: Boolean = true,
    /** The server parses workout descriptions into `workout_doc`; the fake does not, unless a test supplies a parser. */
    val workoutDoc: (description: String?) -> WorkoutDocDto? = { null },
)
