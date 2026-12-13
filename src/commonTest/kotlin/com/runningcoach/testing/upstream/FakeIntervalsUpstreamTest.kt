package com.runningcoach.testing.upstream

import com.runningcoach.data.ApplyPlanDto
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.OAuthTokenResponse
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.STRANGER
import com.runningcoach.testing.upstream.SyntheticIntervals.oauthCredential
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeIntervalsUpstreamTest {
    private val range = mapOf("oldest" to "2026-11-30", "newest" to "2026-12-31")

    @Test
    fun folderUpdatePreservesOtherFieldsAndOnlyTargetsTheOwner() =
        runTest {
            val upstream = upstream()
            val original =
                upstream.state.folders
                    .getValue(COACH)
                    .getValue(PLAN_FOLDER)
            val description = "My notes\n<!-- runningcoach:v1\n{\"example\":\"é\"}\n/runningcoach -->\nMore notes"
            val body = """{"description":${IntervalsJson.encodeToString(description)}}"""
            val path = "/athlete/$COACH/folders/$PLAN_FOLDER"
            val response = upstream.handle(upstreamRequest("PUT", path, body = body))
            assertEquals(200, response.status)
            assertEquals(
                original.copy(description = description),
                upstream.state.folders
                    .getValue(COACH)
                    .getValue(PLAN_FOLDER),
            )
            assertEquals(original.copy(description = description), IntervalsJson.decodeFromString(FolderDto.serializer(), response.body))
            assertEquals(404, upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/folders/$PLAN_FOLDER", body = body)).status)
        }

    @Test
    fun fullFolderDocumentRoundTripsAdditionalFields() =
        runTest {
            val upstream = upstream()
            val extras =
                IntervalsJson
                    .parseToJsonElement(
                        """{"visibility":"PRIVATE","children":[{"id":321}],"starting_ctl":42.0}""",
                    ).jsonObject
            upstream.edit { it.withFolderExtraFields(COACH, PLAN_FOLDER, extras) }
            val list = upstream.handle(upstreamRequest("GET", "/athlete/$COACH/folders"))
            val folder = IntervalsJson.parseToJsonElement(list.body) as JsonArray
            val original = folder.map { it.jsonObject }.single { it.getValue("id").toString() == "$PLAN_FOLDER" }
            val description = JsonPrimitive("New notes")
            val document = JsonObject(original + ("description" to description))
            val updated =
                upstream.handle(
                    upstreamRequest("PUT", "/athlete/$COACH/folders/$PLAN_FOLDER", body = document.toString()),
                )
            assertEquals(200, updated.status)
            assertEquals(document, IntervalsJson.parseToJsonElement(updated.body))
            val after = upstream.handle(upstreamRequest("GET", "/athlete/$COACH/folders"))
            val read = (IntervalsJson.parseToJsonElement(after.body) as JsonArray).map { it.jsonObject }
            assertEquals(document, read.single { it.getValue("id").toString() == "$PLAN_FOLDER" })
            assertTrue(upstream.unknownWriteFields().isEmpty())
        }

    @Test
    fun folderCreationPreservesDescriptionExactly() =
        runTest {
            val upstream = upstream()
            val description = "My notes\n<!-- runningcoach:v1\n{\"example\":\"é\"}\n/runningcoach -->\nMore notes"
            val create =
                FolderCreateDto(
                    name = "Description test",
                    startDateLocal = "2027-01-04",
                    description = description,
                    startingCtl = 52,
                    startingAtl = 47,
                )
            val response =
                upstream.handle(
                    upstreamRequest(
                        "POST",
                        "/athlete/$COACH/folders",
                        body = IntervalsJson.encodeToString(FolderCreateDto.serializer(), create),
                    ),
                )
            assertEquals(200, response.status)
            val created = IntervalsJson.decodeFromString(FolderDto.serializer(), response.body)
            assertEquals(52, created.startingCtl)
            assertEquals(47, created.startingAtl)
            val listed = upstream.handle(upstreamRequest("GET", "/athlete/$COACH/folders"))
            val folders = IntervalsJson.decodeFromString(ListSerializer(FolderDto.serializer()), listed.body)
            assertEquals(description, folders.single { it.id == created.id }.description)
        }

    @Test
    fun accessFollowsCredentialsCoachingAndCoachAppPermission() =
        runTest {
            val upstream = SyntheticIntervals.upstream()
            val anonymous = UpstreamRequest("GET", "$API_PREFIX/athlete/$COACH")
            assertEquals(401, upstream.handle(anonymous).status)
            assertEquals(401, upstream.handle(upstreamRequest("GET", "/athlete/$COACH", FakeCredential("wrong", COACH))).status)
            assertEquals(200, upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")).status)
            assertEquals(403, upstream.handle(upstreamRequest("GET", "/athlete/$STRANGER")).status)
            assertEquals(200, upstream.handle(upstreamRequest("GET", "/athlete/$BLOCKING_RUNNER")).status)
            assertEquals(403, upstream.handle(upstreamRequest("GET", "/athlete/$BLOCKING_RUNNER", oauthCredential)).status)
            assertEquals(6, upstream.requests.size)
            assertTrue(upstream.writes().isEmpty())
        }

    @Test
    fun profileEchoesASyntheticKeyThatDecodesAway() =
        runTest {
            val body = upstream().handle(upstreamRequest("GET", "/athlete/$RUNNER")).body
            assertTrue(FakeIntervalsUpstream.SYNTHETIC_ECHOED_KEY in body)
            val athlete = IntervalsJson.decodeFromString(AthleteDto.serializer(), body)
            assertEquals("Synthetic Runner", athlete.name)
            assertEquals(4.0, athlete.sportSettings.single().thresholdPace)
        }

    @Test
    fun eventPutChangesOnlySentFieldsAndNullClears() =
        runTest {
            val upstream = upstream()
            upstream.edit { it.editEvent(RUNNER, HOLIDAY_EVENT) { event -> event.copy(maxTrainingTime = 1800) } }
            val response =
                upstream.handle(
                    upstreamRequest(
                        "PUT",
                        "/athlete/$RUNNER/events/$HOLIDAY_EVENT",
                        body = """{"name":"Renamed","max_training_time":null,"training_availability":"LIMITED"}""",
                    ),
                )
            assertEquals(200, response.status)
            val stored = upstream.state.event(RUNNER, HOLIDAY_EVENT)
            assertNull(stored.maxTrainingTime)
            assertEquals("Renamed", stored.name)
            assertEquals("LIMITED", stored.trainingAvailability)
            assertEquals("2026-12-27T00:00:00", stored.endDateLocal)
            assertEquals(stored, IntervalsJson.decodeFromString(EventDto.serializer(), response.body))
            assertEquals(404, upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/1", body = "{}")).status)
        }

    @Test
    fun eventsOverlappingTheRangeIncludeMultiDaySpans() =
        runTest {
            val upstream = upstream()
            val body =
                upstream
                    .handle(
                        upstreamRequest(
                            "GET",
                            "/athlete/$RUNNER/events",
                            query =
                                mapOf(
                                    "oldest" to "2026-12-26",
                                    "newest" to "2026-12-26",
                                ),
                        ),
                    ).body
            assertEquals(listOf(HOLIDAY_EVENT), IntervalsJson.decodeFromString(ListSerializer(EventDto.serializer()), body).map { it.id })
            assertEquals(400, upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER/events")).status)
        }

    @Test
    fun applyingAPlanMaterializesLinkedWorkoutEvents() =
        runTest {
            val upstream = upstream()
            val apply = IntervalsJson.encodeToString(ApplyPlanDto.serializer(), ApplyPlanDto(OTHER_FOLDER, "2027-01-04"))
            val response = upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/training-plan", body = apply))
            val plan = IntervalsJson.decodeFromString(TrainingPlanDto.serializer(), response.body)
            assertEquals(OTHER_FOLDER, plan.trainingPlanId)
            assertEquals("America/Chicago", plan.timezone)
            val added = upstream.state.eventsOf(RUNNER).single { it.planFolderId == OTHER_FOLDER }
            assertEquals("2027-01-04T00:00:00", added.startDateLocal)
            assertEquals(5_101L, added.planWorkoutId)
        }

    @Test
    fun scriptsSkipThenApplyAndCompose() =
        runTest {
            val upstream = upstream()
            val rule = upstream.script("GET", "/athlete/$RUNNER", skip = 1, times = 2, behavior = Faults.rateLimited(7))
            val statuses = List(4) { upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")) }
            assertEquals(listOf(200, 429, 429, 200), statuses.map { it.status })
            assertEquals("7", statuses[1].headers["Retry-After"])
            assertEquals(4, rule.matched)
            assertEquals(2, rule.applied)
            assertEquals(listOf(1, 2), rule.appliedTo)
        }

    @Test
    fun answeredRequestsDoNotReachLaterScripts() =
        runTest {
            val upstream = upstream()
            upstream.script("GET", times = 2, behavior = Faults.rateLimited())
            val later = upstream.script("GET", behavior = Faults.serverError())
            val statuses = List(4) { upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")).status }
            assertEquals(listOf(429, 429, 503, 200), statuses)
            assertEquals(2, later.matched)
        }

    @Test
    fun landThenFailCommitsButReportsFailure() =
        runTest {
            val upstream = upstream()
            upstream.script("DELETE", behavior = Faults.landThenFail(502))
            assertEquals(502, upstream.handle(upstreamRequest("DELETE", "/athlete/$RUNNER/events/$HOLIDAY_EVENT")).status)
            assertNull(upstream.state.events[RUNNER]?.get(HOLIDAY_EVENT))
            assertEquals(404, upstream.handle(upstreamRequest("DELETE", "/athlete/$RUNNER/events/$HOLIDAY_EVENT")).status)
            assertEquals(listOf(502, 404), upstream.exchanges.map { it.status })
        }

    @Test
    fun transportFailuresAreRecordedAndChangeNothing() =
        runTest {
            val upstream = upstream()
            val before = upstream.state
            upstream.script("PUT", behavior = Faults.transportFailure())
            assertFailsWith<UpstreamTransportFailure> {
                upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"x"}"""))
            }
            assertEquals(before, upstream.state)
            assertEquals("synthetic connection reset", upstream.exchanges.single().failure)
        }

    @Test
    fun droppedWritesAndExternalEditsMakeReadBackDiffer() =
        runTest {
            val upstream = upstream()
            upstream.script("PUT", behavior = Faults.dropWrite())
            upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"Mine"}"""))
            assertEquals("Synthetic holiday", upstream.state.event(RUNNER, HOLIDAY_EVENT).name)

            upstream.script(
                "PUT",
                behavior = Faults.externalEditAfter { s -> s.editEvent(RUNNER, HOLIDAY_EVENT) { it.copy(name = "Theirs") } },
            )
            val response = upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"Mine"}"""))
            assertEquals("Mine", IntervalsJson.decodeFromString(EventDto.serializer(), response.body).name)
            assertEquals("Theirs", upstream.state.event(RUNNER, HOLIDAY_EVENT).name)
        }

    @Test
    fun hangingRequestsNeedACallerTimeoutAndAreRecordedAsCancelled() =
        runTest {
            val upstream = upstream()
            upstream.script(behavior = Faults.hang())
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(30_000) { upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")) }
            }
            assertEquals("cancelled", upstream.exchanges.single().failure)
        }

    @Test
    fun overlappingWritesConflictByAthleteOrCredentialOwner() =
        runTest {
            val upstream = upstream()
            val privateKey = FakeCredential("synthetic-private-runner-key", BLOCKING_RUNNER)
            upstream.edit { it.withCredential(privateKey) }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script("PUT", behavior = Faults.pause(entered, release))
            val first = async { upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = "{}")) }
            entered.await()
            // Another athlete and another owner: no shared guard resource.
            upstream.handle(upstreamRequest("PUT", "/athlete/$BLOCKING_RUNNER/sport-settings/503", privateKey, body = "{}"))
            assertTrue(upstream.overlappingWrites.isEmpty())
            // The coach's own library: a different athlete, but the same owner-library lock.
            upstream.handle(upstreamRequest("PUT", "/athlete/$COACH/workouts/5001", body = "{}"))
            // The same athlete through another owner's key.
            upstream.handle(upstreamRequest("DELETE", "/athlete/$RUNNER/events/${SyntheticIntervals.NOTE_EVENT}", runnerKey(upstream)))
            release.complete(Unit)
            first.await()
            assertEquals(listOf(0 to 2, 0 to 3), upstream.overlappingWrites)
        }

    @Test
    fun landedWritesAreTrackedSeparatelyFromWhatTheCallerSaw() =
        runTest {
            val upstream = upstream()
            upstream.script("DELETE", behavior = Faults.landThenDisconnect())
            upstream.script("PUT", behavior = Faults.serverError())
            assertFailsWith<UpstreamTransportFailure> {
                upstream.handle(
                    upstreamRequest("DELETE", "/athlete/$RUNNER/events/$HOLIDAY_EVENT"),
                )
            }
            upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/${SyntheticIntervals.NOTE_EVENT}", body = "{}"))
            upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/${SyntheticIntervals.NOTE_EVENT}", body = "{}"))
            assertEquals(listOf(0, 2), upstream.landedWrites().map { it.sequence })
            assertEquals(listOf(null, 503, 200), upstream.exchanges.map { it.status })
            assertEquals(listOf(200, null, 200), upstream.exchanges.map { it.servedStatus })
        }

    @Test
    fun dropWriteUndoesOnlyItsOwnRequest() =
        runTest {
            val upstream = upstream()
            upstream.script("PUT", behavior = Faults.dropWrite())
            upstream.script("PUT", behavior = Faults.externalEditAfter { it.withoutEvent(RUNNER, SyntheticIntervals.NOTE_EVENT) })
            val response = upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"Mine"}"""))
            assertEquals("Mine", IntervalsJson.decodeFromString(EventDto.serializer(), response.body).name)
            assertEquals("Synthetic holiday", upstream.state.event(RUNNER, HOLIDAY_EVENT).name)
            assertNull(upstream.state.events[RUNNER]?.get(SyntheticIntervals.NOTE_EVENT))
            assertTrue(upstream.landedWrites().isEmpty())
        }

    @Test
    fun unreadableBodiesLandOnlyWhenAsked() =
        runTest {
            val upstream = upstream()
            upstream.script("PUT", behavior = Faults.unreadableBody(land = true))
            upstream.script("PUT", skip = 1, behavior = Faults.unreadableBody(land = false))
            val landed = upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"Landed"}"""))
            val notLanded = upstream.handle(upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"Lost"}"""))
            assertEquals(listOf(200, 200), listOf(landed.status, notLanded.status))
            assertFailsWith<IllegalArgumentException> { IntervalsJson.parseToJsonElement(landed.body) }
            assertEquals("Landed", upstream.state.event(RUNNER, HOLIDAY_EVENT).name)
            assertEquals(listOf(0), upstream.landedWrites().map { it.sequence })
        }

    @Test
    fun rewriteJsonChangesTheResponseButNotStoredState() =
        runTest {
            val upstream = upstream()
            upstream.script("GET", behavior = Faults.rewriteJson { JsonObject(it.jsonObject + ("name" to JsonPrimitive("Rewritten"))) })
            val body = upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")).body
            assertEquals("Rewritten", IntervalsJson.decodeFromString(AthleteDto.serializer(), body).name)
            assertEquals(
                "Synthetic Runner",
                upstream.state.athletes
                    .getValue(RUNNER)
                    .name,
            )
        }

    @Test
    fun externalEditBeforeIsVisibleToTheHandledRequest() =
        runTest {
            val upstream = upstream()
            upstream.script("GET", behavior = Faults.externalEditBefore { it.withoutEvent(RUNNER, HOLIDAY_EVENT) })
            val body = upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER/events", query = range)).body
            assertFalse(IntervalsJson.decodeFromString(ListSerializer(EventDto.serializer()), body).any { it.id == HOLIDAY_EVENT })
        }

    @Test
    fun delayAdvancesVirtualTimeBeforeServing() =
        runTest {
            val upstream = upstream()
            upstream.script(behavior = Faults.delay(1_500))
            val started = testScheduler.currentTime
            assertEquals(200, upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER")).status)
            assertEquals(1_500, testScheduler.currentTime - started)
        }

    @Test
    fun unknownWriteFieldsAreRecorded() =
        runTest {
            val upstream = upstream()
            upstream.handle(
                upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"name":"x","startDateLocal":"2027-01-01"}"""),
            )
            upstream.handle(
                upstreamRequest("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", body = """{"start_date_local":"2027-01-01T00:00:00"}"""),
            )
            assertEquals(mapOf(0 to listOf("startDateLocal")), upstream.unknownWriteFields())
        }

    @Test
    fun responsesUseOnlyLiteralWireFieldNames() =
        runTest {
            val upstream = upstream()
            upstream.edit {
                it.withEvent(
                    RUNNER,
                    EventDto(
                        1,
                        "SICK",
                        "2027-01-01T00:00:00",
                        "n",
                        2,
                        3,
                        "2027-01-02T00:00:00",
                        "d",
                        "LIMITED",
                        60,
                        listOf("Run"),
                        "Run",
                        1.0,
                        2.0,
                        externalId = "synthetic-identity",
                    ),
                )
            }

            suspend fun keys(
                route: String,
                query: Map<String, String> = emptyMap(),
            ): Set<String> {
                val element = IntervalsJson.parseToJsonElement(upstream.handle(upstreamRequest("GET", route, query = query)).body)
                val objects = if (element is JsonArray) element.map { it.jsonObject } else listOf(element.jsonObject)
                return objects.flatMap { it.keys }.toSet()
            }
            assertEquals(
                WireFields.EVENT_RESPONSE,
                keys("/athlete/$RUNNER/events", mapOf("oldest" to "2027-01-01", "newest" to "2027-01-01")),
            )
            assertTrue(WireFields.WORKOUT_RESPONSE.containsAll(keys("/athlete/$COACH/workouts")))
            assertEquals(WireFields.FOLDER_RESPONSE, keys("/athlete/$COACH/folders"))
            assertEquals(WireFields.TRAINING_PLAN_RESPONSE, keys("/athlete/$RUNNER/training-plan"))
            assertEquals(
                WireFields.ACTIVITY_RESPONSE - "paired_event_id",
                keys(
                    "/athlete/$RUNNER/activities",
                    mapOf(
                        "oldest" to "2026-11-01",
                    ),
                ),
            )
            assertEquals(WireFields.SPORT_SETTINGS_RESPONSE, keys("/athlete/$RUNNER/sport-settings"))
            assertEquals(WireFields.ATHLETE_RESPONSE, keys("/athlete/$RUNNER"))
        }

    @Test
    fun workoutsFilterByFolderUnlessTheLeakQuirkIsOn() =
        runTest {
            suspend fun ids(upstream: FakeIntervalsUpstream): List<Long> {
                val request = upstreamRequest("GET", "/athlete/$COACH/workouts", query = mapOf("folderId" to "$OTHER_FOLDER"))
                return IntervalsJson.decodeFromString(ListSerializer(WorkoutDto.serializer()), upstream.handle(request).body).map { it.id }
            }
            assertEquals(listOf(5_101L), ids(upstream()))
            assertEquals(6, ids(SyntheticIntervals.upstream(UpstreamOptions(leakOtherFolderWorkouts = true))).size)
        }

    @Test
    fun oauthCodesExchangeOnceAndRejectWrongVerifiers() =
        runTest {
            val upstream = upstream()
            val credential = FakeCredential("synthetic-new-token", RUNNER)
            upstream.edit { it.withOAuthGrant(FakeOAuthGrant("client", "code-1", "verifier-1", credential)) }

            fun exchange(verifier: String) =
                UpstreamRequest("POST", OAUTH_TOKEN_PATH, body = "client_id=client&code=code-1&code_verifier=$verifier")
            val token = upstream.handle(exchange("verifier-1"))
            assertEquals(RUNNER, IntervalsJson.decodeFromString(OAuthTokenResponse.serializer(), token.body).athlete.id)
            assertEquals(400, upstream.handle(exchange("verifier-1")).status)
            val bearer = credential.copy(oauth = true)
            assertEquals(200, upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER", bearer)).status)
            assertEquals(200, upstream.handle(upstreamRequest("DELETE", "/disconnect-app", bearer)).status)
            assertEquals(401, upstream.handle(upstreamRequest("GET", "/athlete/$RUNNER", bearer)).status)
        }

    @Test
    fun wellnessKeepsRawRecords() =
        runTest {
            val body = upstream().handle(upstreamRequest("GET", "/athlete/$RUNNER/wellness", query = range)).body
            val records = IntervalsJson.parseToJsonElement(body) as JsonArray
            assertEquals(8, records.size)
            assertEquals(JsonPrimitive("synthetic"), (records.first() as JsonObject)["comments"])
            assertFalse(records.any { it.jsonObject["id"] == JsonPrimitive("2026-11-29") })
        }

    private fun upstream() = SyntheticIntervals.upstream()

    private fun runnerKey(upstream: FakeIntervalsUpstream): FakeCredential =
        FakeCredential("synthetic-runner-key", RUNNER).also { key -> upstream.edit { it.withCredential(key) } }
}
