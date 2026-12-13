package com.runningcoach.testing.upstream

import com.runningcoach.app.CoordinatorLock
import com.runningcoach.data.ActivityDetailDto
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.ApplyPlanDto
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutDto
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One step of a scripted response; [UpstreamCall.proceed] continues to later scripts and then the stateful fake. */
fun interface UpstreamBehavior {
    suspend fun UpstreamCall.respond(): UpstreamResponse
}

class UpstreamCall internal constructor(
    val request: UpstreamRequest,
    val upstream: FakeIntervalsUpstream,
    private val committing: Boolean,
    private val next: suspend (commit: Boolean) -> UpstreamResponse,
) {
    suspend fun proceed(): UpstreamResponse = next(committing)

    /**
     * Continues like [proceed], but the stateful fake handles the request on a scratch copy of its state and discards
     * it: the response is the one a committed write would get, and nothing else (inner scripts' edits, concurrent
     * requests) is undone.
     */
    suspend fun proceedWithoutCommitting(): UpstreamResponse = next(false)
}

/** A registered script; [matched] counts matching requests that reached it and [applied] those it answered. */
class ScriptRule internal constructor(
    val method: String?,
    val route: Regex,
    val skip: Int,
    val times: Int,
    internal val behavior: UpstreamBehavior,
) {
    var matched: Int = 0
        internal set
    var applied: Int = 0
        internal set

    /** Sequence numbers of the exchanges this script answered, in order. */
    val appliedTo: List<Int> get() = answered.toList()
    internal val answered = mutableListOf<Int>()

    /** Counts a request that reached this script; true when the script answers it. */
    internal fun offer(request: UpstreamRequest): Boolean {
        val methodMatches =
            when (method) {
                null -> true
                FakeIntervalsUpstream.ANY_WRITE -> request.isWrite
                else -> method == request.method
            }
        if (!methodMatches || !route.matches(request.route)) return false
        matched++
        if (matched <= skip || applied >= times) return false
        applied++
        return true
    }
}

/**
 * A stateful, in-memory stand-in for the intervals.icu API routes the client uses, with synthetic data only.
 *
 * Requests enter through [handle], usually via a platform adapter (Ktor `MockEngine` on desktop, a `fetch` stub in the
 * browser). Every request is recorded in [exchanges] before anything else happens. Scripts registered with [script]
 * wrap the stateful handler in registration order, so faults compose: a delay script followed by a `landThenFail`
 * script delays and then lands the write before failing its response. A script that answers without proceeding
 * hides the request from later scripts, so `script(times = 2, rateLimited())` then `script(serverError())` answers
 * 429, 429, 503 and then serves normally.
 *
 * State changes are atomic per request. [edit] changes state as an external writer (the intervals.icu UI, another
 * integration, a desktop process) would, without recording a request.
 */
