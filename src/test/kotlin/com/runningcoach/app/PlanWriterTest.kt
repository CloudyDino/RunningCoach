package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.DesktopPreferencesAccess
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.NEW_PLAN_REPLACES
import com.runningcoach.ui.ReplaceWrite
import com.runningcoach.ui.replacePlanText
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.readText
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanWriterTest {
    @TempDir
    lateinit var dir: Path

    private var server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY

    // The day the app clock reads, so a test may move it on (past midnight) mid-write.
    private var clockDay = today
    private val clock: Clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)

            override fun instant(): Instant = clockDay.atStartOfDay(ZoneOffset.UTC).toInstant()
        }
    private val plan: GeneratedPlan = PlanFixtures.plan(PlanFixtures.request(DanielsMethod()), 1.2)
    private val planStartingToday: GeneratedPlan by lazy {
        PlanFixtures.plan(
            PlanFixtures.request(DanielsMethod()).copy(startDate = today.toKotlinLocalDate()),
            1.2,
        )
    }
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    /** A stateful stand-in for the owner's library and the coached athlete's applied plan. */
    private inner class Intervals(
        existingFolders: List<String> = emptyList(),
        var appliedPlanId: Long? = null,
        private val appliedPlanJson: String? = null,
        var events: String = "[]",
        private val failingWorkoutDay: Int? = null,
        private val failApply: Boolean = false,
        private val stripDescription: Boolean = false,
        private val failingDelete: Long? = null,
        var timezone: String? = "UTC",
        var activities: String = "[]",
    ) {
        val folders = existingFolders.mapIndexed { i, name -> """{"id":${i + 1},"name":"$name"}""" }.toMutableList()
        val workouts = mutableListOf<String>()
        var appliedStart: String? = null
        var plansAtFirstVerification: Map<String, PlanRecord>? = null
        var onFolderList: () -> Unit = {}
        var onWorkoutPost: () -> Unit = {}
        var onPlanApply: () -> Unit = {}
        val deleted = mutableListOf<Long>()
        var failActivities = false
        private var nextWorkoutId = WORKOUT_ID_BASE

        init {
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                onFolderList()
                if (server.writes().isNotEmpty() && plansAtFirstVerification == null) plansAtFirstVerification = store.load().plans
                respondJson(folders.joinToString(",", "[", "]"))
            }
            server.on(HttpMethod.Post, "/athlete/$OWNER/folders") { request ->
                val body = body(request)
                val description = if (stripDescription) "null" else body["description"].toString()
                folders +=
                    """{"id":$FOLDER_ID,"name":${body["name"]},"start_date_local":${body["start_date_local"]},"description":$description}"""
                respondJson("""{"id":$FOLDER_ID,"name":${body["name"]}}""")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") { respondJson(workouts.joinToString(",", "[", "]")) }
            server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { request ->
                onWorkoutPost()
                val body = body(request)
                if (body["day"]!!.jsonPrimitive.int == failingWorkoutDay) {
                    respondJson("{}", HttpStatusCode.InternalServerError)
                } else {
                    val id = nextWorkoutId++
                    workouts += """{"id":$id,"folder_id":${body["folder_id"]},"day":${body["day"]},"name":${body["name"]}}"""
                    respondJson("""{"id":$id}""")
                }
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/training-plan") {
                val start = appliedStart?.let { ""","training_plan_start_date":"$it"""" }.orEmpty()
                val embedded = appliedPlanJson?.let { ""","training_plan":$it""" }.orEmpty()
                val zone = timezone?.let { ""","timezone":"$it"""" }.orEmpty()
                respondJson("""{"training_plan_id":$appliedPlanId$zone$start$embedded}""")
            }
            server.on(HttpMethod.Put, "/athlete/$COACHED/training-plan") { request ->
                if (failApply) return@on respondJson("{}", HttpStatusCode.ServiceUnavailable)
                val text = request.bodyText()
                val body = Json.parseToJsonElement(text).jsonObject
                appliedPlanId = body["training_plan_id"]!!.jsonPrimitive.long
                appliedStart = body["training_plan_start_date"]!!.jsonPrimitive.content
                onPlanApply()
                respondJson(text)
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/activities") {
                if (failActivities) respondJson("{}", HttpStatusCode.ServiceUnavailable) else respondJson(activities)
            }
            server.on(HttpMethod.Get, "/athlete/$COACHED/events") {
                val left = Json.parseToJsonElement(events).jsonArray.filter { it.jsonObject["id"]!!.jsonPrimitive.long !in deleted }
                respondJson(JsonArray(left).toString())
            }
            server.on(HttpMethod.Delete, "/athlete/$COACHED/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                if (id == failingDelete) return@on respondJson("{}", HttpStatusCode.ServiceUnavailable)
                deleted += id
                respondJson("{}")
            }
        }

        private suspend fun body(request: HttpRequestData) = Json.parseToJsonElement(String(request.body.toByteArray())).jsonObject
    }

    private lateinit var session: AthleteSession

    /** [folder] written as the app confirms a replace: once, raising the prompt, then again with that prompt's token. */
    private suspend fun PlanWriter.confirmed(folder: FolderToWrite): CreateResult {
        val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(write(folder, CreateMode.CREATE_AND_APPLY))
        return write(folder, CreateMode.CREATE_AND_APPLY, token = prompt.token)
    }

    private fun writer(preferences: PreferencesAccess = DesktopPreferencesAccess(store, Dispatchers.IO)): PlanWriter {
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, preferences = preferences)
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return PlanWriter(session, VerificationRunner(session))
    }

    private fun postedDays() =
        server.writes().filter { it.path == "/athlete/$OWNER/workouts" }.map {
            Json
                .parseToJsonElement(it.body)
                .jsonObject["day"]!!
                .jsonPrimitive.int
        }

    @Test
    fun `missing safety history refuses plan creation before any remote write`() =
        runTest {
            Intervals()
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences = throw PreferencesAccessException("safety history is missing")
                }
            val result = assertIs<CreateResult.Failure>(writer(access).create(plan, CreateMode.CREATE_ONLY))
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertTrue("safety history is missing" in result.message)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `a failed safety record after applying reports what was written and stops before deletion`() =
        runTest {
            val intervals = Intervals()
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences =
                        throw PreferencesAccessException("safety history changed")
                }
            val result = assertIs<CreateResult.Failure>(writer(access).create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertTrue("safety history changed" in result.message)
            assertTrue("plan was applied" in result.message)
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
            assertTrue(server.writes().none { it.method == "DELETE" })
        }

    @Test
    fun `replacement prompt refuses when safety history disappears after preflight`() =
        runTest {
            Intervals(appliedPlanId = APPLIED_ID)
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            var reads = 0
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences {
                        if (++reads > 1) throw PreferencesAccessException("safety history is missing")
                        return backing.load()
                    }
                }
            val result = assertIs<CreateResult.Failure>(writer(access).create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertTrue("safety history is missing" in result.message)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `replacement prompt uses the injected safety history`() =
        runTest {
            storeMoved(mapOf(2L to COACHED))
            val events = event(2, today.plusDays(2), null)
            Intervals(appliedPlanId = APPLIED_ID, events = "[$events]")
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences = backing.load().copy(plans = emptyMap())
                }
            val prompt = assertNotNull(writer(access).replacePrompt(COACHED))
            assertEquals(0, prompt.info.futureWorkoutEventCount)
            assertTrue(prompt.token.eventIds.isEmpty())
        }

    @Test
    fun `replacement does not delete announced workouts if safety history disappears after applying`() =
        runTest {
            val events = event(1, today.plusDays(1), APPLIED_ID)
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = "[$events]")
            val backing = DesktopPreferencesAccess(store, Dispatchers.IO)
            var unavailable = false
            val access =
                object : PreferencesAccess by backing {
                    override suspend fun load(): AppPreferences {
                        if (unavailable) throw PreferencesAccessException("safety history is missing")
                        return backing.load()
                    }

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
                        val result = backing.update(transform)
                        unavailable = true
                        return result
                    }
                }
            val writer = writer(access)
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            val result =
                assertIs<CreateResult.Failure>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))
            assertTrue("safety history" in result.message)
            assertTrue("old workouts couldn't be deleted" in result.message)
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
            assertTrue(server.writes().none { it.method == "DELETE" })
        }

    @Test
    fun `AC 83 create only posts one folder then one workout per planned workout under the owner and no apply`() =
        runTest {
            Intervals()

            val result = assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_ONLY))

            val writes = server.writes()
            val description =
                Json
                    .parseToJsonElement(writes.first().body)
                    .jsonObject["description"]!!
                    .jsonPrimitive.content
            assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, OWNER, COACHED, FOLDER_ID))
            assertEquals(listOf("POST" to "/athlete/$OWNER/folders"), writes.take(1).map { it.method to it.path })
            assertEquals(List(plan.workouts.size) { "POST" to "/athlete/$OWNER/workouts" }, writes.drop(1).map { it.method to it.path })
            assertTrue(
                writes.drop(1).all {
                    Json
                        .parseToJsonElement(it.body)
                        .jsonObject["folder_id"]!!
                        .jsonPrimitive.long == FOLDER_ID
                },
            )
            assertTrue(server.requests.none { it.method == "PUT" })
            assertEquals(false, result.applied)
            // AC 92 for create only: the report is read back with GETs after the last workout POST.
            assertEquals(TEN_CHECKS, result.report.checks.size)
            assertWrittenChecksPass(result)
            val afterWrites = server.requests.drop(server.requests.indexOfLast { it.method != "GET" } + 1)
            assertTrue(afterWrites.all { it.method == "GET" })
            assertTrue(
                afterWrites.map { it.path }.containsAll(listOf("/athlete/$OWNER/folders", "/athlete/$OWNER/workouts")),
                "$afterWrites",
            )
        }

    @Test
    fun `new folder POST includes the rounded starting CTL and ATL without changing the folder document`() =
        runTest {
            Intervals()

            assertIs<CreateResult.Success>(
                writer().create(
                    plan,
                    CreateMode.CREATE_ONLY,
                    startingFitness = 51.6,
                    startingFatigue = 47.4,
                ),
            )

            val body = Json.parseToJsonElement(server.writes().first().body).jsonObject
            assertEquals(52, body.getValue("starting_ctl").jsonPrimitive.int)
            assertEquals(47, body.getValue("starting_atl").jsonPrimitive.int)
            assertEquals(plan.spec.name, body.getValue("name").jsonPrimitive.content)
            assertEquals("${plan.spec.folderStart}T00:00:00", body.getValue("start_date_local").jsonPrimitive.content)
            assertFalse("rollout_weeks" in body)
            assertTrue(server.writes().none { it.method == "PUT" && it.path.contains("/folders/") })
        }

    @Test
    fun `new plans carry the configured shared ceiling from the applied plan`() =
        runTest {
            Intervals()
            val source =
                PlanRecord(
                    99,
                    OWNER,
                    COACHED,
                    MethodId.DANIELS.name,
                    volumeCeilingMeters = 24_000.0,
                    volumeCeilingSeconds = 9_000.0,
                    volumeCeilingMetersConfigured = true,
                    volumeCeilingSecondsConfigured = true,
                )

            assertIs<CreateResult.Success>(
                writer().create(plan, CreateMode.CREATE_ONLY, carryCeilingFrom = source),
            )

            val description =
                Json
                    .parseToJsonElement(server.writes().first().body)
                    .jsonObject
                    .getValue("description")
                    .jsonPrimitive.content
            val shared = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, OWNER, COACHED, FOLDER_ID)).record
            assertEquals(24_000.0, shared.volumeCeilingMeters)
            assertEquals(9_000.0, shared.volumeCeilingSeconds)
            assertTrue(shared.volumeCeilingMetersConfigured)
            assertTrue(shared.volumeCeilingSecondsConfigured)
        }

    @Test
    fun `a folder whose shared details were stripped is not reported as verified`() =
        runTest {
            Intervals(stripDescription = true)
            val result = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_ONLY))
            assertTrue("plan details did not read back as sent" in result.message)
        }

    @Test
    fun `AC 84 the folder body is a Monday PLAN for Run with PACE targets`() =
        runTest {
            Intervals()

            writer().create(plan, CreateMode.CREATE_ONLY)

            val body = Json.parseToJsonElement(server.writes().first().body).jsonObject
            assertEquals("PLAN", body["type"]!!.jsonPrimitive.content)
            val start = body["start_date_local"]!!.jsonPrimitive.content
            assertEquals("${plan.spec.startDate.toJavaLocalDate()}T00:00:00", start)
            assertEquals(DayOfWeek.MONDAY, LocalDate.parse(start.take(DATE_LENGTH)).dayOfWeek)
            assertEquals(listOf("Run"), body["activity_types"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("PACE"), body["workout_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
        }

    @Test
    fun `AC 130, 136 a Thursday start sends its folder Monday to the folder and the apply and stores the Thursday`() =
        runTest {
            Intervals()
            val thursday = today.plusDays(1)
            check(thursday.dayOfWeek == DayOfWeek.THURSDAY)
            val monday = thursday.minusDays(3)
            val thursdayPlan = PlanFixtures.plan(PlanFixtures.request(DanielsMethod()).copy(startDate = thursday.toKotlinLocalDate()), 1.2)

            val result =
                assertIs<CreateResult.Success>(writer().create(thursdayPlan, CreateMode.CREATE_AND_APPLY))

            val folder = Json.parseToJsonElement(server.writes().first().body).jsonObject
            assertEquals("${monday}T00:00:00", folder["start_date_local"]!!.jsonPrimitive.content)
            val apply = Json.parseToJsonElement(server.writes().single { it.method == "PUT" }.body).jsonObject
            assertEquals(monday.toString(), apply["training_plan_start_date"]!!.jsonPrimitive.content)
            assertEquals(
                thursdayPlan.workouts.map { monday.plusDays(it.day.toLong()) },
                thursdayPlan.workouts.map { it.date.toJavaLocalDate() },
            )
            assertTrue(thursdayPlan.workouts.none { it.date < thursday.toKotlinLocalDate() }, "a workout before the Thursday start")
            val record = store.load().plans.getValue("$FOLDER_ID")
            assertEquals(thursday.toString(), record.requestedStartDate)
            val alignment = result.report.checks.single { it.name == CheckNames.START_ALIGNMENT }
            assertEquals(CheckStatus.PASS, alignment.status, alignment.detail)
        }

    @Test
    fun `AC 140 a plan whose workouts are not dated from its Monday folder start sends nothing`() =
        runTest {
            Intervals()
            // Each day is two more than its date's offset from the folder Monday, so intervals.icu would date it two days late.
            val drifted = plan.copy(workouts = plan.workouts.map { it.copy(day = it.day + 2) })

            val result = assertIs<CreateResult.Failure>(writer().create(drifted, CreateMode.CREATE_AND_APPLY))

            assertEquals(PlanWriter.PREFLIGHT_CALL, result.failedCall)
            assertTrue("Monday" in result.message, result.message)
            assertTrue(server.requests.isEmpty(), "${server.requests}")
        }

    @Test
    fun `AC 85 workouts are posted in ascending day order even when supplied out of order`() =
        runTest {
            Intervals()
            val shuffled = plan.copy(workouts = plan.workouts.shuffled(Random(SHUFFLE_SEED)))
            check(shuffled.workouts.map { it.day } != shuffled.workouts.map { it.day }.sorted())

            writer().create(shuffled, CreateMode.CREATE_ONLY)

            assertEquals(plan.workouts.map { it.day }.sorted(), postedDays())
        }

    @Test
    fun `AC 86 an existing folder with exactly the plan name fails with no write`() =
        runTest {
            Intervals(existingFolders = listOf(plan.spec.name.uppercase(), plan.spec.name))

            val result = writer().create(plan, CreateMode.CREATE_AND_APPLY)

            assertEquals(CreateResult.FolderExists(plan.spec.name), result)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `AC 86 a folder whose name differs only in case does not block creation`() =
        runTest {
            val variant = plan.spec.name.uppercase()
            check(variant != plan.spec.name)
            Intervals(existingFolders = listOf(variant, "${plan.spec.name} "))

            assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_ONLY))

            assertEquals("POST" to "/athlete/$OWNER/folders", server.writes().first().let { it.method to it.path })
        }

    @Test
    fun `AC 87 create and apply with no applied plan writes and applies without a replace prompt`() =
        runTest {
            Intervals(appliedPlanId = null)

            val result = assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_AND_APPLY))

            assertTrue(result.applied)
            assertEquals(plan.workouts.size, result.workoutIds.size)
            assertEquals("PUT" to "/athlete/$COACHED/training-plan", server.writes().last().let { it.method to it.path })
        }

    @Test
    fun `AC 88 the apply PUT targets the selected athlete with exactly the plan id and Monday start date`() =
        runTest {
            Intervals()

            writer().create(plan, CreateMode.CREATE_AND_APPLY)

            val put = server.writes().single { it.method == "PUT" }
            assertEquals("/athlete/$COACHED/training-plan", put.path)
            val body = Json.parseToJsonElement(put.body).jsonObject
            assertEquals(setOf("training_plan_id", "training_plan_start_date"), body.keys)
            assertEquals(FOLDER_ID, body["training_plan_id"]!!.jsonPrimitive.long)
            assertEquals(
                plan.spec.startDate
                    .toJavaLocalDate()
                    .toString(),
                body["training_plan_start_date"]!!.jsonPrimitive.content,
            )
            assertEquals(
                DayOfWeek.MONDAY,
                plan.spec.startDate
                    .toJavaLocalDate()
                    .dayOfWeek,
            )
        }

    @Test
    fun `AC 89 an applied plan returns a replace confirmation naming it before any write`() =
        runTest {
            Intervals(appliedPlanId = APPLIED_ID, appliedPlanJson = """{"id":$APPLIED_ID,"name":"Spring plan"}""")

            val result = writer().create(plan, CreateMode.CREATE_AND_APPLY)

            assertEquals("Spring plan", assertIs<CreateResult.NeedsReplaceConfirmation>(result).info.currentPlanName)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `AC 89 an applied plan without an embedded name is named by its id`() =
        runTest {
            Intervals(appliedPlanId = APPLIED_ID)

            val result = writer().create(plan, CreateMode.CREATE_AND_APPLY)

            assertEquals("plan $APPLIED_ID", assertIs<CreateResult.NeedsReplaceConfirmation>(result).info.currentPlanName)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `AC 91, REQUEST 13, 14 a later-starting replace keeps earlier workouts and deletes from the new start`() =
        runTest {
            val tomorrow = today.plusDays(1)
            val replacementStart = plan.spec.startDate.toJavaLocalDate()
            val events =
                listOf(
                    event(1, tomorrow, APPLIED_ID),
                    event(2, replacementStart, APPLIED_ID),
                    event(3, today.minusDays(1), APPLIED_ID),
                    event(4, today.plusDays(2), OTHER_FOLDER_ID),
                    event(5, today, APPLIED_ID),
                    event(6, today.plusDays(9), APPLIED_ID, category = "RACE_A"),
                    event(7, today.plusDays(3), APPLIED_ID, category = "NOTE"),
                    event(8, today.plusDays(4), null, category = "SICK"),
                    event(9, today.plusDays(6), null, category = "HOLIDAY"),
                    event(10, today.plusDays(7), null),
                )
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            // This week's workouts are kept; replacement starts on the new plan's Monday.
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 1, replacementStart.toKotlinLocalDate()), prompt.info)
            assertEquals(setOf(2L), prompt.token.eventIds)
            assertTrue(
                "Workouts before ${formatShortDate(checkNotNull(prompt.info.deleteFrom))} will be kept." in
                    replacePlanText(prompt.info, NEW_PLAN_REPLACES),
            )
            // A workout of the replaced plan that appears after the prompt was not counted, so it is not deleted.
            intervals.events = (events + event(11, today.plusDays(8), APPLIED_ID)).joinToString(",", "[", "]")

            val result = assertIs<CreateResult.Success>(writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(null, result.deleteFailure)
            assertEquals(listOf(2L), intervals.deleted)
            assertEquals(prompt.info.futureWorkoutEventCount, intervals.deleted.size)
            val writes = server.writes().map { "${it.method} ${it.path}" }
            val apply = writes.indexOf("PUT /athlete/$COACHED/training-plan")
            assertEquals(listOf(2).map { "DELETE /athlete/$COACHED/events/$it" }, writes.drop(apply + 1))
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
        }

    @Test
    fun `non-Monday replacement deletes from Monday of the new plan's start week`() =
        runTest {
            val replacementStart = today.plusDays(9)
            val boundary =
                replacementStart.with(
                    java.time.temporal.TemporalAdjusters
                        .previousOrSame(DayOfWeek.MONDAY),
                )
            val futurePlan =
                PlanFixtures.plan(
                    PlanFixtures
                        .request(DanielsMethod())
                        .copy(startDate = replacementStart.toKotlinLocalDate()),
                    1.2,
                )
            val events =
                listOf(
                    event(21, today.plusDays(3), APPLIED_ID),
                    event(22, boundary, APPLIED_ID),
                    event(23, boundary.plusDays(1), APPLIED_ID),
                    event(24, replacementStart, APPLIED_ID),
                    event(25, replacementStart.plusDays(2), APPLIED_ID),
                )
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()
            val prompt =
                assertIs<CreateResult.NeedsReplaceConfirmation>(
                    writer.create(futurePlan, CreateMode.CREATE_AND_APPLY),
                )

            assertEquals(
                ReplaceInfo("plan $APPLIED_ID", 4, boundary.toKotlinLocalDate()),
                prompt.info,
            )
            assertEquals(setOf(22L, 23L, 24L, 25L), prompt.token.eventIds)
            assertTrue(
                "Workouts before ${formatShortDate(boundary.toKotlinLocalDate())} will be kept." in
                    replacePlanText(prompt.info, NEW_PLAN_REPLACES),
            )

            val result =
                assertIs<CreateResult.Success>(
                    writer.create(futurePlan, CreateMode.CREATE_AND_APPLY, token = prompt.token),
                )

            assertEquals(null, result.deleteFailure)
            assertEquals(listOf(22L, 23L, 24L, 25L), intervals.deleted)
            assertTrue(intervals.deleted.none { it == 21L })
        }

    @Test
    fun `REQUEST 13 a failed delete stops the deletions, keeps the new plan applied and says how many are left`() =
        runTest {
            val events = listOf(1L, 2L, 3L).map { event(it, today.plusDays(it), APPLIED_ID) }.joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events, failingDelete = 2)
            val writer = writer()
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))

            val result =
                assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(PlanWriter.notDeleted(2, 3), result.deleteFailure)
            assertEquals("2 of 3 old workouts couldn't be deleted; remove them in intervals.icu.", result.deleteFailure)
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
            assertEquals(listOf(1L), intervals.deleted)
            // The failing delete is retried as the one event it names, and nothing after it is sent.
            val deletes = server.writes().filter { it.method == "DELETE" }.map { it.path.substringAfterLast('/') }
            assertEquals(listOf("1") + List(IntervalsClient.MAX_ATTEMPTS) { "2" }, deletes)
        }

    @Test
    fun `REQUEST 14 once the athlete has run today, today's planned workout is neither counted nor deleted`() =
        runTest {
            val events =
                listOf(event(1, today, APPLIED_ID), event(2, today.plusDays(1), APPLIED_ID), event(3, today.minusDays(1), APPLIED_ID))
            val ran = """[{"id":"r1","start_date_local":"${today}T07:00:00","type":"Run","distance":5000,"moving_time":1500}]"""
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"), activities = ran)
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 1, today.plusDays(1).toKotlinLocalDate()), prompt.info)
            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(2L), intervals.deleted)
        }

    @Test
    fun `REQUEST 14 a revision holding today is written while today's run is not done, and refused once it is`() =
        runTest {
            val fromToday = PlanFixtures.plan(PlanFixtures.request(DanielsMethod()).copy(startDate = today.toKotlinLocalDate()), 1.2)
            val revision = {
                FolderToWrite
                    .of(
                        fromToday,
                    ) { DtoMapping.planRecord(fromToday, it, OWNER, COACHED) }
                    .copy(revises = APPLIED_ID)
            }
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            intervals.activities =
                """[{"id":"r1","start_date_local":"${today}T07:00:00","type":"Run","distance":5000,"moving_time":1500}]"""
            val writer = writer()

            val refused = writer.confirmed(revision())

            assertEquals(CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.NEW_DAY, newDay = true), refused)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            intervals.activities = "[]"
            val written = writer.confirmed(revision())

            assertIs<CreateResult.Success>(written)
            assertEquals(
                "${mondayOnOrBefore(today)}T00:00:00",
                Json
                    .parseToJsonElement(server.writes().first().body)
                    .jsonObject["start_date_local"]!!
                    .jsonPrimitive.content,
            )
        }

    /** A revision of the applied plan, from today, applied once confirmed. */
    private fun revisionFromToday(): FolderToWrite {
        val fromToday = PlanFixtures.plan(PlanFixtures.request(DanielsMethod()).copy(startDate = today.toKotlinLocalDate()), 1.2)
        return FolderToWrite.of(fromToday) { DtoMapping.planRecord(fromToday, it, OWNER, COACHED) }.copy(revises = APPLIED_ID)
    }

    /** The apply PUTs sent so far. */
    private fun applies() = server.writes().filter { it.method == "PUT" && it.path == "/athlete/$COACHED/training-plan" }

    @Test
    fun `RR-1 midnight passing during the POSTs refuses the apply as a new day and leaves the created folder unapplied`() =
        runTest {
            val events = listOf(event(1, today.plusDays(1), APPLIED_ID)).joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events)
            val writer = writer()
            intervals.onWorkoutPost = { clockDay = today.plusDays(1) }

            val result =
                writer.confirmed(revisionFromToday())

            val failure = assertIs<CreateResult.Failure>(result)
            assertEquals("PUT /athlete/$COACHED/training-plan", failure.failedCall)
            assertTrue(failure.newDay, failure.message)
            assertTrue(failure.message.startsWith(RevisionService.NEW_DAY), failure.message)
            assertTrue(failure.message.startsWith("${RevisionService.NEW_DAY}. Created folder $FOLDER_ID and workouts $WORKOUT_ID_BASE, "))
            assertTrue(failure.message.endsWith(PlanWriter.UNAPPLIED_NOTICE), failure.message)
            assertTrue(applies().isEmpty(), "${server.writes()}")
            assertTrue(server.requests.none { it.method == "DELETE" }, "${server.writes()}")
            assertEquals(APPLIED_ID, intervals.appliedPlanId)
            assertTrue(server.writes().any { it.path == "/athlete/$OWNER/folders" })
        }

    @Test
    fun `RR-1 a run recorded today during the POSTs refuses applying a revision holding today`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            val writer = writer()
            intervals.onWorkoutPost = {
                intervals.activities =
                    """[{"id":"r1","start_date_local":"${today}T07:00:00","type":"Run","distance":5000,"moving_time":1500}]"""
            }

            val result =
                writer.confirmed(revisionFromToday())

            val failure = assertIs<CreateResult.Failure>(result)
            assertTrue(failure.newDay, failure.message)
            assertTrue(failure.message.startsWith("${RevisionService.NEW_DAY}. Created folder $FOLDER_ID"), failure.message)
            assertTrue(applies().isEmpty(), "${server.writes()}")
            assertEquals(APPLIED_ID, intervals.appliedPlanId)
            // Today's runs were read again after the last workout POST.
            val lastPost = server.requests.indexOfLast { it.method == "POST" }
            assertTrue(server.requests.drop(lastPost).any { it.path == "/athlete/$COACHED/activities" })
        }

    @Test
    fun `RR-1 today's runs failing to load before the apply fail closed - nothing applied, the folder reported unapplied`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            val writer = writer()
            intervals.onWorkoutPost = { intervals.failActivities = true }

            val result =
                writer.confirmed(revisionFromToday())

            val failure = assertIs<CreateResult.Failure>(result)
            assertTrue(failure.message.startsWith("today's run couldn't be checked ("), failure.message)
            assertFalse(failure.newDay, "a failed read is no new day")
            assertTrue(failure.message.endsWith(PlanWriter.UNAPPLIED_NOTICE), failure.message)
            assertTrue(applies().isEmpty(), "${server.writes()}")
            assertEquals(APPLIED_ID, intervals.appliedPlanId)
        }

    @Test
    fun `RR-1 a time zone lost during the POSTs refuses the apply, and a revision for an athlete without one writes nothing`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            val writer = writer()
            intervals.onWorkoutPost = { intervals.timezone = null }

            val lost = assertIs<CreateResult.Failure>(writer.confirmed(revisionFromToday()))

            assertTrue(lost.message.startsWith(PlanWriter.REVISION_TIMEZONE_UNKNOWN), lost.message)
            assertTrue(applies().isEmpty(), "${server.writes()}")
            assertEquals(APPLIED_ID, intervals.appliedPlanId)

            val writes = server.writes().size
            val none = writer.confirmed(revisionFromToday().copy(name = "Another"))

            assertEquals(CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, PlanWriter.REVISION_TIMEZONE_UNKNOWN), none)
            assertEquals(writes, server.writes().size)
        }

    @Test
    fun `RR-2 two overlapping prompts on separate screens each delete only the workouts their own prompt counted`() =
        runTest {
            val first = listOf(event(1, today.plusDays(1), APPLIED_ID), event(2, today.plusDays(2), APPLIED_ID))
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = first.joinToString(",", "[", "]"))
            val writer = writer()
            val prompts = mutableListOf<ReplaceInfo>()
            val results = mutableListOf<CreateResult>()
            val replaced = mutableListOf<ReplaceInfo?>()
            val create: suspend (GeneratedPlan, String, ReplaceToken?) -> CreateResult = { p, athleteId, token ->
                writer.create(p, CreateMode.CREATE_AND_APPLY, athleteId, token)
            }
            // The plan builder and the Realign card, say: each keeps its own pending confirmation.
            val screens =
                List(2) {
                    ReplaceWrite(
                        this,
                        session,
                        create,
                        { info -> info?.let { prompts += it } },
                        { _, result, confirmed ->
                            results += result
                            replaced += confirmed
                        },
                        { _, failure -> throw failure },
                    )
                }
            screens[0].launch(COACHED, planStartingToday).join()
            // A workout of the applied plan appears, and the second screen's prompt, raised since, counts it too.
            intervals.events = (first + event(3, today.plusDays(3), APPLIED_ID)).joinToString(",", "[", "]")
            screens[1].launch(COACHED, planStartingToday).join()
            assertEquals(listOf(2, 3), prompts.map { it.futureWorkoutEventCount })

            screens[0].confirm().join()

            assertIs<CreateResult.Success>(results.single())
            // The result names the prompt the user confirmed on that screen, not the other screen's.
            assertEquals(listOf<ReplaceInfo?>(prompts[0]), replaced)
            assertEquals(listOf(1L, 2L), intervals.deleted)
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
        }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["Mars/Olympus_Mons", ""])
    fun `SEC-1 without the athlete's own time zone a replace counts, deletes and sends no DELETE, and says why`(zone: String?) =
        runTest {
            val events = listOf(1L, 2L).map { event(it, today.plusDays(it), APPLIED_ID) }.joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events, timezone = zone)
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 0, null), prompt.info)
            val result = assertIs<CreateResult.Success>(writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(PlanWriter.TIMEZONE_UNKNOWN, result.deleteFailure)
            assertEquals(FOLDER_ID, intervals.appliedPlanId)
            assertTrue(server.requests.none { it.method == "DELETE" }, "${server.writes()}")
        }

    @Test
    fun `SEC-1 a time zone lost between the prompt and the write deletes nothing the prompt counted`() =
        runTest {
            val events = listOf(1L, 2L).map { event(it, today.plusDays(it), APPLIED_ID) }.joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events)
            val writer = writer()
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(2, prompt.info.futureWorkoutEventCount)

            intervals.timezone = "Not/AZone"
            val result =
                assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(PlanWriter.TIMEZONE_UNKNOWN, result.deleteFailure)
            assertTrue(server.requests.none { it.method == "DELETE" }, "${server.writes()}")
        }

    /** The replaced plan's record, mapping each of [moved]'s event ids to a workout on that athlete's calendar. */
    private fun storeMoved(moved: Map<Long, String>) =
        store.update { p ->
            val record =
                PlanRecord(
                    APPLIED_ID,
                    OWNER,
                    COACHED,
                    MethodId.DANIELS.name,
                    movedEvents = moved.mapValues { (id, athlete) -> MovedEventRecord(MOVED_WORKOUT_BASE + id, athlete) },
                )
            p.copy(plans = p.plans + ("$APPLIED_ID" to record))
        }

    @Test
    fun `move AC 129, 130, 131 and 155 a replace counts and deletes the mapped and linked workouts once each, re-checked`() =
        runTest {
            val events =
                listOf(
                    event(1, today.plusDays(1), APPLIED_ID),
                    // Mapped since a move dropped its link.
                    event(2, today.plusDays(2), null),
                    // Linked and mapped.
                    event(3, today.plusDays(3), APPLIED_ID),
                    // Mapped, but a note, or before today, or mapped on another athlete's calendar, or not mapped.
                    event(4, today.plusDays(4), null, category = "NOTE"),
                    event(5, today.minusDays(1), null),
                    event(6, today.plusDays(6), null),
                    event(7, today.plusDays(7), null),
                    event(8, today.plusDays(8), null),
                )
            storeMoved(mapOf(2L to COACHED, 3L to COACHED, 4L to COACHED, 5L to COACHED, 6L to OWNER, 8L to COACHED))
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 4, today.toKotlinLocalDate()), prompt.info)
            assertEquals(setOf(1L, 2L, 3L, 8L), prompt.token.eventIds)
            // A counted mapped event that reads back as a note by the delete is kept (AC 130).
            intervals.events =
                events
                    .map {
                        if ("\"id\":8," in
                            it
                        ) {
                            event(8, today.plusDays(8), null, category = "NOTE")
                        } else {
                            it
                        }
                    }.joinToString(",", "[", "]")

            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(1L, 2L, 3L), intervals.deleted)
            assertEquals(
                listOf(1, 2, 3).map { "/athlete/$COACHED/events/$it" },
                server.writes().filter { it.method == "DELETE" }.map { it.path },
            )
        }

    @Test
    fun `move C SEC-1 a mapped event linked to another plan, with or without its workout, is neither counted nor deleted`() =
        runTest {
            val events =
                listOf(
                    event(1, today.plusDays(1), APPLIED_ID),
                    // Mapped in the replaced plan's record, yet linked to another plan's folder, or to its workout too.
                    event(2, today.plusDays(2), OTHER_FOLDER_ID),
                    event(3, today.plusDays(3), OTHER_FOLDER_ID, workoutId = 7003),
                    // Mapped, linked to no folder: the dropped link a move leaves.
                    event(4, today.plusDays(4), null),
                )
            storeMoved(mapOf(2L to COACHED, 3L to COACHED, 4L to COACHED))
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 2, today.toKotlinLocalDate()), prompt.info)
            assertEquals(setOf(1L, 4L), prompt.token.eventIds)
            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(1L, 4L), intervals.deleted)
        }

    @Test
    fun `move C SEC-1 a record kept for another account's folder of the same id maps nothing on a replace`() =
        runTest {
            val events = listOf(event(1, today.plusDays(1), APPLIED_ID), event(2, today.plusDays(2), null))
            storeMoved(mapOf(2L to COACHED))
            store.update { p ->
                p.copy(plans = p.plans + ("$APPLIED_ID" to p.plans.getValue("$APPLIED_ID").copy(ownerId = "i900009")))
            }
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(setOf(1L), prompt.token.eventIds)
            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(1L), intervals.deleted)
        }

    @Test
    fun `move C RR-1 a record keyed by the replaced plan but naming another folder maps nothing on a replace`() =
        runTest {
            val events =
                listOf(
                    event(1, today.plusDays(1), APPLIED_ID),
                    // Linked to the other folder with no workout, as that folder's own record could map it.
                    event(2, today.plusDays(2), OTHER_FOLDER_ID),
                    event(3, today.plusDays(3), null),
                )
            storeMoved(mapOf(2L to COACHED, 3L to COACHED))
            store.update { p ->
                p.copy(plans = p.plans + ("$APPLIED_ID" to p.plans.getValue("$APPLIED_ID").copy(folderId = OTHER_FOLDER_ID)))
            }
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"))
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 1, today.toKotlinLocalDate()), prompt.info)
            assertEquals(setOf(1L), prompt.token.eventIds)
            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(1L), intervals.deleted)
            assertEquals(listOf("/athlete/$COACHED/events/1"), server.writes().filter { it.method == "DELETE" }.map { it.path })
        }

    @Test
    fun `move AC 130 a mapped workout planned today is neither counted nor deleted once the athlete has run today`() =
        runTest {
            val events = listOf(event(1, today, null), event(2, today.plusDays(1), null))
            storeMoved(mapOf(1L to COACHED, 2L to COACHED))
            val ran = """[{"id":"r1","start_date_local":"${today}T07:00:00","type":"Run","distance":5000,"moving_time":1500}]"""
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"), activities = ran)
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 1, today.plusDays(1).toKotlinLocalDate()), prompt.info)
            assertIs<CreateResult.Success>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(listOf(2L), intervals.deleted)
        }

    @Test
    fun `move AC 154 without the athlete's time zone mapped workouts count for nothing and none is deleted`() =
        runTest {
            val events = listOf(event(1, today.plusDays(1), null), event(2, today.plusDays(2), APPLIED_ID))
            storeMoved(mapOf(1L to COACHED))
            Intervals(appliedPlanId = APPLIED_ID, events = events.joinToString(",", "[", "]"), timezone = null)
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(ReplaceInfo("plan $APPLIED_ID", 0, null), prompt.info)
            assertEquals(emptySet(), prompt.token.eventIds)
            val result = assertIs<CreateResult.Success>(writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertEquals(PlanWriter.TIMEZONE_UNKNOWN, result.deleteFailure)
            assertTrue(server.requests.none { it.method == "DELETE" }, "${server.writes()}")
        }

    @Test
    fun `REQUEST 13 a declined prompt and a confirmed replace whose apply fails delete nothing`() =
        runTest {
            val events = listOf(1L, 2L).map { event(it, today.plusDays(it), APPLIED_ID) }.joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events, failApply = true)
            val writer = writer()

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertTrue(server.writes().isEmpty(), "declined: nothing is sent after the prompt")
            assertIs<CreateResult.Failure>(writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token))

            assertTrue(server.requests.none { it.method == "DELETE" }, "${server.writes()}")
            assertEquals(emptyList(), intervals.deleted)
            assertEquals(APPLIED_ID, intervals.appliedPlanId)
        }

    @Test
    fun `AC 89 a confirmation covers only the plan it named and a plan applied since is prompted for again`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            val writer = writer()
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(plan, CreateMode.CREATE_AND_APPLY))
            assertEquals(APPLIED_ID, prompt.token.planId)
            intervals.appliedPlanId = OTHER_FOLDER_ID

            val again = writer.create(plan, CreateMode.CREATE_AND_APPLY, token = prompt.token)

            assertEquals(OTHER_FOLDER_ID, assertIs<CreateResult.NeedsReplaceConfirmation>(again).token.planId)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `SPEC AC 69 the replace prompt read without writing is the one the write raises, and none with no plan applied`() =
        runTest {
            val events = listOf(1L, 2L).map { event(it, today.plusDays(it), APPLIED_ID) }.joinToString(",", "[", "]")
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = events)
            val writer = writer()

            val read = assertNotNull(writer.replacePrompt(COACHED, planStartingToday.spec.startDate))
            val raised = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))

            assertEquals(ReplaceInfo("plan $APPLIED_ID", 2, today.toKotlinLocalDate()), read.info)
            assertEquals(raised.info, read.info)
            assertEquals(raised.token.eventIds, read.token.eventIds)
            assertTrue(server.writes().isEmpty())
            intervals.appliedPlanId = null
            assertEquals(null, writer.replacePrompt(COACHED))
        }

    @Test
    fun `SPEC AC 69 a revision's token read before the calendar changed writes nothing and raises the prompt with the new read`() =
        runTest {
            val first = listOf(event(1, today.plusDays(1), APPLIED_ID), event(2, today.plusDays(2), APPLIED_ID))
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = first.joinToString(",", "[", "]"))
            val writer = writer()
            val shown = assertNotNull(writer.replacePrompt(COACHED))
            intervals.events = (first + event(3, today.plusDays(3), APPLIED_ID)).joinToString(",", "[", "]")

            val changed = writer.write(revisionFromToday(), CreateMode.CREATE_AND_APPLY, token = shown.token)

            val fresh = assertIs<CreateResult.NeedsReplaceConfirmation>(changed)
            assertEquals(3, fresh.info.futureWorkoutEventCount)
            assertEquals(setOf(1L, 2L, 3L), fresh.token.eventIds)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            assertIs<CreateResult.Success>(writer.write(revisionFromToday(), CreateMode.CREATE_AND_APPLY, token = fresh.token))
            assertEquals(listOf(1L, 2L, 3L), intervals.deleted)
        }

    @Test
    fun `AC 92 a successful create and apply carries a ten-check report read with GETs after the last write`() =
        runTest {
            Intervals()

            val result = assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_AND_APPLY))

            val names =
                listOf(
                    CheckNames.WORKOUT_COUNT,
                    CheckNames.START_ALIGNMENT,
                    CheckNames.ID_ORDER,
                    CheckNames.TITLE,
                    CheckNames.DURATION,
                    CheckNames.PACE_TARGET,
                    CheckNames.LONG_RUN,
                    CheckNames.RUN_SPIKES,
                    CheckNames.RACE_DATE,
                    CheckNames.CALENDAR,
                )
            assertEquals(names, result.report.checks.map { it.name })
            assertWrittenChecksPass(result)
            val requests = server.requests
            val lastWrite = requests.indexOfLast { it.method != "GET" }
            val afterWrites = requests.drop(lastWrite + 1)
            assertTrue(afterWrites.all { it.method == "GET" })
            val read = afterWrites.map { it.path }.toSet()
            val expected =
                setOf(
                    "/athlete/$OWNER/folders",
                    "/athlete/$OWNER/workouts",
                    "/athlete/$COACHED/training-plan",
                    "/athlete/$COACHED/events",
                )
            assertEquals(expected, read)
        }

    @Test
    fun `AC 93 a workout POST failing every retry stops with the call, the created ids and the partial-folder notice`() =
        runTest {
            val days = plan.workouts.map { it.day }.sorted()
            val intervals = Intervals(failingWorkoutDay = days[2])

            val result = writer().create(plan, CreateMode.CREATE_AND_APPLY)

            val failure = assertIs<CreateResult.Failure>(result)
            assertEquals("POST /athlete/$OWNER/workouts (day ${days[2]})", failure.failedCall)
            assertTrue(failure.message.startsWith("POST /athlete/$OWNER/workouts (day ${days[2]}) failed"), failure.message)
            val workouts = "$WORKOUT_ID_BASE, ${WORKOUT_ID_BASE + 1}"
            val created = "Created folder $FOLDER_ID and workouts $workouts. ${PlanWriter.PARTIAL_FOLDER_NOTICE}"
            assertTrue(failure.message.endsWith(created), failure.message)
            val firstFailure = server.writes().indexOfFirst { it.body.contains("\"day\":${days[2]},") }
            val later = server.writes().drop(firstFailure)
            assertEquals(IntervalsClient.MAX_ATTEMPTS, later.size)
            assertTrue(later.all { it.method == "POST" && it.body.contains("\"day\":${days[2]},") })
            assertEquals(null, intervals.appliedPlanId)
            assertTrue(server.requests.none { it.method == "DELETE" })
        }

    @Test
    fun `AC 93 a failed folder POST reports that nothing was created`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", HttpStatusCode.InternalServerError, "{}")

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_AND_APPLY))

            assertEquals("POST /athlete/$OWNER/folders", failure.failedCall)
            assertTrue(failure.message.startsWith("POST /athlete/$OWNER/folders failed"), failure.message)
            assertTrue(failure.message.endsWith("Nothing was created."), failure.message)
            assertTrue(PlanWriter.PARTIAL_FOLDER_NOTICE !in failure.message, failure.message)
            assertTrue(server.writes().all { it.method == "POST" && it.path == "/athlete/$OWNER/folders" })
            assertTrue(store.load().plans.isEmpty())
        }

    @Test
    fun `AC 93 a folder POST whose success body is unreadable does not claim nothing was created`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", body = "not json")

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_ONLY))

            assertEquals("POST /athlete/$OWNER/folders", failure.failedCall)
            assertTrue("Nothing was created." !in failure.message, failure.message)
            assertTrue(failure.message.endsWith("may have taken effect anyway; check intervals.icu."), failure.message)
            assertEquals(1, server.writes().size)
        }

    @Test
    fun `AC 86 two athletes creating the same plan name at once create one folder`() =
        runTest {
            // On the test scheduler the bounded wait below expires only once every other coroutine is idle: the other
            // athlete has then either listed the folders (no name lock) or is suspended on the lock.
            val scheduled = StandardTestDispatcher(testScheduler)
            server = FakeIntervalsServer(scheduled)
            val secondCheck = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                // Waits (bounded) for the other athlete's name check, which only a missing name lock lets through.
                withTimeoutOrNull(NAME_CHECK_WAIT_MS) { secondCheck.await() }
                respondJson("[]")
            }
            val intervals = Intervals()
            intervals.onFolderList = { secondCheck.complete(Unit) }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            val writer = writer(DesktopPreferencesAccess(store, scheduled))

            val results =
                listOf(COACHED, OWNER)
                    .map { athlete -> async { writer.create(plan, CreateMode.CREATE_ONLY, athlete) } }
                    .awaitAll()

            assertEquals(1, server.writes().count { it.path == "/athlete/$OWNER/folders" })
            assertEquals(1, results.count { it is CreateResult.Success }, "$results")
            assertTrue(results.any { it == CreateResult.FolderExists(plan.spec.name) }, "$results")
        }

    @Test
    fun `AC 89 a plan applied by another client during the POSTs stops before the apply PUT`() =
        runTest {
            val intervals = Intervals(appliedPlanId = null)
            intervals.onWorkoutPost = { intervals.appliedPlanId = OTHER_FOLDER_ID }

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_AND_APPLY))

            assertEquals("PUT /athlete/$COACHED/training-plan", failure.failedCall)
            assertTrue(failure.message.startsWith("PUT /athlete/$COACHED/training-plan was not sent"), failure.message)
            assertTrue(failure.message.endsWith(PlanWriter.PARTIAL_FOLDER_NOTICE), failure.message)
            assertTrue(server.writes().none { it.method == "PUT" })
            assertEquals(OTHER_FOLDER_ID, intervals.appliedPlanId)
        }

    @Test
    fun `AC 93 a workout POST whose success body is unreadable is reported as uncertain before the partial-folder notice`() =
        runTest {
            Intervals()
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = "not json")
            val days = plan.workouts.map { it.day }.sorted()

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_ONLY))

            val call = "POST /athlete/$OWNER/workouts (day ${days[1]})"
            val uncertain = "$call may have taken effect anyway; check intervals.icu. "
            val ending = "Created folder $FOLDER_ID and workouts $WORKOUT_ID_BASE. $uncertain"
            assertTrue(failure.message.endsWith(ending + PlanWriter.PARTIAL_FOLDER_NOTICE), failure.message)
        }

    @Test
    fun `AC 93 a folder POST whose duplicate check fails does not claim nothing was created`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", HttpStatusCode.ServiceUnavailable, "{}")

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_ONLY))

            assertTrue("Nothing was created." !in failure.message, failure.message)
            assertTrue(failure.message.endsWith("may have taken effect anyway; check intervals.icu."), failure.message)
        }

    @Test
    fun `AC 93 a failure on the first workout names the folder only and keeps the partial-folder notice`() =
        runTest {
            val firstDay = plan.workouts.minOf { it.day }
            Intervals(failingWorkoutDay = firstDay)

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_ONLY))

            assertEquals("POST /athlete/$OWNER/workouts (day $firstDay)", failure.failedCall)
            assertTrue(failure.message.endsWith("Created folder $FOLDER_ID. ${PlanWriter.PARTIAL_FOLDER_NOTICE}"), failure.message)
            assertTrue(server.writes().drop(1).all { it.body.contains("\"day\":$firstDay,") })
            assertTrue(store.load().plans.isEmpty())
        }

    @Test
    fun `AC 93 a failed apply PUT lists the folder and every workout and sends nothing after it`() =
        runTest {
            Intervals(failApply = true)

            val failure = assertIs<CreateResult.Failure>(writer().create(plan, CreateMode.CREATE_AND_APPLY))

            val ids = List(plan.workouts.size) { WORKOUT_ID_BASE + it }
            assertEquals("PUT /athlete/$COACHED/training-plan", failure.failedCall)
            val created = "Created folder $FOLDER_ID and workouts ${ids.joinToString(", ")}. ${PlanWriter.PARTIAL_FOLDER_NOTICE}"
            assertTrue(failure.message.endsWith(created), failure.message)
            val writes = server.writes()
            val firstPut = writes.indexOfFirst { it.method == "PUT" }
            assertEquals(1 + plan.workouts.size, firstPut)
            assertEquals(IntervalsClient.MAX_ATTEMPTS, writes.drop(firstPut).size)
            assertTrue(writes.drop(firstPut).all { it.method == "PUT" })
            assertTrue(server.requests.none { it.method == "DELETE" })
            assertTrue(store.load().plans.isEmpty())
        }

    @Test
    fun `AC 94 AC 147 AC 185 a successful create persists the record, its ceiling, basis and intent before the first verification GET`() =
        runTest {
            val intervals = Intervals()

            assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_ONLY))

            val spec = plan.spec
            val step = ProgressionRule.perSessionStep(spec.method.volumeUnit, plan.bands.e.fastSecPerMi)
            val expected =
                PlanRecord(
                    folderId = FOLDER_ID,
                    ownerId = OWNER,
                    athleteId = COACHED,
                    method = "DANIELS",
                    raceDate = spec.raceDate.toString(),
                    raceDistanceMeters = assertIs<PlanGoal.Race>(spec.goal).distanceM,
                    requestedStartDate = spec.startDate.toJavaLocalDate().toString(),
                    runsPerWeek = spec.runsPerWeek,
                    peakCeiling = spec.volumeCeiling,
                    basis =
                        ProgressionBasisRecord(
                            currentVolume = spec.currentVolume,
                            establishedVolume = spec.basis.establishedVolume,
                            recentInjury = spec.basis.recentInjury,
                            recentLongestRun = spec.basis.recentLongestRun,
                            currentVolumeEdited = spec.basis.currentVolumeEdited,
                        ),
                    planType = "RACE",
                    taperWeeks = checkNotNull(spec.taper).weeks,
                    runCaps = emptyMap(),
                    runDays = plan.workouts.filter { it.weekIndex == spec.weekIndex(1) }.map { it.date.dayOfWeek.name },
                    longRunDay = "SUNDAY",
                    levels =
                        WeekLevelsRecord(
                            beforeWeek1 = spec.currentVolume,
                            weeks =
                                ProgressionRule.levels(
                                    spec.currentVolume,
                                    spec.basis.establishedVolume,
                                    spec.runsPerWeek,
                                    step,
                                    spec.fullWeeks,
                                ),
                        ),
                    buildPeakWeek = spec.basis.peakWeek ?: 0.0,
                    builtOn = "${PlanFixtures.TODAY}",
                    walksCounted = false,
                    // A Daniels plan's longest run, which rule 2 judges its long runs by (DanielsBands).
                    danielsMaxRunMeters = plan.intent.danielsMaxRun,
                    fitnessAnchor =
                        spec.anchor?.let {
                            FitnessAnchorRecord(
                                it.source.name,
                                it.date.toString(),
                                it.distanceM,
                                it.timeSec,
                                spec.anchorVdot,
                                it.activityId,
                            )
                        },
                )
            assertEquals(expected, store.load().plans["$FOLDER_ID"])
            assertEquals(expected, assertNotNull(intervals.plansAtFirstVerification)["$FOLDER_ID"])
        }

    @Test
    fun `AC 3 a created plan's record is stored as generated, so its read-back is held to the app's rules`() =
        runTest {
            Intervals()

            val result = assertIs<CreateResult.Success>(writer().create(plan, CreateMode.CREATE_ONLY))

            assertEquals(PlanOrigin.GENERATED, assertNotNull(store.load().plans["$FOLDER_ID"]).origin)
            assertTrue(dir.resolve("preferences.json").readText().contains("\"origin\": \"GENERATED\""))
            // The fake stores no step text, so the rule checks differ; a generated plan reports them as FAIL, never INFO.
            assertTrue(result.report.checks.none { it.status == CheckStatus.INFO }, "${result.report}")
            assertTrue(result.report.checks.any { it.status == CheckStatus.FAIL }, "${result.report}")
        }

    @Test
    fun `AC 89 switching athletes during the folder check still asks to replace the captured athlete's plan`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val writer = writer()
            intervals.onFolderList = { session.select(OWNER) }

            val result = writer.create(plan, CreateMode.CREATE_AND_APPLY)

            assertEquals(APPLIED_ID, assertIs<CreateResult.NeedsReplaceConfirmation>(result).token.planId)
            assertTrue(server.writes().isEmpty())
            assertTrue(ownerCalendarReads().isEmpty())
        }

    @Test
    fun `AC 92 switching athletes during the writes still verifies against the captured athlete`() =
        runTest {
            val intervals = Intervals()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val writer = writer()
            intervals.onFolderList = { if (server.writes().isNotEmpty()) session.select(OWNER) }

            val result = assertIs<CreateResult.Success>(writer.create(plan, CreateMode.CREATE_AND_APPLY))

            assertEquals(OWNER, session.selectedAthleteId.value)
            val alignment = result.report.checks.single { it.name == CheckNames.START_ALIGNMENT }
            assertEquals(CheckStatus.PASS, alignment.status, "$alignment")
            assertTrue(ownerCalendarReads().isEmpty())
        }

    @Test
    fun `revision finishes deleting replaced events for the captured athlete after selection changes`() =
        runTest {
            val intervals = Intervals(appliedPlanId = APPLIED_ID, events = "[${event(1, today.plusDays(2), APPLIED_ID)}]")
            val writer = writer()
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(writer.create(planStartingToday, CreateMode.CREATE_AND_APPLY))
            val epoch = session.selectionEpoch
            intervals.onPlanApply = { session.select(OWNER) }

            val result =
                assertIs<CreateResult.Success>(
                    writer.write(
                        FolderToWrite.of(planStartingToday) { DtoMapping.planRecord(planStartingToday, it, OWNER, COACHED) },
                        CreateMode.CREATE_AND_APPLY,
                        athleteId = COACHED,
                        token = prompt.token,
                        selectionEpoch = epoch,
                    ),
                )

            assertNull(result.deleteFailure)
            assertEquals(listOf(1L), intervals.deleted)
            assertEquals(
                listOf("/athlete/$COACHED/events/1"),
                server.writes().filter { it.method == "DELETE" }.map { it.path },
            )
        }

    /** Reads of the owner's own applied plan or calendar, which a write for [COACHED] must never make. */
    private fun ownerCalendarReads() =
        server.requests.filter {
            it.path == "/athlete/$OWNER/training-plan" || it.path == "/athlete/$OWNER/events"
        }

    /**
     * The checks the [Intervals] fake can satisfy pass, so the verifier got the plan's own workout count; a start date
     * that never reaches the verifier passes start alignment too, which AcceptServiceTest's AC 137 case catches.
     */
    private fun assertWrittenChecksPass(result: CreateResult.Success) {
        val byName = result.report.checks.associateBy { it.name }
        listOf(CheckNames.WORKOUT_COUNT, CheckNames.START_ALIGNMENT, CheckNames.ID_ORDER).forEach {
            assertEquals(CheckStatus.PASS, byName.getValue(it).status, "${byName[it]}")
        }
    }

    private fun event(
        id: Long,
        date: LocalDate,
        folderId: Long?,
        category: String = "WORKOUT",
        workoutId: Long? = null,
    ) = """{"id":$id,"category":"$category","start_date_local":"${date}T00:00:00","name":"Run $id","plan_folder_id":$folderId""" +
        (workoutId?.let { ""","plan_workout_id":$it}""" } ?: "}")

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val FOLDER_ID = 100L
        const val WORKOUT_ID_BASE = 1000L
        const val APPLIED_ID = 55L
        const val OTHER_FOLDER_ID = 77L
        const val MOVED_WORKOUT_BASE = 3000L
        const val SHUFFLE_SEED = 7
        const val NAME_CHECK_WAIT_MS = 500L
        const val DATE_LENGTH = 10
        const val TEN_CHECKS = 10
    }
}
