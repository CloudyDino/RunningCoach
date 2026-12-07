package com.runningcoach.data

import com.runningcoach.testing.client
import com.runningcoach.testing.upstream.AppliedPlan
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeOAuthGrant
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.NOTE_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.apiKeyCredential
import com.runningcoach.testing.upstream.SyntheticIntervals.oauthCredential
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drives the production client through the stateful fake: routes, authentication, retries and state transitions. Field
 * names are checked against [WireFields]' literal lists, not the client's own DTOs.
 */
class FakeUpstreamClientTest {
    private val upstream = SyntheticIntervals.upstream()
    private val oldest = LocalDate.of(2026, 11, 1)
    private val newest = LocalDate.of(2026, 12, 31)

    @Test
    fun `every read route decodes and nothing is written`() =
        runBlocking {
            upstream.client(apiKeyCredential).use { client ->
                assertEquals("Synthetic Runner", client.getAthlete(RUNNER).name)
                // A small page limit makes the client walk its activity cursor backwards across pages.
                val activities = client.getActivities(RUNNER, oldest, newest, pageLimit = 5)
                assertEquals(20, activities.size)
                assertEquals(activities.map { it.id }.distinct(), activities.map { it.id })
                assertTrue(upstream.requests.count { it.route.endsWith("/activities") } > 4)
                assertEquals(
                    1,
                    client
                        .getActivityDetails(RUNNER, listOf("a15", "a1"))
                        .single { it.id == "a15" }
                        .icuIntervals
                        ?.size,
                )
                assertEquals(14, client.getWellness(RUNNER, oldest, newest).size)
                assertEquals(7, client.getEvents(RUNNER, oldest, newest).size)
                assertEquals(PLAN_FOLDER, client.getTrainingPlan(RUNNER).trainingPlanId)
                assertEquals(RUN_SETTINGS + 1, client.getSportSettings(RUNNER).single().id)
                assertEquals(2, client.getFolders(COACH).size)
                assertEquals(5, client.getWorkouts(COACH, PLAN_FOLDER).size)
            }
            assertTrue(upstream.writes().isEmpty())
        }

    @Test
    fun `every write route changes the fake as the client expects`() =
        runBlocking {
            upstream.client(apiKeyCredential).use { client ->
                val folder =
                    client.createFolder(
                        COACH,
                        FolderCreateDto(name = "Synthetic new plan", startDateLocal = "2027-01-04T00:00:00"),
                    )
                val workout =
                    client.createWorkout(
                        COACH,
                        WorkoutCreateDto(folderId = folder.id, day = 1, name = "Easy", description = "- 5km Z2 Pace"),
                    )
                assertEquals("Steady", client.updateWorkout(COACH, workout.id, WorkoutUpdateDto("Steady", null, day = 2)).name)
                assertEquals(
                    2,
                    upstream.state
                        .workoutsOf(COACH, folder.id)
                        .single()
                        .day,
                )
                assertEquals(
                    "- 5km Z2 Pace",
                    upstream.state
                        .workoutsOf(COACH, folder.id)
                        .single()
                        .description,
                )

                client.applyTrainingPlan(RUNNER, folder.id, LocalDate.of(2027, 1, 4))
                assertEquals(AppliedPlan(folder.id, "2027-01-04"), upstream.state.trainingPlans[RUNNER])
                val applied = upstream.state.eventsOf(RUNNER).single { it.planWorkoutId == workout.id }
                assertEquals("2027-01-06T00:00:00", applied.startDateLocal)

                val moved =
                    client.updateEvent(
                        RUNNER,
                        applied.id,
                        EventUpdateDto("2027-01-07T00:00:00", null, null, null, folder.id, workout.id),
                    )
                assertEquals("Steady", moved.name)
                assertEquals("2027-01-07T00:00:00", upstream.state.event(RUNNER, applied.id).startDateLocal)

                val span =
                    AvailabilityEventDto(
                        AvailabilityCategory.SICK,
                        "2027-01-10T00:00:00",
                        "2027-01-12T00:00:00",
                        "Sick",
                        "LIMITED",
                        JsonPrimitive(1800),
                    )
                val created = client.createAvailabilityEvent(RUNNER, span)
                assertEquals(1800, upstream.state.event(RUNNER, created.id).maxTrainingTime)
                client.updateAvailabilityEvent(RUNNER, created.id, span.copy(maxTrainingTime = JsonNull))
                assertNull(upstream.state.event(RUNNER, created.id).maxTrainingTime)

                assertEquals(3.9, client.updateSportSettings(RUNNER, RUN_SETTINGS + 1, 3.9).thresholdPace)
                assertEquals("false", upstream.requests.last().query["recalcHrZones"])

                client.deleteEvent(RUNNER, NOTE_EVENT)
                client.deleteWorkout(COACH, workout.id)
                assertNull(upstream.state.events[RUNNER]?.get(NOTE_EVENT))
                assertTrue(upstream.state.workoutsOf(COACH, folder.id).isEmpty())
            }
            assertTrue(upstream.requests.all { it.header("Authorization") == apiKeyCredential.authorization })
            assertTrue(upstream.overlappingWrites.isEmpty())
            assertEquals(emptyMap(), upstream.unknownWriteFields())
            val bodies = upstream.writes().filter { it.body.isNotEmpty() }
            assertEquals(8, bodies.size)
            assertTrue(bodies.all { it.header("Content-Type") == "application/json" }, "${bodies.map { it.header("Content-Type") }}")
        }

