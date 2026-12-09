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
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.datetime.LocalDate
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

private sealed interface RequestBody

private class OAuthForm(
    val text: String,
) : RequestBody

private class JsonBody(
    val encode: () -> String,
) : RequestBody

/**
 * The only HTTP client for intervals.icu. The engine is always supplied by the caller; tests use a `MockEngine` or
 * the browser engine with a network-blocked fake fetch. [delayMillis] lets tests record retry backoff without sleeping.
 */
class IntervalsClient(
    engine: HttpClientEngine,
    credentials: ApiCredentials,
    private val baseUrl: String,
    private val delayMillis: suspend (Long) -> Unit,
    private val logger: (String) -> Unit,
) : AutoCloseable {
    private val http = HttpClient(engine)
    val oauth = credentials.oauth
    private val authorization = credentials.authorizationHeader()

    private val mutableStatus = MutableStateFlow(ConnectionStatus.UNKNOWN)

    /** The outcome of the last request to finish, or a pending retry; concurrent requests overwrite it in turn. */
    val status: StateFlow<ConnectionStatus> = mutableStatus.asStateFlow()

    /** Exchanges a single-use code exactly once; a failed exchange cannot safely be retried. */
    suspend fun exchangeOAuthCode(
        clientId: String,
        code: String,
        verifier: String,
    ): OAuthTokenResponse {
        val body =
            OAuthForm(
                "client_id=${oauthEncode(clientId)}&code=${oauthEncode(code)}&code_verifier=${oauthEncode(verifier)}",
            )
        val path = "/oauth/token"
        val outcome = send(HttpMethod.Post, path, emptyMap(), body)
        return when (outcome) {
            is Outcome.Success ->
                parseOrThrow(HttpMethod.Post, path, outcome) {
                    IntervalsJson.decodeFromString<OAuthTokenResponse>(it).also { token ->
                        require(token.tokenType.equals("Bearer", ignoreCase = true) && token.accessToken.isNotBlank())
                        require(token.athlete.id.isNotBlank())
                    }
                }
            is Outcome.Failure -> throw outcome.toException(HttpMethod.Post, path, "failed")
        }
    }

    /** Revokes the currently authenticated OAuth grant. */
    suspend fun revokeOAuth() {
        val path = "/disconnect-app"
        when (val outcome = send(HttpMethod.Delete, path, emptyMap(), null)) {
            is Outcome.Success -> Unit
            is Outcome.Failure -> if (outcome.status != 401) throw outcome.toException(HttpMethod.Delete, path, "failed")
        }
    }

    /** Fetches an athlete profile; the server's `icu_api_key` is removed before the profile is decoded. */
    suspend fun getAthlete(athleteId: String): AthleteDto =
        withRetry(HttpMethod.Get, "/athlete/${segment(athleteId)}", emptyMap(), null, { body ->
            val profile = IntervalsJson.parseToJsonElement(body).jsonObject
            IntervalsJson.decodeFromJsonElement<AthleteDto>(JsonObject(profile - API_KEY_FIELD))
        })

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
                    "/athlete/${segment(athleteId)}/activities",
                    mapOf("oldest" to oldest.toString(), "newest" to cursor, "limit" to pageLimit.toString()),
                )
            val added =
                page.count {
                    if (it.id in activities) {
                        false
                    } else {
                        activities[it.id] = it
                        true
                    }
                }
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
            val ids = chunk.joinToString(",") { segment(it) }
            get<List<ActivityDetailDto>>("/athlete/${segment(athleteId)}/activities/$ids", mapOf("intervals" to "true"))
        }

    /** Fetches the wellness records between [oldest] and [newest]. */
    suspend fun getWellness(
        athleteId: String,
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessDto> =
        withRetry(
            HttpMethod.Get,
            "/athlete/${segment(athleteId)}/wellness",
            mapOf("oldest" to oldest.toString(), "newest" to newest.toString()),
            null,
            { body -> IntervalsJson.decodeFromString<List<JsonObject>>(body).map(WellnessDto::fromJson) },
        )

    /** Fetches the calendar events between [oldest] and [newest]. */
    suspend fun getEvents(
        athleteId: String,
        oldest: LocalDate,
        newest: LocalDate,
        categories: Set<String> = emptySet(),
    ): List<EventDto> {
        val query = mutableMapOf("oldest" to oldest.toString(), "newest" to newest.toString())
        if (categories.isNotEmpty()) query["category"] = categories.sorted().joinToString(",")
        return get<List<EventDto>>("/athlete/${segment(athleteId)}/events", query)
            .filter { categories.isEmpty() || it.category in categories }
    }

    /** Fetches the applied plan, using the profile zone when the plan response omits it. */
    suspend fun getTrainingPlan(athleteId: String): TrainingPlanDto {
        val plan = get<TrainingPlanDto>("/athlete/${segment(athleteId)}/training-plan")
        if (!plan.timezone.isNullOrBlank()) return plan
        val profileZone =
            try {
                getAthlete(athleteId).timezone
            } catch (e: IntervalsApiException) {
                logger("Could not read athlete profile time zone: ${e.status ?: "network error"}")
                null
            }
        return plan.copy(timezone = profileZone?.takeUnless { it.isBlank() })
    }

    /** Fetches every sport-settings record of [athleteId]. */
    suspend fun getSportSettings(athleteId: String): List<SportSettingsDto> = get("/athlete/${segment(athleteId)}/sport-settings")

    /** Fetches the workout library folders and plans owned by [ownerId]. */
    suspend fun getFolders(ownerId: String): List<FolderDto> = get("/athlete/${segment(ownerId)}/folders")

    /** Reads every field of each folder without discarding fields unknown to [FolderDto]. */
    internal suspend fun getFolderDocuments(ownerId: String): List<JsonObject> = get("/athlete/${segment(ownerId)}/folders")

    /** Fetches the workouts of one folder, sorted by id (creation order). */
    suspend fun getWorkouts(
        ownerId: String,
        folderId: Long,
    ): List<WorkoutDto> =
        get<List<WorkoutDto>>("/athlete/${segment(ownerId)}/workouts", mapOf("folderId" to folderId.toString()))
            // The endpoint has returned workouts from other folders despite the filter.
            .filter { it.folderId == folderId }
            .sortedBy { it.id }

    private suspend inline fun <reified T : Any> get(
        path: String,
        query: Map<String, String> = emptyMap(),
    ): T = withRetry(HttpMethod.Get, path, query, null, { IntervalsJson.decodeFromString<T>(it) })

    /** Creates a folder under [ownerId]; a transiently failed POST is re-sent only if no folder of the same name exists. */
    suspend fun createFolder(
        ownerId: String,
        body: FolderCreateDto,
    ): FolderDto =
        postWithDuplicateCheck("/athlete/${segment(ownerId)}/folders", body) {
            getFolders(ownerId).firstOrNull { it.name == body.name }
        }

    /** Writes a complete folder document once; callers must retain and verify its unedited fields. */
    internal suspend fun updateFolderDocument(
        ownerId: String,
        folderId: Long,
        body: JsonObject,
    ): JsonObject = put("/athlete/${segment(ownerId)}/folders/$folderId", body, allowReplay = false)

    /**
     * Creates a workout under [ownerId]; a transiently failed POST is re-sent only if the folder holds no workout
     * with the same day and name.
     */
    suspend fun createWorkout(
        ownerId: String,
        body: WorkoutCreateDto,
    ): WorkoutDto =
        postWithDuplicateCheck("/athlete/${segment(ownerId)}/workouts", body) {
            getWorkouts(ownerId, body.folderId).firstOrNull { it.day == body.day && it.name == body.name }
        }

    /** Replaces the name and description of a workout owned by [ownerId], and its day when the body carries one. */
    suspend fun updateWorkout(
        ownerId: String,
        workoutId: Long,
        body: WorkoutUpdateDto,
    ): WorkoutDto = put("/athlete/${segment(ownerId)}/workouts/$workoutId", body)

    /**
     * Changes the fields [body] carries of [athleteId]'s calendar event [eventId] alone. Desktop retries target the same
     * event; a browser never automatically replays an uncertain write.
     */
    suspend fun updateEvent(
        athleteId: String,
        eventId: Long,
        body: EventUpdateDto,
    ): EventDto = put("/athlete/${segment(athleteId)}/events/$eventId", body)

    /**
     * Creates a sick, injured or holiday event, the only categories [body] can carry, on [athleteId]'s calendar, with no
     * query; a transiently failed POST is re-sent only if no event starting on its first day holds every field [body]
     * sends (category, dates, name, availability, cap and description, a blank one as none) other than the events
     * [existing] names, which were there before the POST, so one of those never stands in for it (SEC-1, COR-4).
     */
    suspend fun createAvailabilityEvent(
        athleteId: String,
        body: AvailabilityEventDto,
        existing: Set<Long> = emptySet(),
    ): EventDto =
        postWithDuplicateCheck("/athlete/${segment(athleteId)}/events", body) {
            val first = LocalDate.parse(body.startDateLocal.take(DATE_LENGTH))
            getEvents(athleteId, first, first).firstOrNull {
                it.id !in existing &&
                    it.category == body.category.name &&
                    it.startDateLocal == body.startDateLocal &&
                    it.endDateLocal == body.endDateLocal &&
                    it.name == body.name &&
                    it.trainingAvailability == body.trainingAvailability &&
                    it.maxTrainingTime == body.maxTrainingTime?.intOrNull &&
                    it.description.orEmpty() == body.description.orEmpty()
            }
        }

    /**
     * Replaces the fields [body] carries of [athleteId]'s sick, injured or holiday event [eventId] alone, a category among
     * them: no query is sent. A browser never automatically replays an uncertain write.
     */
    suspend fun updateAvailabilityEvent(
        athleteId: String,
        eventId: Long,
        body: AvailabilityEventDto,
    ): EventDto = put("/athlete/${segment(athleteId)}/events/$eventId", body)

    /** Applies the plan folder [folderId] to [athleteId]'s calendar from [startDate]. */
    suspend fun applyTrainingPlan(
        athleteId: String,
        folderId: Long,
        startDate: LocalDate,
    ): TrainingPlanDto = put("/athlete/${segment(athleteId)}/training-plan", ApplyPlanDto(folderId, startDate.toString()))

    /**
     * Sets the threshold pace, in m/s, of [athleteId]'s sport-settings record [settingsId] and nothing else; the HR
     * zones are not recalculated.
     */
    suspend fun updateSportSettings(
        athleteId: String,
        settingsId: Long,
        thresholdPaceMps: Double,
    ): SportSettingsDto =
        put(
            "/athlete/${segment(athleteId)}/sport-settings/$settingsId",
            SportSettingsUpdateDto(thresholdPaceMps),
            mapOf(RECALC_HR_ZONES to "false"),
        )

    /**
     * Deletes [athleteId]'s calendar event [eventId] alone: no query is sent, so the endpoint's options that also delete
     * the events added with it stay off, and a retry can only delete that same event again.
     */
    suspend fun deleteEvent(
        athleteId: String,
        eventId: Long,
    ) {
        withRetry(HttpMethod.Delete, "/athlete/${segment(athleteId)}/events/$eventId", emptyMap(), null, {})
    }

    /**
     * Deletes the workout [workoutId] of [ownerId]'s library alone: no query is sent, so the endpoint's option that also
     * deletes other workouts stays off, and a retry can only delete that same workout again.
     */
    suspend fun deleteWorkout(
        ownerId: String,
        workoutId: Long,
    ) {
        withRetry(HttpMethod.Delete, "/athlete/${segment(ownerId)}/workouts/$workoutId", emptyMap(), null, {})
    }

    private suspend inline fun <reified T : Any, reified B : Any> put(
        path: String,
        body: B,
        query: Map<String, String> = emptyMap(),
        allowReplay: Boolean = true,
    ): T =
        withRetry(
            HttpMethod.Put,
            path,
            query,
            JsonBody { IntervalsJson.encodeToString(body) },
            { IntervalsJson.decodeFromString<T>(it) },
            allowReplay = allowReplay,
        )

    /**
     * On desktop, POSTs [body] up to [MAX_ATTEMPTS] times, re-listing after every retryable failure. In a browser an
     * uncertain POST is never retried here: even a negative re-list cannot prove the original has stopped running.
     */
    private suspend inline fun <reified T : Any, reified B : Any> postWithDuplicateCheck(
        path: String,
        body: B,
        crossinline findExisting: suspend () -> T?,
    ): T =
        withRetry(
            HttpMethod.Post,
            path,
            emptyMap(),
            JsonBody {
                IntervalsJson.encodeToString(body)
            },
            { IntervalsJson.decodeFromString<T>(it) },
        ) { failure ->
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
        }

    /**
     * Sends a request up to [MAX_ATTEMPTS] times, retrying 429/5xx statuses and transport failures with a linear
     * backoff, and returns [parse] applied to the first successful response body. On desktop [findExisting] runs after
     * each create's backoff and may prevent a replay. On the browser, a failed or unreadable write is reported as
     * uncertain without a duplicate check or retry. A caller can also disable replay for a whole-document PUT, whose
     * stale contents could overwrite an outside edit. Every response sets CONNECTED, each retry wait RECONNECTING, and
     * a network failure with no retry left OFFLINE.
     */
    private suspend fun <R : Any> withRetry(
        method: HttpMethod,
        path: String,
        query: Map<String, String>,
        body: RequestBody?,
        parse: (String) -> R,
        allowReplay: Boolean = true,
        findExisting: (suspend (Outcome.Failure) -> R?)? = null,
    ): R {
        val uncertainWrite = (!replayUncertainWrites || !allowReplay) && method != HttpMethod.Get
        var attempt = 1
        while (true) {
            val outcome = send(method, path, query, body)
            if (outcome !is Outcome.Failure || outcome.cause == null) mutableStatus.value = ConnectionStatus.CONNECTED
            val failure =
                when (outcome) {
                    is Outcome.Success -> {
                        try {
                            return parseOrThrow(method, path, outcome, parse)
                        } catch (e: IntervalsApiException) {
                            if (!uncertainWrite) throw e
                            throw IntervalsApiException(
                                method.value,
                                path,
                                outcome.status,
                                "${method.value} $path has an uncertain outcome because its response was unreadable; check intervals.icu before retrying",
                                e,
                                writeOutcomeUncertain = true,
                            )
                        }
                    }
                    is Outcome.Failure -> outcome
                }
            if (uncertainWrite) {
                if (failure.cause != null) mutableStatus.value = ConnectionStatus.OFFLINE
                throw IntervalsApiException(
                    method.value,
                    path,
                    failure.status,
                    "${method.value} $path has an uncertain outcome (${failure.summary}); check intervals.icu before retrying",
                    failure.cause,
                    writeOutcomeUncertain = true,
                )
            }
            if (!failure.retryable) {
                if (oauth && failure.status == 403 && path.startsWith("/athlete/")) {
                    throw IntervalsApiException(
                        method.value,
                        path,
                        403,
                        "${method.value} $path was forbidden (HTTP 403). A coached athlete may need to allow their coach's apps in intervals.icu Settings → Apps.",
                    )
                }
                throw failure.toException(method, path, "failed")
            }
            if (attempt < MAX_ATTEMPTS || findExisting != null) {
                mutableStatus.value = ConnectionStatus.RECONNECTING
                delayMillis(RETRY_BACKOFF_MILLIS * attempt)
                findExisting?.invoke(failure)?.let { return it }
            }
            if (attempt == MAX_ATTEMPTS) {
                if (failure.cause != null) mutableStatus.value = ConnectionStatus.OFFLINE
                throw failure.toException(method, path, "failed after $MAX_ATTEMPTS attempts")
            }
            attempt++
        }
    }

    /**
     * Applies [parse]; a failure names only the JSON location that failed, never the exception's message text or
     * cause, which can quote the body (and so a key).
     */
    private fun <R> parseOrThrow(
        method: HttpMethod,
        path: String,
        outcome: Outcome.Success,
        parse: (String) -> R,
    ): R =
        try {
            parse(outcome.body)
        } catch (e: RuntimeException) {
            val location = jsonLocation(e)
            val detail = if (location == null) ": ${e::class.simpleName}" else " at $location"
            throw IntervalsApiException(method.value, path, outcome.status, "${method.value} $path returned an unreadable body$detail")
        }

    /** The JSON path (plus any missing field names) a serialization failure reports, or null when it names none. */
    private fun jsonLocation(e: RuntimeException): String? {
        if (e !is SerializationException) return null
        // Everything after "JSON input:" is the body itself; kotlinx appends the path last, after any quoted value.
        val beforeBody =
            e.message
                .orEmpty()
                .substringBefore(JSON_INPUT_MARKER)
                .trimEnd()
        val jsonPath = JSON_PATH.find(beforeBody)?.groupValues?.get(1)
        if (e is MissingFieldException) return e.missingFields.joinToString { "${jsonPath ?: "$"}.$it" }
        return jsonPath
    }

    /** Percent-encodes an id as exactly one path segment, so no id can change which endpoint is called. */
    private fun segment(id: String): String {
        require(id.isNotEmpty() && id.any { it != '.' }) { "Invalid intervals.icu id: \"$id\"" }
        return id.encodeURLPathPart()
    }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        query: Map<String, String>,
        body: RequestBody?,
    ): Outcome {
        val outcome =
            try {
                val response =
                    http.request(if (body is OAuthForm) baseUrl.removeSuffix("/v1") + path else baseUrl + path) {
                        this.method = method
                        query.forEach { (name, value) -> parameter(name, value) }
                        if (body !is OAuthForm) header(HttpHeaders.Authorization, authorization)
                        outgoingUserAgent?.let { header(HttpHeaders.UserAgent, it) }
                        accept(ContentType.Application.Json)
                        if (body is OAuthForm) {
                            setBody(TextContent(body.text, ContentType.Application.FormUrlEncoded))
                        } else if (body is JsonBody) {
                            setBody(TextContent(body.encode(), ContentType.Application.Json))
                        }
                    }
                val status = response.status.value
                if (response.status.isSuccess()) Outcome.Success(status, response.bodyAsText()) else Outcome.Failure(status, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Outcome.Failure(null, transportFailure(e) ?: throw e)
            }
        logger("${method.value} $path -> ${outcome.summary}")
        return outcome
    }

    override fun close() = http.close()

    private sealed interface Outcome {
        val summary: String

        class Success(
            val status: Int,
            val body: String,
        ) : Outcome {
            override val summary = "$status"
        }

        class Failure(
            val status: Int?,
            val cause: Throwable?,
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
        private const val ACTIVITY_PAGE_LIMIT = 200
        private const val ACTIVITY_DETAIL_CHUNK = 40
        private const val RETRY_BACKOFF_MILLIS = 2000L
        private const val API_KEY_FIELD = "icu_api_key"
        private const val RECALC_HR_ZONES = "recalcHrZones"
        private val RETRYABLE_STATUSES = setOf(429, 500, 502, 503, 504)
        private const val JSON_INPUT_MARKER = "JSON input:"

        /** `YYYY-MM-DD` prefix of a `start_date_local` timestamp. */
        private const val DATE_LENGTH = 10

        /** kotlinx.serialization's "at path: $[0].id" suffix, matched only at the end so a quoted value cannot supply it. */
        private val JSON_PATH = Regex("""at path: (\$\S*)$""")
    }
}
