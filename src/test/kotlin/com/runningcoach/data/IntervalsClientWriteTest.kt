package com.runningcoach.data

import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalsClientWriteTest {
    private val server = FakeIntervalsServer()
    private val delays = mutableListOf<Long>()
    private val client = testClient(server, delays = delays)

    private val folderBody = FolderCreateDto(name = "Test Plan", startDateLocal = "2026-01-05T00:00:00")
    private val workoutBody = WorkoutCreateDto(folderId = FOLDER_ID, day = 2, name = "Tempo", description = "- 5km Z2 Pace")

    @Test
    fun `a failed folder POST returns the folder found by name on re-list without re-posting`() =
        runTest {
            server.onJson(HttpMethod.Post, FOLDERS, HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Get, FOLDERS, body = """[{"id":5,"name":"Other"},{"id":$FOLDER_ID,"name":"Test Plan"}]""")

            val folder = client.createFolder(OWNER, folderBody)

            assertEquals(FolderDto(FOLDER_ID, "Test Plan"), folder)
            assertEquals(1, posts().size)
            // The re-list waits out the first backoff so a POST the server is still committing becomes visible.
            assertEquals(listOf(2000L), delays)
        }

    @Test
    fun `a failed workout POST returns the workout with the same folder, day and name without re-posting`() =
        runTest {
            server.on(HttpMethod.Post, WORKOUTS) { throw IOException("connection reset") }
            server.onJson(
                HttpMethod.Get,
                WORKOUTS,
                body =
                    """
                    [{"id":29,"folder_id":$FOLDER_ID,"day":2,"name":"Easy"},
                     {"id":30,"folder_id":$FOLDER_ID,"day":3,"name":"Tempo"},
                     {"id":31,"folder_id":99,"day":2,"name":"Tempo"},
                     {"id":32,"folder_id":$FOLDER_ID,"day":2,"name":"Tempo"}]
                    """.trimIndent(),
            )

            val workout = client.createWorkout(OWNER, workoutBody)

            assertEquals(32, workout.id)
            assertEquals(1, posts().size)
        }

    @Test
    fun `a folder POST is re-sent while re-list finds no match, up to 5 POSTs`() =
        runTest {
            server.onJson(HttpMethod.Post, FOLDERS, HttpStatusCode.BadGateway, "{}")
            server.onJson(HttpMethod.Get, FOLDERS, body = """[{"id":5,"name":"Other"}]""")

            val error = assertFailsWith<IntervalsApiException> { client.createFolder(OWNER, folderBody) }

            assertEquals(IntervalsClient.MAX_ATTEMPTS, posts().size)
            assertEquals("POST", error.method)
            assertEquals(FOLDERS, error.path)
            assertEquals(502, error.status)
            // Every failed POST, the last one included, is followed by a backoff and then a re-list.
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { listOf("POST", "GET") }.flatten(), server.requests.map { it.method })
            assertEquals(listOf(2000L, 4000L, 6000L, 8000L, 10000L), delays)
        }

    @Test
    fun `every failed POST is followed by a backoff and then a re-list, and a later match is returned`() =
        runTest {
            val timeline = mutableListOf<String>()
            val client =
                IntervalsClient(server.engine, ApiCredentials(TEST_API_KEY), IntervalsClient.BASE_URL, { timeline += "wait $it" }) {
                    timeline += it.substringBefore(" ->")
                }
            server.onJson(HttpMethod.Post, FOLDERS, HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Get, FOLDERS, body = """[{"id":5,"name":"Other"}]""")
            server.onJson(HttpMethod.Get, FOLDERS, body = """[{"id":5,"name":"Other"}]""")
            server.onJson(HttpMethod.Get, FOLDERS, body = """[{"id":5,"name":"Other"},{"id":$FOLDER_ID,"name":"Test Plan"}]""")

            val folder = client.createFolder(OWNER, folderBody)

            assertEquals(FolderDto(FOLDER_ID, "Test Plan"), folder)
            assertEquals(3, posts().size)
            assertEquals(
                listOf(
                    "POST $FOLDERS",
                    "wait 2000",
                    "GET $FOLDERS",
                    "POST $FOLDERS",
                    "wait 4000",
                    "GET $FOLDERS",
                    "POST $FOLDERS",
                    "wait 6000",
                    "GET $FOLDERS",
                ),
                timeline,
            )
        }

    @Test
    fun `a workout POST is re-sent after an unmatched re-list and its success is returned`() =
        runTest {
            server.onJson(HttpMethod.Post, WORKOUTS, HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Post, WORKOUTS, body = """{"id":40,"folder_id":$FOLDER_ID,"day":2,"name":"Tempo"}""")
            server.onJson(HttpMethod.Get, WORKOUTS, body = "[]")

            val workout = client.createWorkout(OWNER, workoutBody)

            assertEquals(40, workout.id)
            assertEquals(2, posts().size)
            posts().forEach { assertEquals(IntervalsJson.encodeToString(workoutBody), it.body) }
        }

    @Test
    fun `a non-retryable POST status throws at once without a re-list`() =
        runTest {
            server.onJson(HttpMethod.Post, FOLDERS, HttpStatusCode.BadRequest, "{}")

            val error = assertFailsWith<IntervalsApiException> { client.createFolder(OWNER, folderBody) }

            assertEquals(400, error.status)
            assertEquals(listOf("POST"), server.requests.map { it.method })
        }

    @Test
    fun `an exhausted re-list fails naming the POST path`() =
        runTest {
            server.onJson(HttpMethod.Post, FOLDERS, HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Get, FOLDERS, HttpStatusCode.ServiceUnavailable, "{}")

            val error = assertFailsWith<IntervalsApiException> { client.createFolder(OWNER, folderBody) }

            assertEquals("POST", error.method)
            assertEquals(FOLDERS, error.path)
            assertEquals(1, posts().size)
            assertEquals(IntervalsClient.MAX_ATTEMPTS, server.requests.count { it.method == "GET" })
        }

    @Test
    fun `apply sends exactly the training plan id and start date`() =
        runTest {
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/training-plan", body = """{"training_plan_id":$FOLDER_ID}""")

            val plan = client.applyTrainingPlan(ATHLETE, FOLDER_ID, LocalDate(2026, 1, 5))

            assertEquals(FOLDER_ID, plan.trainingPlanId)
            val write = server.writes().single()
            assertEquals("PUT", write.method)
            assertEquals(
                Json.parseToJsonElement("""{"training_plan_id":$FOLDER_ID,"training_plan_start_date":"2026-01-05"}"""),
                Json.parseToJsonElement(write.body),
            )
        }

    @Test
    fun `move AC 137 an event update PUTs exactly the fields sent to one event by id, with no query`() =
        runTest {
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/events/77", body = """{"id":77,"category":"WORKOUT","start_date_local":"x"}""")

            val event = client.updateEvent(ATHLETE, 77, EventUpdateDto("2026-01-07T00:00:00", planFolderId = FOLDER_ID, planWorkoutId = 9))

            assertEquals(77, event.id)
            val write = server.writes().single()
            assertEquals("PUT /athlete/$ATHLETE/events/77", "${write.method} ${write.path}")
            assertEquals(emptyMap(), write.query)
            assertEquals(
                Json.parseToJsonElement("""{"start_date_local":"2026-01-07T00:00:00","plan_folder_id":$FOLDER_ID,"plan_workout_id":9}"""),
                Json.parseToJsonElement(write.body),
            )
        }

    @Test
    fun `move AC 77 a workout update sends its day only when moving it, and leaves out a missing description`() =
        runTest {
            server.onJson(HttpMethod.Put, "$WORKOUTS/42", body = """{"id":42}""")

            client.updateWorkout(OWNER, 42, WorkoutUpdateDto("Easy", null, day = 3))
            client.updateWorkout(OWNER, 42, WorkoutUpdateDto("Easy", "- 5km Z2 Pace"))

            assertEquals(
                listOf("""{"name":"Easy","day":3}""", """{"name":"Easy","description":"- 5km Z2 Pace"}""").map(Json::parseToJsonElement),
                server.writes().map { Json.parseToJsonElement(it.body) },
            )
        }

    @Test
    fun `availability AC 93 and 125 the removals send one event or one workout by id, with no query and no body`() =
        runTest {
            server.onJson(HttpMethod.Delete, "/athlete/$ATHLETE/events/77", body = "{}")
            server.onJson(HttpMethod.Delete, "$WORKOUTS/42", body = "{}")

            client.deleteEvent(ATHLETE, 77)
            client.deleteWorkout(OWNER, 42)

            assertEquals(
                listOf("DELETE /athlete/$ATHLETE/events/77", "DELETE $WORKOUTS/42"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertTrue(server.writes().all { it.query.isEmpty() && it.body.isEmpty() })
        }

    @Test
    fun `availability AC 20 to 23 and 126 to 127 an availability event is POSTed or PUT by id with no query, as encoded`() =
        runTest {
            server.onJson(HttpMethod.Post, "/athlete/$ATHLETE/events", body = """{"id":88,"category":"SICK","start_date_local":"x"}""")
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/events/88", body = """{"id":88,"category":"HOLIDAY","start_date_local":"x"}""")
            val body =
                AvailabilityEventDto(
                    AvailabilityCategory.SICK,
                    "2026-12-07T00:00:00",
                    "2026-12-10T00:00:00",
                    "Sick",
                    "LIMITED",
                    maxTrainingTime = JsonPrimitive(2700),
                )

            assertEquals(88, client.createAvailabilityEvent(ATHLETE, body).id)
            client.updateAvailabilityEvent(
                ATHLETE,
                88,
                body.copy(
                    category = AvailabilityCategory.HOLIDAY,
                    trainingAvailability = "NORMAL",
                    maxTrainingTime = JsonNull,
                    description = "",
                ),
            )

            assertEquals(
                listOf("POST /athlete/$ATHLETE/events", "PUT /athlete/$ATHLETE/events/88"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            assertTrue(server.writes().all { it.query.isEmpty() })
            assertEquals(
                listOf(
                    """{"category":"SICK","start_date_local":"2026-12-07T00:00:00",""" +
                        """"end_date_local":"2026-12-10T00:00:00","name":"Sick",""" +
                        """"training_availability":"LIMITED","max_training_time":2700}""",
                    """{"category":"HOLIDAY","start_date_local":"2026-12-07T00:00:00",""" +
                        """"end_date_local":"2026-12-10T00:00:00","name":"Sick",""" +
                        """"training_availability":"NORMAL","max_training_time":null,"description":""}""",
                ).map(Json::parseToJsonElement),
                server.writes().map { Json.parseToJsonElement(it.body) },
            )
            // JSON null is sent as such, not left out (AC 37).
            assertTrue("\"max_training_time\":null" in server.writes().last().body, server.writes().last().body)
        }

    @Test
    fun `availability a failed availability POST returns the event found on its first day without re-posting`() =
        runTest {
            server.on(HttpMethod.Post, "/athlete/$ATHLETE/events") { throw IOException("connection reset") }
            server.onJson(
                HttpMethod.Get,
                "/athlete/$ATHLETE/events",
                body =
                    """
                    [{"id":5,"category":"NOTE","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00","name":"Sick"},
                     {"id":6,"category":"SICK","start_date_local":"2026-12-07T00:00:00","end_date_local":"2026-12-08T00:00:00",
                      "name":"Sick","training_availability":"UNAVAILABLE"}]
                    """.trimIndent(),
            )
            val body = AvailabilityEventDto(AvailabilityCategory.SICK, "2026-12-07T00:00:00", "2026-12-08T00:00:00", "Sick", "UNAVAILABLE")

            assertEquals(6, client.createAvailabilityEvent(ATHLETE, body).id)
            assertEquals(1, posts().size)
            assertEquals(mapOf("oldest" to "2026-12-07", "newest" to "2026-12-07"), server.requests.last().query)
        }

    @Test
    fun `availability SEC-1 a failed POST is re-sent rather than answered by an event there before it or differing in note or cap`() =
        runTest {
            server.on(HttpMethod.Post, "/athlete/$ATHLETE/events") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Post, "/athlete/$ATHLETE/events", body = """{"id":9,"category":"SICK","start_date_local":"x"}""")
            val same =
                """"category":"SICK","start_date_local":"2026-12-07T00:00:00",""" +
                    """"end_date_local":"2026-12-08T00:00:00","name":"Sick","""
            server.onJson(
                HttpMethod.Get,
                "/athlete/$ATHLETE/events",
                body =
                    """[{"id":6,$same"training_availability":"LIMITED","max_training_time":2700,"description":"Flu"},""" +
                        """{"id":7,$same"training_availability":"LIMITED","max_training_time":1800,"description":"Flu"},""" +
                        """{"id":8,$same"training_availability":"LIMITED","max_training_time":2700,"description":"Cold"}]""",
            )
            val body =
                AvailabilityEventDto(
                    AvailabilityCategory.SICK,
                    "2026-12-07T00:00:00",
                    "2026-12-08T00:00:00",
                    "Sick",
                    "LIMITED",
                    maxTrainingTime = JsonPrimitive(2700),
                    description = "Flu",
                )

            // Event 6 matches every field, but was there before the POST.
            assertEquals(9, client.createAvailabilityEvent(ATHLETE, body, existing = setOf(6)).id)
            assertEquals(2, posts().size)
        }

    private fun posts() = server.requests.filter { it.method == "POST" }

    private companion object {
        const val OWNER = "i900001"
        const val ATHLETE = "i900002"
        const val FOLDER_ID = 700L
        const val FOLDERS = "/athlete/$OWNER/folders"
        const val WORKOUTS = "/athlete/$OWNER/workouts"
    }
}