    @Test
    fun `rate limits and server errors are retried with backoff, Cloudflare edge errors are not`() =
        runBlocking {
            upstream.script("GET", "/athlete/$RUNNER", times = 2, behavior = Faults.rateLimited())
            upstream.script("GET", "/athlete/$RUNNER", behavior = Faults.serverError(503))
            upstream.script("GET", "/athlete/$COACH", behavior = Faults.cloudflare(522))
            val delays = mutableListOf<Long>()
            upstream.client(apiKeyCredential, delays).use { client ->
                assertEquals(RUNNER, client.getAthlete(RUNNER).id)
                // The current client only retries 429 and 500/502/503/504, so a Cloudflare 52x fails at once.
                assertEquals(522, assertFailsWith<IntervalsApiException> { client.getAthlete(COACH) }.status)
            }
            assertEquals(listOf(429, 429, 503, 200, 522), upstream.exchanges.map { it.status })
            assertEquals(listOf(2000L, 4000L, 6000L), delays)
        }

    @Test
    fun `a POST that landed before failing is found by the duplicate check, not repeated`() =
        runBlocking {
            upstream.script("POST", "/athlete/$COACH/folders", behavior = Faults.landThenFail(504))
            upstream.client(apiKeyCredential).use { client ->
                client.createFolder(COACH, FolderCreateDto(name = "Synthetic once", startDateLocal = "2027-01-04T00:00:00"))
            }
            assertEquals(
                1,
                upstream.state.folders[COACH]!!
                    .values
                    .count { it.name == "Synthetic once" },
            )
            assertEquals(listOf("POST", "GET"), upstream.requests.map { it.method })
        }

    @Test
    fun `OAuth code exchange sends a form and the returned token reads the athlete`() =
        runBlocking {
            val token = FakeCredential("synthetic-exchanged-token", RUNNER)
            upstream.edit { it.withOAuthGrant(FakeOAuthGrant("synthetic-client", "synthetic-code", "synthetic-verifier", token)) }
            val response =
                upstream.client(apiKeyCredential).use { it.exchangeOAuthCode("synthetic-client", "synthetic-code", "synthetic-verifier") }
            assertEquals(RUNNER, response.athlete.id)
            val exchange = upstream.requests.single()
            assertEquals("application/x-www-form-urlencoded", exchange.header("Content-Type"))
            assertNull(exchange.header("Authorization"))
            assertEquals(emptyMap(), upstream.unknownWriteFields())
            upstream.client(token.copy(oauth = true)).use { assertEquals(RUNNER, it.getAthlete(RUNNER).id) }
        }

    @Test
    fun `credential and permission failures are explicit and not retried`() =
        runBlocking {
            upstream.client(oauthCredential).use { client ->
                val blocked = assertFailsWith<IntervalsApiException> { client.getEvents(BLOCKING_RUNNER, oldest, newest) }
                assertEquals(403, blocked.status)
                assertTrue("allow their coach's apps" in blocked.message!!)
            }
            upstream.client(apiKeyCredential.copy(secret = "synthetic-revoked")).use { client ->
                assertEquals(401, assertFailsWith<IntervalsApiException> { client.getAthlete(COACH) }.status)
            }
            assertEquals(2, upstream.requests.size)
        }

    @Test
    fun `transport failures exhaust retries without changing state`() =
        runBlocking {
            val before = upstream.state
            upstream.script("PUT", times = Int.MAX_VALUE, behavior = Faults.transportFailure())
            upstream.client(apiKeyCredential).use { client ->
                val failure =
                    assertFailsWith<IntervalsApiException> {
                        client.updateEvent(RUNNER, HOLIDAY_EVENT, EventUpdateDto(name = "x", planFolderId = null, planWorkoutId = null))
                    }
                assertNull(failure.status)
                assertEquals(ConnectionStatus.OFFLINE, client.status.value)
            }
            assertEquals(IntervalsClient.MAX_ATTEMPTS, upstream.requests.size)
            assertEquals(before, upstream.state)
        }
}
