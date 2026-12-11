package com.runningcoach

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.ApplyPlanDto
import com.runningcoach.data.AvailabilityEventDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SportSettingsUpdateDto
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.RepoFiles
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.ConnectHolder
import com.runningcoach.ui.DashboardHolder
import com.runningcoach.ui.DesktopAcceptPolicy
import com.runningcoach.ui.DesktopSuggestionsSession
import com.runningcoach.ui.DisplayHolder
import com.runningcoach.ui.GeneratorHolder
import com.runningcoach.ui.ReadOnlyViews
import com.runningcoach.ui.SuggestionsHolder
import com.runningcoach.ui.followDisplayUnits
import com.runningcoach.ui.testCalendarHolder
import com.runningcoach.ui.waitForPreview
import io.ktor.http.HttpMethod
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plusMonth
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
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
import kotlin.time.toKotlinInstant

/**
 * Proves that only the allowed write paths (plan creation, plan details, Accept, the confirmed threshold write, a workout
 * move, a workout deletion and an availability change) can change intervals.icu, that the removals are plan creation's delete of a
 * replaced plan's workouts, one event at a time, a workout deletion's of one event and one folder workout, and an
 * availability change's of one span event, and that library writes are always under the owner.
 */
class WriteSafetyTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val plan = PlanFixtures.plan(PlanFixtures.request(DanielsMethod()), 1.2)

    /** How a client write sends ([sends]: its helper or HTTP method), the [path] it sends to, and the only sources naming it. */
    private data class Allowed(
        val sends: String,
        val path: String,
        val callers: Set<String>,
    )

    // The write-safety matrix (availability SPEC-9): every client write, its request and its only callers. A folder or
    // workout goes under the owner's id, anything on a calendar under the athlete's; a removal sends no query and no body.
    private val matrix =
        mapOf(
            "exchangeOAuthCode" to Allowed("HttpMethod.Post", "\"/oauth/token\"", setOf("ui/ConnectHolder.kt")),
            "revokeOAuth" to
                Allowed(
                    "send(HttpMethod.Delete, path, emptyMap(), null)",
                    "\"/disconnect-app\"",
                    setOf("ui/ConnectHolder.kt"),
                ),
            "createFolder" to
                Allowed(
                    "postWithDuplicateCheck(",
                    "\"/athlete/\${segment(ownerId)}/folders\"",
                    setOf("app/PlanWriter.kt"),
                ),
            "updateFolderDocument" to
                Allowed(
                    "put(",
                    "\"/athlete/\${segment(ownerId)}/folders/\$folderId\"",
                    setOf("app/PlanDetailsWriter.kt"),
                ),
            "createWorkout" to
                Allowed(
                    "postWithDuplicateCheck(",
                    "\"/athlete/\${segment(ownerId)}/workouts\"",
                    setOf("app/PlanWriter.kt"),
                ),
            "updateWorkout" to
                Allowed(
                    "put(",
                    "\"/athlete/\${segment(ownerId)}/workouts/\$workoutId\"",
                    setOf("app/AcceptService.kt", "app/MoveService.kt"),
                ),
            "applyTrainingPlan" to
                Allowed("put(", "\"/athlete/\${segment(athleteId)}/training-plan\"", setOf("app/PlanWriter.kt")),
            "updateSportSettings" to
                Allowed("put(", "\"/athlete/\${segment(athleteId)}/sport-settings/\$settingsId\"", setOf("app/ThresholdWriter.kt")),
            "deleteEvent" to
                Allowed(
                    "HttpMethod.Delete",
                    "\"/athlete/\${segment(athleteId)}/events/\$eventId\", emptyMap(), null",
                    // A calendar workout's deletion (DOMAIN "Moving and deleting calendar workouts").
                    setOf(
                        "app/PlanWriter.kt",
                        "app/WorkoutDeleteService.kt",
                        "app/AvailabilityService.kt",
                        "app/CalendarWorkoutEditService.kt",
                    ),
                ),
            "updateEvent" to
                Allowed(
                    "put(",
                    "\"/athlete/\${segment(athleteId)}/events/\$eventId\", body",
                    // A calendar workout's move: its date alone, and that date's restore.
                    setOf("app/AcceptService.kt", "app/MoveService.kt", "app/CalendarWorkoutEditService.kt"),
                ),
            "createAvailabilityEvent" to
                Allowed("postWithDuplicateCheck(", "\"/athlete/\${segment(athleteId)}/events\", body", setOf("app/AvailabilityService.kt")),
            "updateAvailabilityEvent" to
                Allowed("put(", "\"/athlete/\${segment(athleteId)}/events/\$eventId\", body", setOf("app/AvailabilityService.kt")),
            "deleteWorkout" to
                Allowed(
                    "HttpMethod.Delete",
                    "\"/athlete/\${segment(ownerId)}/workouts/\$workoutId\", emptyMap(), null",
                    setOf("app/WorkoutDeleteService.kt"),
                ),
        )

    // AC 119's client write methods, as the spec names them: the matrix must hold exactly these, so a write the matrix
    // left out, or one it added, fails the matrix tests rather than going unscanned.
    private val ac119 =
        setOf(
            "exchangeOAuthCode",
            "revokeOAuth",
            "createFolder",
            "updateFolderDocument",
            "createWorkout",
            "updateWorkout",
            "applyTrainingPlan",
            "updateSportSettings",
            "deleteEvent",
            "updateEvent",
            "createAvailabilityEvent",
            "updateAvailabilityEvent",
            "deleteWorkout",
        )

    private val writeCalls = matrix.keys.toList()
    private val writeCall = Regex("""\.(${writeCalls.joinToString("|")})\(""")
    private val writeMethod = Regex("""HttpMethod\.(Post|Put|Delete)\b""")

    // The DELETE method, or Ktor's DELETE request builders (`http.delete(url)`, `prepareDelete(url)`).
    private val removal = Regex("""DELETE|HttpMethod\.Delete|\bdelete\s*[<(]|prepareDelete\b""")
    private val removalCall = Regex("""(\.|::)deleteEvent\b""")

    // Any reference to the client's one in-place event write, a call, a function reference or a bare name in a scope.
    private val eventUpdateReference = Regex("""\bupdateEvent\b""")

    // Anything that can name or send a removal: the DELETE method however spelled, a method parsed or built from a
    // string, and any reference to the client's one removal.
    private val removalReference =
        Regex("""HttpMethod\.Delete\b|HttpMethod\.parse\(|HttpMethod\(|"DELETE"|\bdeleteEvent\b|\bdeleteWorkout\b""")

    // Anything that can send an HTTP request but the client's one sender, on any production code line, private helpers
    // included: Ktor's request package however reached (its verb extensions `delete`, `post`, `put`, `prepare…`,
    // `submitForm` need it imported or qualified), the client's `http` however called (`http.delete(url)`,
    // `with(http) { delete(url) }`), an HttpClient made anywhere, an engine executing a request, browser APIs and other HTTP stacks.
    private val requestSender =
        Regex(
            """io\.ktor\.client\.request\b|\bHttpClient\b|(?<![.\w])http\b|\.execute\s*\(|java\.net\.http|HttpURLConnection|openConnection\s*\(|openStream\s*\(|okhttp|\bfetch\s*\(|\bXMLHttpRequest\b|\bWebSocket\b|\bsendBeacon\s*\(""",
        )

    /** The code lines of [files] matching [pattern] as `path: line`, comments left out since they send nothing. */
    private fun codeLines(
        files: Map<String, String>,
        pattern: Regex,
    ): List<String> =
        files.flatMap { (path, text) ->
            text
                .lines()
                .map { it.trim() }
                .filterNot { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") }
                .filter { pattern.containsMatchIn(it) }
                .map { "$path: $it" }
        }

    private val clockUse = Regex("""LocalDate\.now|\bClock\b""")
    private val domainForbiddenImport =
        Regex("""^import\s+(io\.ktor|androidx\.compose|org\.jetbrains\.compose|com\.runningcoach\.data)\b""")
    private val dataForbiddenImport = Regex("""^import\s+com\.runningcoach\.domain\b""")

    // A member function of the client, its visibility and its name; the client's members are indented one level.
    private val clientFunction =
        Regex(
            """^    (?:(private|internal|protected)\s+)?(?:suspend\s+)?(?:inline\s+)?fun\s+(?:<[^>]*>\s+)?(\w+)\s*\(""",
            RegexOption.MULTILINE,
        )

    // A call of one of the client's sending helpers that can change state, or a state-changing HTTP method named directly.
    private val clientWriteHelper =
        Regex("""\b(?:put|post\w*|delete\w*)\s*[<(]|HttpMethod\.(?:Post|Put|Delete)\b""")

    /**
     * The public or internal functions of the client source [text] whose bodies (up to the next member function) match [sends], by
     * default a POST, PUT or DELETE, directly or through member functions that do, private ones included: the client's
     * write methods, derived from its source rather than listed by hand.
     */
    private fun clientWriteMethods(
        text: String,
        sends: Regex = clientWriteHelper,
    ): Set<String> {
        val bodies = memberBodies(text)
        val writers = bodies.filterValues { sends.containsMatchIn(it) }.keys.toMutableSet()
        do {
            val calling =
                bodies.filter { (name, body) ->
                    name !in writers && writers.any { Regex("""\b$it\s*[<(]""").containsMatchIn(body) }
                }
            writers += calling.keys
        } while (calling.isNotEmpty())
        return writers intersect clientBodies(text).keys
    }

    /** Each externally callable function of the client source [text], with its body up to the next member function. */
    private fun clientBodies(text: String): Map<String, String> = memberBodies(text, accessibleOnly = true)

    /** Each member function of the client source [text] by name, with its body up to the next member function. */
    private fun memberBodies(
        text: String,
        accessibleOnly: Boolean = false,
    ): Map<String, String> {
        val functions = clientFunction.findAll(text).toList()
        return functions
            .withIndex()
            .filter { (_, f) -> !accessibleOnly || f.groupValues[1] in setOf("", "internal") }
            .associate { (i, f) ->
                val end = functions.getOrNull(i + 1)?.range?.first ?: text.length
                f.groupValues[2] to text.substring(f.range.last + 1, end)
            }
    }

    /** Production Kotlin sources under every source set, keyed by path relative to the application package. */
    private fun sources(
        dir: String = "",
        repo: File = RepoFiles.root,
    ): Map<String, String> {
        val selected =
            RepoFiles
                .kotlinSources(repo = repo)
                .filter { dir.isEmpty() || it.path.startsWith("$dir/") }
                .associate { it.path to it.file.readText() }
        assertTrue(selected.isNotEmpty(), "no production sources under $dir in $repo")
        return selected
    }

    private fun matching(
        files: Map<String, String>,
        pattern: Regex,
    ): Set<String> = files.filterValues { pattern.containsMatchIn(it) }.keys

    @Test
    fun `production scan catches forbidden writes in every source set and module`() {
        val repo = dir.toFile()
        val snippets =
            listOf(
                "src/main/kotlin/com/runningcoach/app/Old.kt" to "client.deleteEvent(id)",
                "src/commonMain/kotlin/com/runningcoach/domain/Common.kt" to "client.deleteEvent(id)",
                "src/wasmJsMain/kotlin/other/Web.kt" to "client.deleteEvent(id)",
                "extra/src/desktopMain/kotlin/com/runningcoach/app/Extra.kt" to "client.deleteEvent(id)",
                "src/commonTest/kotlin/com/runningcoach/Test.kt" to "client.deleteEvent(id)",
            )
        snippets.forEach { (path, text) ->
            File(repo, path).apply {
                parentFile.mkdirs()
                writeText(text)
            }
        }
        assertEquals(
            setOf("app/Old.kt", "domain/Common.kt", "other/Web.kt", "app/Extra.kt"),
            matching(sources(repo = repo), writeCall),
        )
    }

    @Test
    fun `AC 105 write calls appear only in the allowed write paths' sources and write methods only in IntervalsClient`() {
        val all = sources()

        assertEquals(
            setOf(
                "app/PlanWriter.kt",
                "app/PlanDetailsWriter.kt",
                "app/AcceptService.kt",
                "app/ThresholdWriter.kt",
                "app/MoveService.kt",
                "app/WorkoutDeleteService.kt",
                "app/AvailabilityService.kt",
                "app/CalendarWorkoutEditService.kt",
                "ui/ConnectHolder.kt",
            ),
            matching(all, writeCall),
        )
        assertEquals(setOf("data/IntervalsClient.kt"), matching(all, writeMethod))
    }

    @Test
    fun `availability SPEC-9 every client write sends as the matrix says, to its path, and only its listed sources name it`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")
        val bodies = clientBodies(client)

        assertEquals(ac119, matrix.keys)
        assertEquals(ac119, clientWriteMethods(client))
        for ((name, allowed) in matrix) {
            val body = bodies.getValue(name)
            assertTrue(allowed.sends in body && allowed.path in body, "$name: $body")
            val callers = codeLines(sources(), Regex("""\b$name\b""")).map { it.substringBefore(": ") }.toSet()
            assertEquals(allowed.callers, callers - "data/IntervalsClient.kt", name)
        }
    }

    @Test
    fun `move AC 137 and 138 the event update changes one event by id with no query, called only from Move, Accept and loose edits`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")

        assertTrue("put(\"/athlete/\${segment(athleteId)}/events/\$eventId\", body)" in clientBodies(client).getValue("updateEvent"))
        // However referenced (`client.updateEvent(…)`, `client::updateEvent`, `with(client) { updateEvent(…) }`), only
        // its definition and the allowed services' sends and restores name it.
        assertEquals(
            listOf(
                // A calendar workout's restore (DOMAIN "Calendar workouts"), then a plan workout's event's.
                "app/AcceptService.kt: Restore.of { session.client.updateEvent(edit.athleteId, edit.eventId, edit.body(edit.before)) }",
                "app/AcceptService.kt: Restore.of { session.client.updateEvent(edit.athleteId, read.id, original) }",
                // A calendar workout's Accept, one event's and a week card's, then a plan workout's event's.
                "app/AcceptService.kt: session.client.updateEvent(athleteId, checkNotNull(edit.event).id, body)",
                "app/AcceptService.kt: session.client.updateEvent(athleteId, edit.eventId, edit.body(edit.after))",
                "app/AcceptService.kt: session.client.updateEvent(athleteId, edit.eventId, edit.body(edit.after))",
                // Browser batch Accept sends each journaled calendar event by ID.
                "app/AcceptService.kt: session.client.updateEvent(pending.athleteId, write.id, checkNotNull(write.eventAfter))",
                // A calendar workout's move of its date, and its restore only while it holds the move.
                "app/CalendarWorkoutEditService.kt: if (runCatchingApi { session.client.updateEvent(write.athleteId, write.eventId, write.original) } != null) {",
                "app/CalendarWorkoutEditService.kt: session.client.updateEvent(athleteId, write.eventId, write.body)",
                "app/CalendarWorkoutEditService.kt: session.client.updateEvent(pending.athleteId, write.eventId, write.body)",
                "app/MoveService.kt: restore = { session.client.updateEvent(athleteId, event.id, original) },",
                "app/MoveService.kt: send = { session.client.updateEvent(athleteId, event.id, body) },",
                "data/IntervalsClient.kt: suspend fun updateEvent(",
            ),
            codeLines(sources(), eventUpdateReference).sorted(),
        )
    }

    @Test
    fun `move AC 137 a seeded event update outside MoveService and AcceptService is a caller the matrix does not allow`() {
        val repo = dir.toFile()
        listOf("AcceptService", "MoveService", "PlanWriter").forEach { name ->
            File(repo, "src/main/kotlin/com/runningcoach/app/$name.kt").apply {
                parentFile.mkdirs()
                writeText("session.client.updateEvent(athleteId, eventId, body)")
            }
        }

        val callers = codeLines(sources(repo = repo), eventUpdateReference).map { it.substringBefore(": ") }.toSet()

        assertEquals(setOf("app/PlanWriter.kt"), callers - matrix.getValue("updateEvent").callers)
    }

    @Test
    fun `AC 105 the write calls the scan checks are exactly the client's write methods, derived from its source`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")

        assertEquals(writeCalls.toSet(), clientWriteMethods(client))
    }

    @Test
    fun `availability AC 127 and 128 only the availability body carries availability fields, none sport limits, the client none`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")
        // Every write body's schema, the types it holds included, so a field counts whatever value a caller gives it; the
        // client may send no other body type.
        val bodies =
            listOf(
                FolderCreateDto::class to FolderCreateDto.serializer().descriptor,
                WorkoutCreateDto::class to WorkoutCreateDto.serializer().descriptor,
                WorkoutUpdateDto::class to WorkoutUpdateDto.serializer().descriptor,
                EventUpdateDto::class to EventUpdateDto.serializer().descriptor,
                ApplyPlanDto::class to ApplyPlanDto.serializer().descriptor,
                SportSettingsUpdateDto::class to SportSettingsUpdateDto.serializer().descriptor,
                AvailabilityEventDto::class to AvailabilityEventDto.serializer().descriptor,
            )
        val sent = Regex("""body: (\w+Dto)\b|\b(\w+Dto)\(""").findAll(client).map { it.groupValues.drop(1).first(String::isNotEmpty) }
        assertEquals(bodies.map { it.first.simpleName }.toSet(), sent.toSet())
        val fields = bodies.associate { (type, descriptor) -> type.simpleName to serialNames(descriptor).toSet() }
        // The walk does find the fields where a DTO has them.
        assertTrue(AVAILABILITY_FIELDS.all { it in serialNames(EventDto.serializer().descriptor) })

        assertEquals(
            mapOf("training_availability" to setOf("AvailabilityEventDto"), "max_training_time" to setOf("AvailabilityEventDto")),
            AVAILABILITY_FIELDS.take(2).associateWith { field -> fields.filterValues { field in it }.keys },
        )
        assertTrue(fields.values.none { "can_train_sports" in it }, "$fields")
        for (field in AVAILABILITY_FIELDS) assertTrue(field !in client, "$field in the client")
        // Its category is one of three, however a caller builds it.
        val category = AvailabilityEventDto.serializer().descriptor.let { it.getElementDescriptor(it.getElementIndex("category")) }
        assertEquals(listOf("SICK", "INJURED", "HOLIDAY"), (0 until category.elementsCount).map(category::getElementName))
    }

    /** Every element name of [descriptor] and of the types it holds, at any depth. */
    private fun serialNames(
        descriptor: SerialDescriptor,
        seen: MutableSet<String> = mutableSetOf(),
    ): List<String> {
        if (!seen.add(descriptor.serialName)) return emptyList()
        return (0 until descriptor.elementsCount).flatMap { i ->
            listOf(descriptor.getElementName(i)) + serialNames(descriptor.getElementDescriptor(i), seen)
        }
    }

    @Test
    fun `REQUEST 13 the client's removals delete one event or one workout by id, and PlanWriter's one is in deleteReplaced`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")

        assertEquals(setOf("deleteEvent", "deleteWorkout", "revokeOAuth"), clientWriteMethods(client, removal))
        // No query, so none of the endpoints' options that also delete the events or workouts added with it.
        assertTrue("\"/athlete/\${segment(athleteId)}/events/\$eventId\", emptyMap(), null" in clientBodies(client).getValue("deleteEvent"))
        assertTrue(
            "\"/athlete/\${segment(ownerId)}/workouts/\$workoutId\", emptyMap(), null" in clientBodies(client).getValue("deleteWorkout"),
        )
        val all = sources()
        val writer = all.getValue("app/PlanWriter.kt")
        val call =
            removalCall
                .findAll(writer)
                .single()
                .range.first
        val replace = writer.indexOf("private suspend fun deleteReplaced(")
        assertTrue(replace in 0 until call && call < writer.lastIndexOf("companion object"), "the delete is only in deleteReplaced")
    }

    @Test
    fun `REQUEST 13 nothing in src main names a removal but the client's two and one call of each per deletion path`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")
        val sent = { name: String ->
            clientBodies(client)
                .getValue(name)
                .lines()
                .single { "HttpMethod." in it }
                .trim()
        }

        assertEquals(
            listOf(
                "app/AvailabilityService.kt: session.client.deleteEvent(athleteId, shown.eventId)",
                "app/CalendarWorkoutEditService.kt: session.client.deleteEvent(athleteId, event.id)",
                "app/CalendarWorkoutEditService.kt: session.client.deleteEvent(pending.athleteId, pending.eventId)",
                "app/PlanWriter.kt: session.client.deleteEvent(athleteId, id)",
                "app/WorkoutDeleteService.kt: session.client.deleteEvent(athleteId, event.id)",
                "app/WorkoutDeleteService.kt: session.client.deleteWorkout(session.ownerId, workoutId)",
                "data/IntervalsClient.kt: suspend fun deleteEvent(",
                "data/IntervalsClient.kt: suspend fun deleteWorkout(",
                "data/IntervalsClient.kt: ${sent("deleteEvent")}",
                "data/IntervalsClient.kt: ${sent("deleteWorkout")}",
                "data/IntervalsClient.kt: when (val outcome = send(HttpMethod.Delete, path, emptyMap(), null)) {",
                "data/IntervalsClient.kt: is Outcome.Failure -> if (outcome.status != 401) throw outcome.toException(HttpMethod.Delete, path, \"failed\")",
            ).sorted(),
            codeLines(sources(), removalReference).sorted(),
        )
    }

    @Test
    fun `H RR-3 every request in src main, private helpers included, is sent by the client's one sender, send`() {
        val client = sources("data").getValue("data/IntervalsClient.kt")

        assertEquals(
            listOf(
                "data/DesktopOAuth.kt: val redirectUri = \"http://127.0.0.1:\${listener.localPort}/\"",
            ) +
                listOf(
                    "import io.ktor.client.HttpClient",
                    "import io.ktor.client.request.accept",
                    "import io.ktor.client.request.header",
                    "import io.ktor.client.request.parameter",
                    "import io.ktor.client.request.request",
                    "import io.ktor.client.request.setBody",
                    "private val http = HttpClient(engine)",
                    "http.request(if (body is OAuthForm) baseUrl.removeSuffix(\"/v1\") + path else baseUrl + path) {",
                    "override fun close() = http.close()",
                ).map { "data/IntervalsClient.kt: $it" }.sorted(),
            codeLines(sources(), requestSender).sorted(),
        )
        // The one request is send's, and send is called once, by withRetry, which every client method goes through.
        val sender = memberBodies(client)
        assertTrue("http.request(" in sender.getValue("send"))
        assertEquals(
            listOf("exchangeOAuthCode", "revokeOAuth", "withRetry"),
            sender.filterValues { Regex("""(?<!fun )\bsend\s*\(""").containsMatchIn(it) }.keys.toList(),
        )
    }

    @Test
    fun `H RR-3 the scans flag a Ktor delete, sent directly, from a private helper or through an import, and nothing else`() {
        val samples =
            mapOf(
                "data/Sample.kt" to
                    """
                    http.delete(url)
                    private suspend fun purge(url: String) = http.delete(url)
                    import io.ktor.client.request.delete
                    with(http) { delete(url) }
                    HttpClient(engine).post(url)
                    engine.execute(data)
                    window.fetch(url)
                    XMLHttpRequest()
                    WebSocket(url)
                    navigator.sendBeacon(url, data)
                    services.secretStore.delete(API_KEY_ACCOUNT)
                    import io.ktor.http.HttpMethod
                    """.trimIndent(),
            )
        val flagged = codeLines(samples, requestSender).map { it.substringAfter(": ") }

        assertEquals(
            samples.values
                .single()
                .lines()
                .take(10),
            flagged,
        )

        // A public method sending a removal through a private helper is a write and a removal.
        val client =
            """
            |class IntervalsClient {
            |    suspend fun getAthlete(id: String): AthleteDto = get("/athlete/${'$'}id")
            |
            |    suspend fun clearEvent(id: Long) = purge("/events/${'$'}id")
            |
            |    private suspend fun purge(path: String) = http.delete(baseUrl + path)
            |}
            """.trimMargin()
        assertEquals(setOf("clearEvent"), clientWriteMethods(client))
        assertEquals(setOf("clearEvent"), clientWriteMethods(client, removal))
    }

    @Test
    fun `REQUEST 13 a confirmed replace sends its deletes only after the apply, each of one event by id with no query`() =
        runTest {
            var appliedId = APPLIED_ID
            val tomorrow = today.plusDays(1)
            val events =
                listOf(1L to tomorrow, 2L to today.plusDays(4)).joinToString(",", "[", "]") { (id, date) ->
                    """{"id":$id,"category":"WORKOUT","start_date_local":"${date}T00:00:00","name":"Run","plan_folder_id":$APPLIED_ID}"""
                }
            server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") {
                respondJson("""{"training_plan_id":$appliedId,"timezone":"UTC"}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                val post = server.requests.lastOrNull { it.method == "POST" && it.path == "/athlete/$OWNER/folders" }
                val description = post?.let { Json.parseToJsonElement(it.body).jsonObject["description"] }
                val folder =
                    """{"id":$CREATED_FOLDER_ID,"athlete_id":"$OWNER","name":"${plan.spec.name}","start_date_local":"${plan.spec.startDate}T00:00:00","description":$description}"""
                respondJson(if (post == null) "[]" else "[$folder]")
            }
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", body = """{"id":$CREATED_FOLDER_ID,"name":"${plan.spec.name}"}""")
            var nextWorkoutId = FIRST_WORKOUT_ID
            server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { respondJson("""{"id":${nextWorkoutId++}}""") }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
            server.on(HttpMethod.Put, "/athlete/$OWNER/training-plan") { request ->
                appliedId = CREATED_FOLDER_ID
                respondJson(request.bodyText())
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = events)
            server.onJson(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+", body = "{}")
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services())
            val writer = PlanWriter(session, VerificationRunner(session))

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertIs<CreateResult.Success>(writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            val writes = server.writes()
            val apply = writes.indexOfFirst { it.method == "PUT" && it.path == "/athlete/$OWNER/training-plan" }
            val deletes = writes.withIndex().filter { it.value.method == "DELETE" }
            assertEquals(listOf("/athlete/$OWNER/events/1", "/athlete/$OWNER/events/2"), deletes.map { it.value.path })
            assertTrue(apply >= 0 && deletes.all { it.index > apply }, "${writes.map { "${it.method} ${it.path}" }}")
            assertTrue(deletes.all { it.value.query.isEmpty() && it.value.body.isEmpty() })
            session.close()
        }

    @Test
    fun `AC 115 no app source contains the removal method name`() {
        assertEquals(emptySet(), matching(sources("app"), removal))
    }

    @Test
    fun `AC 69 no domain source reads the clock`() {
        assertEquals(emptySet(), matching(sources("domain"), clockUse))
    }

    @Test
    fun `AC 114 domain imports no ktor, compose or data and data imports no domain`() {
        val lines = { files: Map<String, String>, pattern: Regex ->
            files.flatMap { (path, text) -> text.lines().filter { pattern.containsMatchIn(it) }.map { "$path: $it" } }
        }

        assertEquals(emptyList(), lines(sources("domain"), domainForbiddenImport))
        assertEquals(emptyList(), lines(sources("data"), dataForbiddenImport))
    }

    @Test
    fun `the scan patterns catch what they guard against`() {
        assertTrue(writeCall.containsMatchIn("client.updateWorkout(owner, id, body)"))
        assertTrue(writeCall.containsMatchIn("session.client.updateSportSettings(athleteId, id, mps)"))
        // A new client method writing through a private helper under any name is found, a read is not.
        val newWrite = "    suspend fun updateAthlete(id: String, body: Any) = put<AthleteDto>(\"/athlete/\$id\", body)\n"
        val newPost =
            "    suspend fun addNote(\n        id: String,\n    ): NoteDto =\n        postWithDuplicateCheck(\"/n\", id) { null }\n"
        val read = "    suspend fun getAthlete(id: String): AthleteDto = get(\"/athlete/\$id\")\n"
        val internalWrite = "    internal suspend fun updateFolder(id: String, body: Any) = put<FolderDto>(\"/folder/\$id\", body)\n"
        val helper =
            "    private suspend inline fun <reified T : Any> put(\n        path: String,\n    ): T = withRetry(HttpMethod.Put, path)\n"
        assertEquals(
            setOf("updateAthlete", "addNote", "updateFolder"),
            clientWriteMethods(
                newWrite + read + newPost + internalWrite + helper,
            ),
        )
        assertTrue(writeMethod.containsMatchIn("HttpMethod.Put"))
        assertTrue(removal.containsMatchIn("HttpMethod.Delete"))
        // However the method is spelled, and however the removal is referenced.
        listOf(
            "HttpMethod.Delete",
            "HttpMethod.parse(m)",
            "HttpMethod(\"PURGE\")",
            "send(\"DELETE\")",
            "val f = client::deleteEvent",
            "client.deleteEvent(a, 1)",
            "client.deleteWorkout(a, 1)",
        ).forEach { assertTrue(removalReference.containsMatchIn(it), it) }
        assertTrue(removalCall.containsMatchIn("run(client::deleteEvent)"))
        listOf("val f = client::updateEvent", "with(session.client) { updateEvent(id, eventId, body) }", "client.updateEvent(a, 1, b)")
            .forEach { assertTrue(eventUpdateReference.containsMatchIn(it), it) }
        assertTrue(codeLines(mapOf("x.kt" to " * The only caller of `IntervalsClient.updateEvent`."), eventUpdateReference).isEmpty())
        assertTrue(codeLines(mapOf("x.kt" to " * [deleteEvent] in a comment"), removalReference).isEmpty())
        assertTrue(clockUse.containsMatchIn("LocalDate.now()"))
        assertTrue(domainForbiddenImport.containsMatchIn("import com.runningcoach.data.PlanRecord"))
        assertTrue(dataForbiddenImport.containsMatchIn("import com.runningcoach.domain.Zone"))
    }

    /** Read-only routes for one athlete with an applied plan, a race to anchor on and an injury score to analyse. */
    private fun readOnlyRoutes() {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":$APPLIED_ID,"timezone":"UTC"}""")
        val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":$APPLIED_ID,"name":"Current block","start_date_local":"${start}T00:00:00"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/activities",
            body =
                """
                [{"id":"a2","start_date_local":"2027-02-28T09:00:00","type":"Run","distance":5000,"moving_time":1500,"elapsed_time":1500,"race":true},
                 {"id":"a1","start_date_local":"2027-02-23T07:00:00","type":"Run","distance":10000,"moving_time":3000},
                 {"id":"a3","start_date_local":"2027-02-16T07:00:00","type":"Run","distance":20000,"moving_time":6000},
                 {"id":"a4","start_date_local":"2027-02-09T07:00:00","type":"Run","distance":20000,"moving_time":6000},
                 {"id":"a5","start_date_local":"2027-02-02T07:00:00","type":"Run","distance":23000,"moving_time":6900}]
                """.trimIndent(),
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities/.+", body = """[{"id":"a2","icu_intervals":[]}]""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = """[{"id":"$today","injury":3}]""")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
    }

    private fun TestScope.services(clock: Clock = clockAt(today)) =
        AppServices(
            { server.engine },
            InMemorySecretStore(),
            PreferencesStore(dir.resolve("preferences.json")),
            clock,
            {},
            {},
            StandardTestDispatcher(testScheduler),
        )

    private fun clockAt(day: LocalDate) = Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)

    /** A constructor call of a write service or gate: the source set and file it is in, and its top-level arguments. */
    private data class Construction(
        val sourceSet: String,
        val path: String,
        val args: List<String>,
    ) {
        /** The argument for parameter [name] at [index], given by name or by position; null when the call leaves it out. */
        fun arg(
            name: String,
            index: Int,
        ): String? =
            args.firstOrNull { it.startsWith("$name =") }?.substringAfter("=")?.trim()
                ?: args.getOrNull(index)?.takeUnless { a -> args.take(index + 1).any { Regex("""^\w+ =""").containsMatchIn(it) } }
    }

    /** Each write service's recovery parameters, by name and position, as its constructor declares them. */
    private val recoveryParameters =
        mapOf(
            "MoveService" to listOf("recovery" to 1),
            "WorkoutDeleteService" to listOf("recovery" to 1),
            "CalendarWorkoutEditService" to listOf("recovery" to 2),
            "PlanWriter" to listOf("recovery" to 2),
            "AcceptService" to listOf("recovery" to 2, "batchRecovery" to 3),
            "ThresholdWriter" to listOf("recovery" to 1),
            "PlanDetailsWriter" to listOf("recovery" to 1),
            "AvailabilityService" to listOf("createRecovery" to 1, "changeRecovery" to 2),
        )

    /** Production sources with their source set (`main`, `commonMain`, `wasmJsMain`, …), comments left out. */
    private fun sourcesBySet(repo: File = RepoFiles.root): List<Triple<String, String, String>> =
        RepoFiles.kotlinSources(repo = repo).map { source ->
            val set =
                source.file.invariantSeparatorsPath
                    .substringBeforeLast("/kotlin/")
                    .substringAfterLast("/")
            val code =
                source.file
                    .readText()
                    .replace(Regex("""(?s)/\*.*?\*/"""), "")
                    .replace(Regex("""(?<![:"])//[^\n]*"""), "")
            Triple(set, source.path, code)
        }

    /** Every call of [type]'s constructor in [files] (not its declaration), with its arguments split at the top level. */
    private fun constructions(
        type: String,
        files: List<Triple<String, String, String>>,
    ): List<Construction> =
        files.flatMap { (set, path, code) ->
            Regex("""(?<![\w.])$type\s*\(""").findAll(code).mapNotNull { call ->
                val before = code.substring(0, call.range.first).trimEnd()
                if (before.endsWith("class") || before.endsWith("fun") || before.endsWith("constructor")) return@mapNotNull null
                Construction(set, path, topLevelArgs(code, call.range.last))
            }
        }

    /** The comma-separated arguments of the call whose `(` is at [open] in [code], nested brackets and lambdas kept whole. */
    private fun topLevelArgs(
        code: String,
        open: Int,
    ): List<String> {
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        for (c in code.substring(open + 1)) {
            when (c) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (depth == 0) break else depth--
            }
            if (c == ',' && depth == 0) {
                args += current.toString().trim()
                current.clear()
            } else {
                current.append(c)
            }
        }
        args += current.toString().trim()
        return args.filter { it.isNotEmpty() }
    }

    /**
     * The constructions outside the desktop app (`src/main`) that leave a recovery out or pass `null`: on the web such a
     * service falls back to a default that refuses every write, or to none, and a later shared graph must pass each
     * platform's recovery explicitly. The desktop restores on failure instead, so it may leave them out (DOMAIN "Accept").
     */
    private fun unrecovered(files: List<Triple<String, String, String>>): List<String> =
        recoveryParameters.flatMap { (type, parameters) ->
            constructions(type, files)
                .filter { it.sourceSet != "main" }
                .flatMap { call ->
                    parameters
                        .filter { (name, index) -> call.arg(name, index).let { it == null || it == "null" } }
                        .map { (name, _) -> "${call.path}: $type without $name" }
                }
        }

    @Test
    fun `every write service built outside the desktop app is given its recovery, so no browser write falls back to a refusing default`() {
        val files = sourcesBySet()
        // The scan sees the shared graph's write services, so a pass is not the scan finding nothing; the browser gives
        // that graph every recovery (BrowserSessionTest).
        assertTrue(constructions("MoveService", files).any { it.path == "app/SessionGraph.kt" })
        assertTrue(constructions("AcceptService", files).any { it.path == "app/SessionGraph.kt" })

        assertEquals(emptyList(), unrecovered(files))
    }

    @Test
    fun `outside the desktop app every write service is built in the SessionGraph, once per session, from its platform's recoveries`() {
        val files = sourcesBySet()

        val built =
            recoveryParameters.keys
                .flatMap { constructions(it, files) }
                .filter { it.sourceSet != "main" }
                .map { it.path }
                .toSet()

        assertEquals(setOf("app/SessionGraph.kt"), built)
    }

    @Test
    fun `the browser builds one SessionGraph per session, given every browser recovery, never a partial set`() {
        val graphs = constructions("SessionGraph", sourcesBySet()).filter { it.sourceSet == "wasmJsMain" }

        assertEquals(1, graphs.size, "$graphs")
        val recoveries = assertNotNull(graphs.single().arg("recoveries", 1), "${graphs.single()}")
        assertTrue(recoveries.endsWith(".forServices"), recoveries)
    }

    @Test
    fun `the recovery scan flags a browser or shared write service built without its recovery, and nothing on the desktop`() {
        val repo = dir.toFile()
        val snippets =
            mapOf(
                "src/wasmJsMain/kotlin/com/runningcoach/web/A.kt" to "val moves = MoveService(session)",
                "src/wasmJsMain/kotlin/com/runningcoach/web/B.kt" to "val moves = MoveService(session, BrowserMoveRecovery(journal))",
                "src/commonMain/kotlin/com/runningcoach/ui/C.kt" to "PlanDetailsWriter(\n    session,\n    null,\n)",
                "src/commonMain/kotlin/com/runningcoach/ui/D.kt" to "CalendarWorkoutEditService(session, recovery = recoveries.loose)",
                "src/commonMain/kotlin/com/runningcoach/ui/E.kt" to "AvailabilityService(session, creates) // no change recovery",
                "src/commonMain/kotlin/com/runningcoach/ui/F.kt" to "AcceptService(session, VerificationRunner(session), single, batch)",
                "src/main/kotlin/com/runningcoach/ui/G.kt" to "val moves = MoveService(session)",
                "src/commonMain/kotlin/com/runningcoach/app/H.kt" to
                    "class ThresholdWriter(\n    private val session: ThresholdSession,\n)",
            )
        snippets.forEach { (path, text) ->
            File(repo, path).apply {
                parentFile.mkdirs()
                writeText(text)
            }
        }

        assertEquals(
            listOf(
                "web/A.kt: MoveService without recovery",
                "ui/C.kt: PlanDetailsWriter without recovery",
                "ui/E.kt: AvailabilityService without changeRecovery",
            ).sorted(),
            unrecovered(sourcesBySet(repo)).sorted(),
        )
    }

    @Test
    fun `one write gate per session - production builds gates only in the sessions, and the browser opens one session with its own`() {
        val files = sourcesBySet()
        val gates = { type: String -> constructions(type, files).map { it.path }.toSet() }

        // The desktop session's own gate, and the browser coordinator's in-tab gate inside it.
        assertEquals(setOf("app/AthleteSession.kt", "app/BrowserWriteGuard.kt"), gates("WriteCoordinator"))
        // The browser session's one gate, built where a sign-in opens the session.
        assertEquals(setOf("web/BrowserSession.kt"), gates("BrowserWriteCoordinator"))
        // Every browser screen and service runs on the one session a sign-in opens; none builds another.
        val sessions = constructions("BrowserSession", files)
        assertEquals(1, sessions.size, "$sessions")
        assertEquals("BrowserWriteCoordinator(ownerId)", sessions.single().arg("writes", Int.MAX_VALUE))
    }

    @Test
    fun `AC 106 the browser's Dashboard and Calendar reads, shared code run on the desktop's engine, send no write`() =
        runTest {
            readOnlyRoutes()
            val client = testClient(server)
            val now = today.atTime(12, 0).toInstant(ZoneOffset.UTC).toKotlinInstant()
            val reads = AthleteReads(client, OWNER, listOf(OWNER), { now }, { TimeZone.UTC })
            val views = ReadOnlyViews(reads, { _, _ -> null }, { now })

            // The shared Dashboard as a browser with no record of the plan loads it: from the folder's shared details.
            val session = AthleteSession(client, OWNER, listOf(OWNER), services())
            val dashboard = DashboardHolder(session, backgroundScope, { _, _ -> null }, emptyFlow(), { it.message.orEmpty() }, {})
            dashboard.refresh().join()
            assertNull(dashboard.state.value.error, "${dashboard.state.value}")
            assertNotNull(dashboard.state.value.plan, "${dashboard.state.value}")
            assertTrue(server.requests.any { it.path == "/athlete/$OWNER/folders" }, "${server.requests.map { it.path }}")
            val (_, calendar) = views.calendar(OWNER, null)
            views.calendar(OWNER, calendar.month?.plusMonth(), APPLIED_ID)

            assertTrue(server.requests.isNotEmpty())
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            client.close()
        }

    @Test
    fun `AC 106 connect, refreshes, generator, analysis, reject, a non-writable Accept and a declined replace send no write`() =
        runTest {
            readOnlyRoutes()
            val connect = ConnectHolder(services(), backgroundScope)
            connect.onApiKey(TEST_API_KEY)
            connect.onOwnId(OWNER)
            connect.save().join()
            val session = assertNotNull(connect.state.value.session, "${connect.state.value}")
            // As the app root does: the session's analyses go by the units shown, the owner's until chosen.
            backgroundScope.launch { followDisplayUnits(session, DisplayHolder(services(), backgroundScope)) {} }

            val dashboard = DashboardHolder(session, backgroundScope)
            dashboard.refresh().join()
            assertNull(dashboard.state.value.error, "${dashboard.state.value}")
            val calendar = testCalendarHolder(session, backgroundScope)
            calendar.refresh().join()
            assertNull(calendar.state.value.error, "${calendar.state.value}")

            val generator =
                GeneratorHolder(
                    session,
                    PlanWriter(session, VerificationRunner(session)),
                    testPlanDetailsWriter(session),
                    backgroundScope,
                    StandardTestDispatcher(testScheduler),
                )
            testScheduler.runCurrent()
            generator.load().join()
            val start = PlanRequestValidator.defaultStartDate(today)
            generator.setName("Spring 10K")
            generator.setRaceDate(start.plusWeeks(RACE_WEEKS).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY)).toKotlinLocalDate())
            generator.setRaceDistance(TEN_K_M)
            generator.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()
            assertNotNull(generator.state.value.preview, "${generator.state.value}")
            generator.createAndApply().join()
            assertNotNull(generator.state.value.replacePrompt, "${generator.state.value}")
            generator.declineReplace()

            val suggestions =
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        AnalysisService(session),
                        AcceptService(session, VerificationRunner(session)),
                        ThresholdWriter(session),
                        testPlanDetailsWriter(session),
                        RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                    ),
                    backgroundScope,
                    DesktopAcceptPolicy,
                )
            testScheduler.runCurrent()
            suggestions.analyse().join()
            val listed = assertNotNull(suggestions.state.value.context, "${suggestions.state.value}").suggestions
            val advisory = listed.first { !it.writable }
            suggestions.accept(advisory).join()
            assertIs<AcceptResult.NotWritable>(suggestions.state.value.result)
            assertIs<AcceptResult.NotWritable>(
                AcceptService(session, VerificationRunner(session)).accept(advisory, acceptContext(APPLIED_ID)),
            )
            suggestions.reject(advisory).join()

            assertNull(suggestions.state.value.error)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    @Test
    fun `AC 107 with a coached athlete selected every folder and workout write of create and Accept is under the owner`() =
        runTest {
            val created = mutableListOf<String>()
            var nextWorkoutId = FIRST_WORKOUT_ID
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                val post = server.requests.lastOrNull { it.method == "POST" && it.path == "/athlete/$OWNER/folders" }
                val description = post?.let { Json.parseToJsonElement(it.body).jsonObject["description"] }
                val folder =
                    """{"id":$CREATED_FOLDER_ID,"athlete_id":"$OWNER","name":"${plan.spec.name}","start_date_local":"${plan.spec.startDate}T00:00:00","description":$description}"""
                respondJson(if (post == null) "[]" else "[$folder]")
            }
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", body = """{"id":$CREATED_FOLDER_ID,"name":"${plan.spec.name}"}""")
            server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { request ->
                val day =
                    Json
                        .parseToJsonElement(request.bodyText())
                        .jsonObject["day"]!!
                        .jsonPrimitive.int
                val id = nextWorkoutId++
                created += """{"id":$id,"folder_id":$CREATED_FOLDER_ID,"day":$day,"name":"w$day"}"""
                respondJson("""{"id":$id}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") { respondJson(created.joinToString(",", "[", "]")) }
            server.on(HttpMethod.Put, "/athlete/$OWNER/workouts/.+") { respondJson("""{"id":$FIRST_WORKOUT_ID}""") }
            server.on(HttpMethod.Put, "/athlete/$COACHED/training-plan") { request -> respondJson(request.bodyText()) }
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/events", body = "[]")
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services())
            session.select(COACHED)

            val result =
                PlanWriter(
                    session,
                    VerificationRunner(session),
                ).create(plan, CreateMode.CREATE_AND_APPLY)
            assertIs<CreateResult.Success>(result, "$result")
            val first = plan.workouts.minBy { it.day }
            // As an analysis of the created folder would read it: the created workout carries no steps or description.
            val edit =
                writableSuggestion(
                    result.workoutIds.first(),
                    first.date.toJavaLocalDate(),
                ).copy(before = WorkoutSnapshot("w${first.day}", null, ""))
            val prefs = session.services.prefs.load()
            val storedRecord = prefs.plans[CREATED_FOLDER_ID.toString()]
            val context =
                acceptContext(CREATED_FOLDER_ID).copy(
                    preEditStartDate = plan.spec.startDate,
                    analysedWorkouts = session.folderWorkouts(CREATED_FOLDER_ID),
                    analysedRecord = storedRecord,
                )
            val accepted = AcceptService(session, VerificationRunner(session)).accept(edit, context)
            assertTrue(accepted is AcceptResult.Success || accepted is AcceptResult.VerificationFailed, "$accepted")

            val libraryWrites =
                server.writes().filter {
                    (it.method == "POST" && (it.path.endsWith("/folders") || it.path.endsWith("/workouts"))) ||
                        (it.method == "PUT" && "/workouts/" in it.path)
                }
            assertTrue(libraryWrites.any { it.method == "PUT" }, "${server.writes()}")
            assertEquals(1 + plan.workouts.size + 1, libraryWrites.size)
            assertTrue(libraryWrites.all { it.path.startsWith("/athlete/$OWNER/") }, "$libraryWrites")
            session.close()
        }

    @Test
    fun `AC 104 creating a plan that starts before today is a preflight failure with no write`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            val session =
                AthleteSession(
                    testClient(server),
                    OWNER,
                    listOf(OWNER),
                    services(
                        clockAt(
                            plan.spec.startDate
                                .toJavaLocalDate()
                                .plusDays(1),
                        ),
                    ),
                )

            val result = PlanWriter(session, VerificationRunner(session)).create(plan, CreateMode.CREATE_ONLY)

            assertEquals(PlanWriter.PREFLIGHT_CALL, assertIs<CreateResult.Failure>(result).failedCall)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            session.close()
        }

    private fun acceptContext(folderId: Long) =
        AcceptContext(
            folderId,
            DanielsMethod(),
            raceDate = null,
            expectedWorkoutCount = 1,
            preEditLongRunFlagged = 0,
            preEditStartDate = null,
            analysedWorkouts = emptyList(),
        )

    private fun writableSuggestion(
        workoutId: Long,
        date: LocalDate,
    ) = Suggestion(
        ruleId = RuleIds.rule(1),
        reason = "Week over the ceiling.",
        citation = "Daniels' Running Formula ch. 4",
        targetWorkoutId = workoutId,
        targetDate = date.toKotlinLocalDate(),
        groupId = null,
        writable = true,
        before = WorkoutSnapshot("Easy 5.0 mi", null, "- Easy 50m"),
        after = WorkoutSnapshot("Easy 4.0 mi", null, "- Easy 40m"),
        currentValue = null,
        proposedValue = null,
        fingerprint = "owner-path",
    )

    @Test
    fun `web shell follows the Suggestions athlete and locks on recovery refresh`() {
        val shell = productionSource("ui/ReadOnlyShell.kt")
        val main = productionSource("web/Main.kt")
        val screen = productionSource("ui/SuggestionsScreen.kt")
        assertTrue("summary.follow(suggestions.state)" in shell)
        assertTrue("LockSource(suggestionsRecovery.busy, { it })" in main)
        assertTrue("remember(holder.selectedAthleteId, state.selectionEpoch)" in screen)
        assertTrue("state.selectionEpoch ?: holder.selectionEpoch" in screen)
    }

    private fun productionSource(suffix: String): String = sourcesBySet().single { it.second.endsWith(suffix) }.third

    @Test
    fun `Suggestions wires policy recovery epoch and desktop logging explicitly`() {
        val holder = productionSource("ui/SuggestionsHolder.kt")
        val screen = productionSource("ui/SuggestionsScreen.kt")
        val shell = productionSource("ui/ReadOnlyShell.kt")
        val browser = productionSource("web/BrowserSuggestionsSession.kt")
        val browserRecovery = productionSource("web/BrowserSuggestionsRecovery.kt")
        val main = productionSource("web/Main.kt")
        val app = productionSource("ui/App.kt")
        val desktop = productionSource("ui/DesktopSuggestionsSession.kt")

        assertTrue("session::log" in holder)
        assertTrue("session.selectionChanges.collect" in holder)
        assertTrue("session.selectionChanges" in browser)
        assertTrue("session.selectionChanges" in desktop)
        assertTrue("realignHere.show(context, suggestion, state.selectionEpoch" in screen)
        assertTrue("card.show(context, null, state.selectionEpoch" in screen)
        assertTrue("summary.follow(suggestions.state)" in shell)
        assertTrue("accepting.accept(suggestion, context, athleteId, selectionEpoch)" in browser)
        assertTrue("accepting.acceptCalendar(suggestion, check, athleteId, selectionEpoch)" in browser)
        assertTrue("LockSource(suggestionsRecovery.busy, { it })" in main)
        assertTrue("threshold.refresh()" in browserRecovery)
        assertTrue("followSuggestionWrites(suggestions, events)" in app)
        assertTrue("session.acceptLog(message)" in desktop)
        assertEquals(2, Regex(Regex.escape("gate.refresh(")).findAll(screen).count())
        assertFalse("LaunchedEffect(acceptRecovery, tab, athlete)" in shell)
        assertFalse("LaunchedEffect(planRecovery, tab, athlete)" in shell)
        assertFalse("LaunchedEffect(detailsRecovery, tab, athlete)" in shell)
        assertFalse("timeOff.threshold.refresh()" in shell)
        assertTrue(Regex("""acceptRecovery\.confirmChecked\(id\)[\s\S]{0,180}suggestions\.markStale\(\)""").containsMatchIn(shell))
        assertTrue(
            Regex("""planRecovery\.check\(id, pendingAthlete, retry\)[\s\S]{0,300}suggestions\.markStale\(\)""").containsMatchIn(shell),
        )
        assertTrue(Regex("""detailsRecovery\.release\(write\)[\s\S]{0,400}suggestions\.markStale\(\)""").containsMatchIn(shell))
        assertFalse("PlanHistoryGate" in browserRecovery)
        assertTrue("WriteRecoveries(planDetails = DesktopPlanDetailsRecovery)" in app)
    }

    @Test
    fun `Suggestions policies have no desktop fail-open defaults and obsolete seams stay deleted`() {
        val holder = productionSource("ui/SuggestionsHolder.kt")
        val screen = productionSource("ui/SuggestionsScreen.kt")
        val contract = productionSource("ui/SuggestionsSession.kt")
        val list = productionSource("ui/SuggestionsList.kt")

        assertTrue("internal val policy: AcceptPolicy" in holder)
        assertFalse("policy: AcceptPolicy = DesktopAcceptPolicy" in holder)
        assertFalse("policy: AcceptPolicy = DesktopAcceptPolicy" in screen)
        assertFalse("saveGoal(" in contract)
        assertFalse("pendingWritable:" in holder)
        assertFalse("fun injuryDateSelectable(date:" in holder)
        assertFalse("holder: SuggestionsHolder" in list)
    }

    private companion object {
        const val OWNER = "i900021"
        const val COACHED = "i900022"
        const val APPLIED_ID = 500L
        const val CREATED_FOLDER_ID = 501L
        const val FIRST_WORKOUT_ID = 5000L
        const val RACE_WEEKS = 11L
        val AVAILABILITY_FIELDS = listOf("training_availability", "max_training_time", "can_train_sports")
    }
}