class FakeIntervalsUpstream(
    initial: UpstreamState = UpstreamState(),
    val options: UpstreamOptions = UpstreamOptions(),
) {
    private val lock = CoordinatorLock()
    private var current = initial
    private val rules = mutableListOf<ScriptRule>()
    private val log = mutableListOf<UpstreamExchange>()
    private val inFlightWrites = mutableMapOf<Int, Set<String>>()
    private val overlaps = mutableListOf<Pair<Int, Int>>()

    val state: UpstreamState get() = lock.withLock { current }

    /** Applies [change] as a writer outside the app; returns the new state. */
    fun edit(change: (UpstreamState) -> UpstreamState): UpstreamState =
        lock.withLock {
            current = change(current)
            current
        }

    val exchanges: List<UpstreamExchange> get() = lock.withLock { log.toList() }

    val requests: List<UpstreamRequest> get() = exchanges.map { it.request }

    /** Every request that could change intervals.icu state, including ones a script failed. */
    fun writes(): List<UpstreamRequest> = requests.filter { it.isWrite }

    /** Writes whose request the stateful fake committed: they changed state, whatever response the caller then saw. */
    fun landedWrites(): List<UpstreamExchange> = exchanges.filter { it.landed }

    /**
     * Pairs of exchange sequence numbers whose writes were in flight together and conflict as `BrowserWriteGuard` sees
     * it: the same athlete, or the same credential owner (whose library every guarded write also locks).
     */
    val overlappingWrites: List<Pair<Int, Int>> get() = lock.withLock { overlaps.toList() }

    /** Write-body fields the fake does not recognise for their route, by exchange; see [WireFields]. */
    fun unknownWriteFields(): Map<Int, List<String>> =
        exchanges.filter { it.unknownFields.isNotEmpty() }.associate {
            it.sequence to
                it.unknownFields
        }

    /**
     * Answers matching requests with [behavior]. [method] null matches any method and [ANY_WRITE] every non-GET; [route] must match the whole path
     * after [API_PREFIX]. The first [skip] matches pass through, then [times] matches are answered.
     */
    fun script(
        method: String? = null,
        route: String = ".*",
        skip: Int = 0,
        times: Int = 1,
        behavior: UpstreamBehavior,
    ): ScriptRule = ScriptRule(method, Regex(route), skip, times, behavior).also { rule -> lock.withLock { rules += rule } }

    fun clearScripts() = lock.withLock { rules.clear() }

    suspend fun handle(request: UpstreamRequest): UpstreamResponse {
        val (sequence, candidates) =
            lock.withLock {
                val sequence = log.size
                log += UpstreamExchange(sequence, request, unknownFields = WireFields.unknown(request))
                val resources = writeResources(request)
                if (resources.isNotEmpty()) {
                    inFlightWrites.filterValues { it.any(resources::contains) }.keys.forEach { overlaps += it to sequence }
                    inFlightWrites[sequence] = resources
                }
                sequence to rules.toList()
            }
        try {
            val response = chain(request, sequence, candidates, 0, commit = true)
            complete(sequence) { it.copy(status = response.status, responseBody = response.body, completed = true) }
            return response
        } catch (e: UpstreamTransportFailure) {
            complete(sequence) { it.copy(failure = e.message, completed = true) }
            throw e
        } catch (e: CancellationException) {
            complete(sequence) { it.copy(failure = "cancelled", completed = true) }
            throw e
        } finally {
            lock.withLock { inFlightWrites.remove(sequence) }
        }
    }

    /** Offers [request] to each remaining script in turn; a script sees only requests earlier scripts passed on. */
    private suspend fun chain(
        request: UpstreamRequest,
        sequence: Int,
        candidates: List<ScriptRule>,
        from: Int,
        commit: Boolean,
    ): UpstreamResponse {
        for (index in from until candidates.size) {
            val rule = candidates[index]
            val applies =
                lock.withLock {
                    rule.offer(request).also { if (it) rule.answered += sequence }
                }
            if (applies) {
                val call = UpstreamCall(request, this, commit) { next -> chain(request, sequence, candidates, index + 1, next) }
                return with(rule.behavior) { call.respond() }
            }
        }
        return lock.withLock {
            val before = current
            val response = serve(request)
            if (!commit) current = before
            log[sequence] = log[sequence].copy(servedStatus = response.status, committed = commit && request.isWrite && response.isSuccess)
            response
        }
    }

    private fun complete(
        sequence: Int,
        change: (UpstreamExchange) -> UpstreamExchange,
    ) = lock.withLock { log[sequence] = change(log[sequence]) }

    private fun writeResources(request: UpstreamRequest): Set<String> {
        if (!request.isWrite) return emptySet()
        val segments = segments(request)
        val target = if (segments.size >= 2 && segments[0] == "athlete") "athlete:${segments[1]}" else "route:${request.route}"
        val owner = current.credentials.firstOrNull { it.authorization == request.header("Authorization") }?.ownerId
        return setOfNotNull(target, owner?.let { "owner:$it" })
    }

    private fun segments(request: UpstreamRequest): List<String> =
        request.route
            .removePrefix("/")
            .split("/")
            .map(::percentDecode)

    private fun serve(request: UpstreamRequest): UpstreamResponse {
        if (request.path == OAUTH_TOKEN_PATH) {
            return if (request.method == "POST") exchangeOAuth(request) else error(405)
        }
        if (!request.path.startsWith("$API_PREFIX/")) return error(404)
        val credential = current.credentials.firstOrNull { it.authorization == request.header("Authorization") } ?: return error(401)
        val segments = segments(request)
        if (segments == listOf("disconnect-app") && request.method == "DELETE") {
            current = current.copy(credentials = current.credentials - credential)
            return UpstreamResponse(200, "")
        }
        if (segments.size < 2 || segments[0] != "athlete") return error(404)
        val athleteId = segments[1]
        if (athleteId != credential.ownerId && athleteId !in credential.coached) return error(403)
        val athlete = current.athletes[athleteId] ?: return error(404)
        if (credential.oauth && athleteId != credential.ownerId && !athlete.allowsCoachApps) return error(403)
        return try {
            athleteRoute(request, credential, athlete, segments.drop(2))
        } catch (e: BadRequest) {
            error(e.status)
        } catch (e: IllegalArgumentException) {
            error(422)
        }
    }

    private fun athleteRoute(
        request: UpstreamRequest,
        credential: FakeCredential,
        athlete: FakeAthlete,
        rest: List<String>,
    ): UpstreamResponse {
        if (rest.size > 2) return error(404)
        val id = athlete.id
        val item = rest.getOrNull(1).orEmpty()
        val route = "${request.method} ${rest.getOrNull(0).orEmpty()}${if (rest.size == 2) "/{id}" else ""}"
        return when (route) {
            "GET " -> json(profile(athlete))
            "GET activities" -> json(ListSerializer(ActivityDto.serializer()), activities(request, id))
            "GET activities/{id}" -> json(activityDetails(request, id, item))
            "GET wellness" -> json(wellness(request, id))
            "GET events" -> json(ListSerializer(EventDto.serializer()), events(request, id))
            "POST events" -> json(EventDto.serializer(), createEvent(request, id))
            "PUT events/{id}" -> json(EventDto.serializer(), updateEvent(request, id, item))
            "DELETE events/{id}" -> deleteEvent(id, item)
            "GET training-plan" -> json(TrainingPlanDto.serializer(), trainingPlan(athlete))
            "PUT training-plan" -> json(TrainingPlanDto.serializer(), applyPlan(request, credential, athlete))
            "GET sport-settings" -> json(ListSerializer(SportSettingsDto.serializer()), current.sportSettings[id].orEmpty())
            "PUT sport-settings/{id}" -> json(SportSettingsDto.serializer(), updateSportSettings(request, id, item))
            "GET folders" -> json(JsonArray(folders(id).map { folderDocument(id, it) }))
            "POST folders" -> json(FolderDto.serializer(), createFolder(request, id))
            "PUT folders/{id}" -> json(updateFolder(request, id, item))
            "GET workouts" -> json(ListSerializer(WorkoutDto.serializer()), workouts(request, id))
            "POST workouts" -> json(WorkoutDto.serializer(), createWorkout(request, id))
            "PUT workouts/{id}" -> json(WorkoutDto.serializer(), updateWorkout(request, id, item))
            "DELETE workouts/{id}" -> deleteWorkout(id, item)
            else -> error(404)
        }
    }

    private fun folders(ownerId: String): List<FolderDto> =
        current.folders[ownerId]
            .orEmpty()
            .values
            .sortedBy { it.id }

    private fun folderDocument(
        ownerId: String,
        folder: FolderDto,
    ): JsonObject {
        val known = IntervalsJson.encodeToJsonElement(FolderDto.serializer(), folder).jsonObject
        val extras = current.folderExtraFields[ownerId]?.get(folder.id).orEmpty()
        return JsonObject(extras + known)
    }

    private fun profile(athlete: FakeAthlete): JsonElement {
        val dto =
            AthleteDto(
                id = athlete.id,
                name = athlete.name,
                sportSettings = current.sportSettings[athlete.id].orEmpty(),
                trainingAvailability = athlete.trainingAvailability,
                timezone = athlete.timezone,
            )
        val encoded = IntervalsJson.encodeToJsonElement(AthleteDto.serializer(), dto).jsonObject
        // The real profile echoes the caller's key; the client must strip it before decoding or logging.
        return JsonObject(
            encoded + ("icu_api_key" to JsonPrimitive(SYNTHETIC_ECHOED_KEY)) + ("timezone" to JsonPrimitive(athlete.timezone)),
        )
    }

    private fun activities(
        request: UpstreamRequest,
        athleteId: String,
    ): List<ActivityDto> {
        val oldest = date(request.query["oldest"] ?: throw BadRequest(400))
        val newest = request.query["newest"]
        val limit = request.query["limit"]?.toIntOrNull() ?: Int.MAX_VALUE
        return current.activities[athleteId]
            .orEmpty()
            .filter { activity ->
                val day = date(activity.startDateLocal)
                day >= oldest &&
                    when {
                        newest == null -> true
                        newest.length > DATE_LENGTH -> activity.startDateLocal <= newest
                        else -> day <= date(newest)
                    }
            }.sortedWith(compareByDescending<ActivityDto> { it.startDateLocal }.thenBy { it.id })
            .take(limit)
    }

    private fun activityDetails(
        request: UpstreamRequest,
        athleteId: String,
        ids: String,
    ): JsonElement {
        val known =
            current.activities[athleteId]
                .orEmpty()
                .map { it.id }
                .toSet()
        val withIntervals = request.query["intervals"] == "true"
        val details =
            ids.split(",").filter { it in known }.map { id ->
                ActivityDetailDto(id, if (withIntervals) current.activityIntervals[id] else null)
            }
        return IntervalsJson.encodeToJsonElement(ListSerializer(ActivityDetailDto.serializer()), details)
    }

    private fun wellness(
        request: UpstreamRequest,
        athleteId: String,
    ): JsonElement {
        val (oldest, newest) = range(request)
        return JsonArray(
            current.wellness[athleteId].orEmpty().filter {
                val day = date(it.getValue("id").jsonPrimitive.content)
                day in oldest..newest
            },
        )
    }

    /** Events overlapping `[oldest, newest]`; a multi-day event's `end_date_local` is exclusive. */
    private fun events(
        request: UpstreamRequest,
        athleteId: String,
    ): List<EventDto> {
        val (oldest, newest) = range(request)
        return current.eventsOf(athleteId).filter { event ->
            val start = date(event.startDateLocal)
            val end = event.endDateLocal?.let(::date) ?: start.plus(1, DateTimeUnit.DAY)
            start <= newest && end > oldest
        }
    }

    private fun createEvent(
        request: UpstreamRequest,
        athleteId: String,
    ): EventDto {
        val body = body(request)
        if (body["category"]?.jsonPrimitive?.contentOrNull == null) throw BadRequest(422)
        date(body["start_date_local"]?.jsonPrimitive?.contentOrNull ?: throw BadRequest(422))
        val event = decode(EventDto.serializer(), JsonObject(body + ("id" to JsonPrimitive(nextId()))))
        current = current.withEvent(athleteId, event)
        return event
    }

    private fun updateEvent(
        request: UpstreamRequest,
        athleteId: String,
        eventId: String,
    ): EventDto {
        val existing = current.events[athleteId]?.get(eventId.toLongOrNull()) ?: throw BadRequest(404)
        val updated = merge(EventDto.serializer(), existing, body(request))
        current = current.withEvent(athleteId, updated)
        return updated
    }

    private fun deleteEvent(
        athleteId: String,
        eventId: String,
    ): UpstreamResponse {
        val id = eventId.toLongOrNull()
        if (current.events[athleteId]?.containsKey(id) != true) return error(404)
        current = current.withoutEvent(athleteId, id!!)
        return UpstreamResponse(200, "")
    }

    private fun trainingPlan(athlete: FakeAthlete): TrainingPlanDto {
        val applied = current.trainingPlans[athlete.id]
        val folder = applied?.let { plan -> current.folderOwner(plan.folderId)?.let { current.folders.getValue(it)[plan.folderId] } }
        return TrainingPlanDto(athlete.id, applied?.folderId, applied?.startDate, athlete.timezone, folder)
    }

    private fun applyPlan(
        request: UpstreamRequest,
        credential: FakeCredential,
        athlete: FakeAthlete,
    ): TrainingPlanDto {
        val apply = decode(ApplyPlanDto.serializer(), body(request))
        val start = date(apply.trainingPlanStartDate)
        val owner = current.folderOwner(apply.trainingPlanId) ?: throw BadRequest(404)
        if (owner != credential.ownerId && owner !in credential.coached) throw BadRequest(404)
        current = current.withAppliedPlan(athlete.id, AppliedPlan(apply.trainingPlanId, start.toString()))
        if (options.materializeAppliedPlans) {
            current.workoutsOf(owner, apply.trainingPlanId).forEach { workout ->
                val day = start.plus(workout.day ?: 0, DateTimeUnit.DAY)
                current =
                    current.withEvent(
                        athlete.id,
                        EventDto(
                            id = nextId(),
                            category = "WORKOUT",
                            startDateLocal = "${day}T00:00:00",
                            name = workout.name,
                            planFolderId = apply.trainingPlanId,
                            planWorkoutId = workout.id,
                            description = workout.description,
                            type = workout.type,
                        ),
                    )
            }
        }
        return trainingPlan(athlete)
    }

    private fun updateSportSettings(
        request: UpstreamRequest,
        athleteId: String,
        settingsId: String,
    ): SportSettingsDto {
        val all = current.sportSettings[athleteId].orEmpty()
        val index = all.indexOfFirst { it.id == settingsId.toLongOrNull() }
        if (index < 0) throw BadRequest(404)
        val updated = merge(SportSettingsDto.serializer(), all[index], body(request))
        current = current.copy(sportSettings = current.sportSettings + (athleteId to all.toMutableList().also { it[index] = updated }))
        return updated
    }

    private fun createFolder(
        request: UpstreamRequest,
        ownerId: String,
    ): FolderDto {
        val create = decode(FolderCreateDto.serializer(), body(request))
        date(create.startDateLocal)
        val folder =
            FolderDto(
                nextId(),
                create.name,
                create.type,
                create.startDateLocal,
                ownerId,
                create.description,
                create.startingCtl,
                create.startingAtl,
            )
        current = current.withFolder(ownerId, folder)
        return folder
    }

    private fun updateFolder(
        request: UpstreamRequest,
        ownerId: String,
        folderId: String,
    ): JsonObject {
        val existing = current.folders[ownerId]?.get(folderId.toLongOrNull()) ?: throw BadRequest(404)
        val body = body(request)
        val fields = body.filterKeys { it in setOf("name", "type", "start_date_local", "description") }
        val updated = merge(FolderDto.serializer(), existing, JsonObject(fields))
        val previousExtras = current.folderExtraFields[ownerId]?.get(existing.id).orEmpty()
        val extras = body.filterKeys { it !in setOf("id", "athlete_id", "name", "type", "start_date_local", "description") }
        current = current.withFolder(ownerId, updated).withFolderExtraFields(ownerId, existing.id, JsonObject(previousExtras + extras))
        return folderDocument(ownerId, updated)
    }

    private fun workouts(
        request: UpstreamRequest,
        ownerId: String,
    ): List<WorkoutDto> {
        val folderId = request.query["folderId"]?.toLongOrNull()
        val all =
            current.workouts[ownerId]
                .orEmpty()
                .values
                .sortedBy { it.id }
        return if (folderId == null || options.leakOtherFolderWorkouts) all else all.filter { it.folderId == folderId }
    }

    private fun createWorkout(
        request: UpstreamRequest,
        ownerId: String,
    ): WorkoutDto {
        val body = body(request)
        val folderId = body["folder_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: throw BadRequest(422)
        if (current.folders[ownerId]?.containsKey(folderId) != true) throw BadRequest(404)
        val decoded = decode(WorkoutDto.serializer(), JsonObject(body + ("id" to JsonPrimitive(nextId()))))
        val workout = decoded.copy(workoutDoc = options.workoutDoc(decoded.description))
        current = current.withWorkout(ownerId, workout)
        return workout
    }

    private fun updateWorkout(
        request: UpstreamRequest,
        ownerId: String,
        workoutId: String,
    ): WorkoutDto {
        val existing = current.workouts[ownerId]?.get(workoutId.toLongOrNull()) ?: throw BadRequest(404)
        val merged = merge(WorkoutDto.serializer(), existing, JsonObject(body(request) - "folder_id"))
        val updated =
            if (merged.description ==
                existing.description
            ) {
                merged
            } else {
                merged.copy(workoutDoc = options.workoutDoc(merged.description))
            }
        current = current.withWorkout(ownerId, updated)
        return updated
    }

    private fun deleteWorkout(
        ownerId: String,
        workoutId: String,
    ): UpstreamResponse {
        val id = workoutId.toLongOrNull()
        if (current.workouts[ownerId]?.containsKey(id) != true) return error(404)
        current = current.withoutWorkout(ownerId, id!!)
        return UpstreamResponse(200, "")
    }

    private fun exchangeOAuth(request: UpstreamRequest): UpstreamResponse {
        val form =
            request.body
                .split("&")
                .filter { it.isNotEmpty() }
                .associate { it.substringBefore("=").let(::formDecode) to it.substringAfter("=", "").let(::formDecode) }
        val grant =
            current.oauthGrants.firstOrNull { it.clientId == form["client_id"] && it.code == form["code"] }
                ?: return UpstreamResponse(400, """{"error":"invalid_grant"}""")
        current = current.copy(oauthGrants = current.oauthGrants - grant)
        if (grant.verifier != form["code_verifier"]) return UpstreamResponse(400, """{"error":"invalid_grant"}""")
        val credential = grant.credential.copy(oauth = true)
        current = current.withCredential(credential)
        val body =
            buildJsonObject {
                put("token_type", "Bearer")
                put("access_token", credential.secret)
                put("scope", grant.scope)
                put(
                    "athlete",
                    buildJsonObject {
                        put("id", credential.ownerId)
                        current.athletes[credential.ownerId]?.name?.let { put("name", it) }
                    },
                )
            }
        return json(body)
    }

    private fun nextId(): Long {
        val id = current.nextId
        current = current.copy(nextId = id + 1)
        return id
    }

    private fun range(request: UpstreamRequest): Pair<LocalDate, LocalDate> {
        val oldest = date(request.query["oldest"] ?: throw BadRequest(400))
        val newest = date(request.query["newest"] ?: throw BadRequest(400))
        return oldest to newest
    }

    private fun date(text: String): LocalDate =
        try {
            LocalDate.parse(text.take(DATE_LENGTH))
        } catch (e: IllegalArgumentException) {
            throw BadRequest(422)
        }

    private fun body(request: UpstreamRequest): JsonObject =
        try {
            IntervalsJson.parseToJsonElement(request.body).jsonObject
        } catch (e: IllegalArgumentException) {
            throw BadRequest(400)
        }

    private fun <T> decode(
        serializer: KSerializer<T>,
        json: JsonObject,
    ): T =
        try {
            IntervalsJson.decodeFromJsonElement(serializer, json)
        } catch (e: IllegalArgumentException) {
            throw BadRequest(422)
        }

    /** A PUT changes only the fields sent; JSON null clears a field. The id never changes. */
    private fun <T> merge(
        serializer: KSerializer<T>,
        existing: T,
        patch: JsonObject,
    ): T {
        val base = IntervalsJson.encodeToJsonElement(serializer, existing).jsonObject
        return decode(serializer, JsonObject(base + patch.filterKeys { it != "id" }))
    }

    private fun json(body: JsonElement) = UpstreamResponse.json(IntervalsJson.encodeToString(JsonElement.serializer(), body))

    private fun <T> json(
        serializer: KSerializer<T>,
        value: T,
    ) = UpstreamResponse.json(IntervalsJson.encodeToString(serializer, value))

    private class BadRequest(
        val status: Int,
    ) : Exception()

    companion object {
        /** What the fake's profiles echo in `icu_api_key`; any appearance in app output means the key was not stripped. */
        const val SYNTHETIC_ECHOED_KEY = "synthetic-echoed-key-do-not-log"

        /** [script] method matching every request that could change state. */
        const val ANY_WRITE = "WRITE"
        private const val DATE_LENGTH = 10

        fun error(status: Int): UpstreamResponse = UpstreamResponse(status, """{"status":$status,"error":"synthetic $status"}""")
    }
}

/** Decodes `%XX` escapes as UTF-8, the inverse of the client's path-segment encoding. */
internal fun percentDecode(text: String): String {
    if ('%' !in text) return text
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '%' && i + 2 < text.length) {
            bytes += text.substring(i + 1, i + 3).toInt(16).toByte()
            i += 3
        } else {
            bytes += c.toString().encodeToByteArray().toList()
            i++
        }
    }
    return bytes.toByteArray().decodeToString()
}

private fun formDecode(text: String): String = percentDecode(text.replace('+', ' '))
