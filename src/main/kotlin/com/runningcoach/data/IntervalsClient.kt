package com.runningcoach.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import java.io.Closeable
import java.io.IOException
import java.time.LocalDate
import java.util.Base64

/** Application identity sent to intervals.icu. */
object AppInfo {
    const val VERSION = "1.0.0"
    const val USER_AGENT = "RunningCoach/$VERSION"
}

/** The intervals.icu API key; `toString()` never reveals it. */
class ApiCredentials(
    val apiKey: String,
) {
    override fun toString(): String = "ApiCredentials(apiKey=***)"
}

/** A failed intervals.icu call; [status] is the last HTTP status, or null when the last attempt failed in transport. */
class IntervalsApiException(
    val method: String,
    val path: String,
    val status: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The only HTTP client for intervals.icu. The engine is always supplied by the caller so tests can only ever
 * reach a `MockEngine`; [delayMillis] performs the retry backoff so tests can record it instead of sleeping.
 */
class IntervalsClient(
    engine: HttpClientEngine,
    credentials: ApiCredentials,
    private val baseUrl: String,
    private val delayMillis: suspend (Long) -> Unit,
    private val logger: (String) -> Unit,
) : Closeable {
    private val http = HttpClient(engine)
    private val authorization =
        "Basic " + Base64.getEncoder().encodeToString("API_KEY:${credentials.apiKey}".toByteArray())

    /** Fetches an athlete profile; [AthleteDto] has no field for the server's `icu_api_key`, so it is never kept. */
    suspend fun getAthlete(athleteId: String): AthleteDto = get("/athlete/$athleteId")

    /**
     * Fetches every activity between [oldest] and [newest], newest first, paging backwards with `newest` set to the
     * oldest `start_date_local` of the previous page; an activity seen on two pages is returned once.
     */
    suspend fun getActivities(
        athleteId: String,
        oldest: LocalDate,
        newest: LocalDate,
        pageLimit: Int = ACTIVITY_PAGE_LIMIT,
    ): List<ActivityDto> {
        val activities = LinkedHashMap<String, ActivityDto>()
        var cursor = newest.toString()
        while (true) {
            val page =
                get<List<ActivityDto>>(
                    "/athlete/$athleteId/activities",
                    mapOf("oldest" to oldest.toString(), "newest" to cursor, "limit" to pageLimit.toString()),
                )
            val added = page.count { activities.putIfAbsent(it.id, it) == null }
            // A full page of already-seen activities means the cursor cannot move further back.
            if (page.size < pageLimit || added == 0) return activities.values.toList()
            cursor = page.minOf { it.startDateLocal }
        }
    }

    /** Fetches activities with their recorded intervals, [ACTIVITY_DETAIL_CHUNK] ids per request. */
    suspend fun getActivityDetails(
        athleteId: String,
        activityIds: List<String>,
    ): List<ActivityDetailDto> =
        activityIds.chunked(ACTIVITY_DETAIL_CHUNK).flatMap { chunk ->
            get<List<ActivityDetailDto>>("/athlete/$athleteId/activities/${chunk.joinToString(",")}", mapOf("intervals" to "true"))
        }

    /** Fetches the wellness records between [oldest] and [newest]. */
    suspend fun getWellness(
        athleteId: String,
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessDto> =
        get<List<JsonObject>>("/athlete/$athleteId/wellness", mapOf("oldest" to oldest.toString(), "newest" to newest.toString()))
            .map(WellnessDto::fromJson)

    /** Fetches the calendar events between [oldest] and [newest]. */
    suspend fun getEvents(
        athleteId: String,
        oldest: LocalDate,
        newest: LocalDate,
    ): List<EventDto> = get("/athlete/$athleteId/events", mapOf("oldest" to oldest.toString(), "newest" to newest.toString()))

    /** Fetches the plan currently applied to an athlete. */
    suspend fun getTrainingPlan(athleteId: String): TrainingPlanDto = get("/athlete/$athleteId/training-plan")

    /** Fetches the workout library folders and plans owned by [ownerId]. */
    suspend fun getFolders(ownerId: String): List<FolderDto> = get("/athlete/$ownerId/folders")

    /** Fetches the workouts of one folder, sorted by id (creation order). */
    suspend fun getWorkouts(
        ownerId: String,
        folderId: Long,
    ): List<WorkoutDto> =
        get<List<WorkoutDto>>("/athlete/$ownerId/workouts", mapOf("folderId" to folderId.toString()))
            // The endpoint has returned workouts from other folders despite the filter.
            .filter { it.folderId == folderId }
            .sortedBy { it.id }

    private suspend inline fun <reified T> get(
        path: String,
        query: Map<String, String> = emptyMap(),
    ): T = IntervalsJson.decodeFromString(executeIdempotent(HttpMethod.Get, path, query, null))

    /** Creates a folder under [ownerId]; a transiently failed POST is re-sent only if no folder of the same name exists. */
    suspend fun createFolder(
        ownerId: String,
        body: FolderCreateDto,
    ): FolderDto =
        postWithDuplicateCheck("/athlete/$ownerId/folders", body) {
            getFolders(ownerId).firstOrNull { it.name == body.name }
        }

    /**
     * Creates a workout under [ownerId]; a transiently failed POST is re-sent only if the folder holds no workout
     * with the same day and name.
     */
    suspend fun createWorkout(
        ownerId: String,
        body: WorkoutCreateDto,
    ): WorkoutDto =
        postWithDuplicateCheck("/athlete/$ownerId/workouts", body) {
            getWorkouts(ownerId, body.folderId).firstOrNull { it.day == body.day && it.name == body.name }
        }

    /** Replaces the name and description of a workout owned by [ownerId]. */
    suspend fun updateWorkout(
        ownerId: String,
        workoutId: Long,
        body: WorkoutUpdateDto,
    ): WorkoutDto = put("/athlete/$ownerId/workouts/$workoutId", body)

    /** Applies the plan folder [folderId] to [athleteId]'s calendar from [startDate]. */
    suspend fun applyTrainingPlan(
        athleteId: String,
        folderId: Long,
        startDate: LocalDate,
    ): TrainingPlanDto = put("/athlete/$athleteId/training-plan", ApplyPlanDto(folderId, startDate.toString()))

    private suspend inline fun <reified T> put(
        path: String,
        body: Any,
    ): T = IntervalsJson.decodeFromString(executeIdempotent(HttpMethod.Put, path, emptyMap(), body))

    /**
     * POSTs [body] up to [MAX_ATTEMPTS] times. After each retryable failure the server may still have created the
     * object, so [findExisting] re-lists and a match is returned instead of POSTing a duplicate.
     */
    private suspend inline fun <reified T : Any> postWithDuplicateCheck(
        path: String,
        body: Any,
        findExisting: () -> T?,
    ): T {
        var attempt = 1
        while (true) {
            val failure =
                when (val outcome = send(HttpMethod.Post, path, emptyMap(), body)) {
                    is Outcome.Success -> return IntervalsJson.decodeFromString(outcome.body)
                    is Outcome.Failure -> outcome
                }
            if (!failure.retryable) throw failure.toException(HttpMethod.Post, path, "failed")
            val existing =
                try {
                    findExisting()
                } catch (e: IntervalsApiException) {
                    throw IntervalsApiException(
                        HttpMethod.Post.value,
                        path,
                        failure.status,
                        "POST $path failed: ${failure.summary}; duplicate check failed: ${e.message}",
                        e,
                    )
                }
            if (existing != null) return existing
            if (attempt == MAX_ATTEMPTS) throw failure.toException(HttpMethod.Post, path, "failed after $MAX_ATTEMPTS attempts")
            delayMillis(RETRY_BACKOFF_MILLIS * attempt)
            attempt++
        }
    }

    /**
     * Sends a GET, PUT or DELETE, retrying 429/5xx statuses and transport failures up to [MAX_ATTEMPTS] times
     * with a linear backoff, and returns the first successful response body.
     */
    internal suspend fun executeIdempotent(
        method: HttpMethod,
        path: String,
        query: Map<String, String>,
        body: Any?,
    ): String {
        var attempt = 1
        while (true) {
            val failure =
                when (val outcome = send(method, path, query, body)) {
                    is Outcome.Success -> return outcome.body
                    is Outcome.Failure -> outcome
                }
            if (!failure.retryable) throw failure.toException(method, path, "failed")
            if (attempt == MAX_ATTEMPTS) throw failure.toException(method, path, "failed after $MAX_ATTEMPTS attempts")
            delayMillis(RETRY_BACKOFF_MILLIS * attempt)
            attempt++
        }
    }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        query: Map<String, String>,
        body: Any?,
    ): Outcome {
        val outcome =
            try {
                val response =
                    http.request(baseUrl + path) {
                        this.method = method
                        query.forEach { (name, value) -> parameter(name, value) }
                        header(HttpHeaders.Authorization, authorization)
                        header(HttpHeaders.UserAgent, AppInfo.USER_AGENT)
                        accept(ContentType.Application.Json)
                        if (body != null) {
                            val json = IntervalsJson.encodeToString(serializer(body.javaClass), body)
                            setBody(TextContent(json, ContentType.Application.Json))
                        }
                    }
                val status = response.status.value
                if (response.status.isSuccess()) Outcome.Success(status, response.bodyAsText()) else Outcome.Failure(status, null)
            } catch (e: IOException) {
                Outcome.Failure(null, e)
            }
        logger("${method.value} $path -> ${outcome.summary}")
        return outcome
    }

    override fun close() = http.close()

    private sealed interface Outcome {
        val summary: String

        class Success(
            status: Int,
            val body: String,
        ) : Outcome {
            override val summary = "$status"
        }

        class Failure(
            val status: Int?,
            val cause: IOException?,
        ) : Outcome {
            override val summary = if (cause == null) "HTTP $status" else "${cause::class.simpleName}: ${cause.message}"
            val retryable = status == null || status in RETRYABLE_STATUSES

            fun toException(
                method: HttpMethod,
                path: String,
                verb: String,
            ) = IntervalsApiException(method.value, path, status, "${method.value} $path $verb: $summary", cause)
        }
    }

    companion object {
        const val BASE_URL = "https://intervals.icu/api/v1"
        const val MAX_ATTEMPTS = 5
        const val ACTIVITY_PAGE_LIMIT = 200
        const val ACTIVITY_DETAIL_CHUNK = 40
        private const val RETRY_BACKOFF_MILLIS = 2000L
        private val RETRYABLE_STATUSES = setOf(429, 500, 502, 503, 504)
    }
}
