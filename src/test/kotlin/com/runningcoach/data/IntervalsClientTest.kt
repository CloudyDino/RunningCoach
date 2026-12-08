package com.runningcoach.data

import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntervalsClientTest {
    private val server = FakeIntervalsServer()
    private val logLines = mutableListOf<String>()
    private val delays = mutableListOf<Long>()
    private val client = testClient(server, logger = { logLines += it }, delays = delays)

    private val athleteJson = """{"id":"$ATHLETE","name":"Test Runner","icu_api_key":"$TEST_API_KEY","sportSettings":[]}"""

    @Test
    fun `missing or blank plan zone uses the profile zone while a present plan zone takes precedence`() =
        runTest {
            val planPath = "/athlete/$ATHLETE/training-plan"
            server.onJson(HttpMethod.Get, planPath, body = """{"timezone":null}""")
            server.onJson(HttpMethod.Get, planPath, body = """{"timezone":"  "}""")
            server.onJson(HttpMethod.Get, planPath, body = """{"timezone":"Europe/London"}""")
            server.onJson(HttpMethod.Get, planPath, body = """{"timezone":"invalid-zone"}""")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """{"id":"$ATHLETE","timezone":"America/Chicago"}""")

            assertEquals("America/Chicago", client.getTrainingPlan(ATHLETE).timezone)
            assertEquals("America/Chicago", client.getTrainingPlan(ATHLETE).timezone)
            assertEquals("Europe/London", client.getTrainingPlan(ATHLETE).timezone)
            assertEquals("invalid-zone", client.getTrainingPlan(ATHLETE).timezone)
            assertEquals(2, server.requests.count { it.path == "/athlete/$ATHLETE" })
        }

    @Test
    fun `missing or failed profile leaves the plan zone unknown`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/training-plan", body = """{"timezone":null}""")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """{"id":"$ATHLETE","timezone":null}""")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", HttpStatusCode.Forbidden, "{}")

            assertNull(client.getTrainingPlan(ATHLETE).timezone)
            assertNull(client.getTrainingPlan(ATHLETE).timezone)
        }

    @Test
    fun `folder document retains fields not represented by the folder DTO`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$ATHLETE/folders",
                body = """[{"id":42,"name":"Plan","owner":{"name":"Runner"},"visibility":"PRIVATE","future_field":[1,null]}]""",
            )
            val folder = client.getFolderDocuments(ATHLETE).single()
            assertEquals("PRIVATE", folder.getValue("visibility").jsonPrimitive.content)
            assertEquals(
                "Runner",
                folder
                    .getValue("owner")
                    .jsonObject
                    .getValue("name")
                    .jsonPrimitive.content,
            )
            assertEquals("[1,null]", folder.getValue("future_field").toString())
            assertEquals(emptyMap(), server.requests.single().query)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `folder update sends the complete document to the owner without a query`() =
        runTest {
            val body = """{"id":42,"name":"Plan","owner":{"name":"Runner"},"visibility":"PRIVATE","description":"New"}"""
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/folders/42", body = body)
            val document = IntervalsJson.parseToJsonElement(body).jsonObject

            assertEquals(document, client.updateFolderDocument(ATHLETE, 42, document))
            val request = server.requests.single()
            assertEquals("PUT" to "/athlete/$ATHLETE/folders/42", request.method to request.path)
            assertEquals(emptyMap(), request.query)
            assertEquals(document, IntervalsJson.parseToJsonElement(request.body).jsonObject)
        }

    @Test
    fun `a failed full folder update is not replayed`() =
        runTest {
            val path = "/athlete/$ATHLETE/folders/42"
            server.onJson(HttpMethod.Put, path, HttpStatusCode.BadGateway, "{}")
            server.onJson(HttpMethod.Put, path, body = """{"id":42}""")

            val error =
                assertFailsWith<IntervalsApiException> {
                    client.updateFolderDocument(ATHLETE, 42, IntervalsJson.parseToJsonElement("""{"id":42}""").jsonObject)
                }

            assertTrue(error.writeOutcomeUncertain)
            assertEquals(1, server.writes().size)
            assertTrue(delays.isEmpty())
        }

    @Test
    fun `a full folder update with a lost response is not replayed`() =
        runTest {
            val path = "/athlete/$ATHLETE/folders/42"
            server.on(HttpMethod.Put, path) { throw IOException("connection reset") }
            server.onJson(HttpMethod.Put, path, body = """{"id":42}""")

            val error =
                assertFailsWith<IntervalsApiException> {
                    client.updateFolderDocument(ATHLETE, 42, IntervalsJson.parseToJsonElement("""{"id":42}""").jsonObject)
                }

            assertTrue(error.writeOutcomeUncertain)
            assertEquals(1, server.writes().size)
            assertTrue(delays.isEmpty())
        }

    @Test
    fun `every request carries basic auth and the app user agent`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = athleteJson)
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = "[]")
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/training-plan", body = "{}")

            client.getAthlete(ATHLETE)
            client.getFolders(ATHLETE)
            client.applyTrainingPlan(ATHLETE, 7L, LocalDate(2026, 1, 5))

            val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("API_KEY:$TEST_API_KEY".toByteArray())
            assertEquals(3, server.requests.size)
            server.requests.forEach {
                assertEquals(expectedAuth, it.headers[HttpHeaders.Authorization], "${it.method} ${it.path}")
                assertEquals(AppInfo.USER_AGENT, it.headers[HttpHeaders.UserAgent], "${it.method} ${it.path}")
            }
            assertEquals("RunningCoach/${AppInfo.VERSION}", AppInfo.USER_AGENT)
            assertTrue(Regex("""\d+\.\d+\.\d+""").matches(AppInfo.VERSION), AppInfo.VERSION)
        }

    @ParameterizedTest
    @ValueSource(ints = [429, 500, 502, 503, 504])
    fun `a retryable status is retried until the first success is returned`(status: Int) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", HttpStatusCode.fromValue(status), "{}")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", HttpStatusCode.fromValue(status), "{}")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = """[{"id":11,"name":"Plan A"}]""")

            val folders = client.getFolders(ATHLETE)

            assertEquals(listOf(FolderDto(11, "Plan A")), folders)
            assertEquals(3, server.requests.size)
        }

    @Test
    fun `a transport exception is retried until the first success is returned`() =
        runTest {
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = """[{"id":11,"name":"Plan A"}]""")

            assertEquals(listOf(FolderDto(11, "Plan A")), client.getFolders(ATHLETE))
            assertEquals(2, server.requests.size)
        }

    @Test
    fun `a PUT is retried on a retryable status`() =
        runTest {
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/42", HttpStatusCode.BadGateway, "{}")
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/42", body = """{"id":42,"name":"Easy"}""")

            val workout = client.updateWorkout(ATHLETE, 42, WorkoutUpdateDto("Easy", "- 5km Z2 Pace"))

            assertEquals(42, workout.id)
            assertEquals(2, server.writes().size)
        }

    @Test
    fun `a DELETE is retried on a retryable status`() =
        runTest {
            server.onJson(HttpMethod.Delete, "/athlete/$ATHLETE/events/42", HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Delete, "/athlete/$ATHLETE/events/42", body = "{}")

            client.deleteEvent(ATHLETE, 42)

            assertEquals(listOf("DELETE", "DELETE"), server.requests.map { it.method })
            assertEquals(listOf(2000L), delays)
        }

    @Test
    fun `deleteEvent sends one DELETE of that event alone, with no query and no body`() =
        runTest {
            server.onJson(HttpMethod.Delete, "/athlete/$ATHLETE/events/42", body = "{}")

            client.deleteEvent(ATHLETE, 42)

            val request = server.requests.single()
            assertEquals("DELETE" to "/athlete/$ATHLETE/events/42", request.method to request.path)
            assertEquals(emptyMap(), request.query)
            assertEquals("", request.body)
        }

    @ParameterizedTest
    @ValueSource(strings = ["GET", "PUT", "DELETE"])
    fun `five failures raise an error naming method, path and last status and send no sixth request`(method: String) =
        runTest {
            val path =
                when (method) {
                    "GET" -> "/athlete/$ATHLETE/folders"
                    "PUT" -> "/athlete/$ATHLETE/workouts/42"
                    else -> "/athlete/$ATHLETE/events/42"
                }
            server.onJson(HttpMethod.parse(method), path, HttpStatusCode.ServiceUnavailable, "{}")

            val error =
                assertFailsWith<IntervalsApiException> {
                    when (method) {
                        "GET" -> client.getFolders(ATHLETE)
                        "PUT" -> client.updateWorkout(ATHLETE, 42, WorkoutUpdateDto("Easy", "- 5km Z2 Pace"))
                        else -> client.deleteEvent(ATHLETE, 42)
                    }
                }

            assertEquals(IntervalsClient.MAX_ATTEMPTS, server.requests.size)
            assertEquals(method, error.method)
            assertEquals(path, error.path)
            assertEquals(503, error.status)
            assertTrue(error.message!!.contains(method), error.message)
            assertTrue(error.message!!.contains(path), error.message)
            assertTrue(error.message!!.contains("503"), error.message)
        }

    @Test
    fun `five transport failures raise an error naming the exception`() =
        runTest {
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }

            val error = assertFailsWith<IntervalsApiException> { client.getFolders(ATHLETE) }

            assertEquals(IntervalsClient.MAX_ATTEMPTS, server.requests.size)
            assertNull(error.status)
            assertTrue(error.message!!.contains("GET /athlete/$ATHLETE/folders"), error.message)
            assertTrue(error.message!!.contains("IOException: connection reset"), error.message)
        }

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 404])
    fun `a non-retryable status is sent exactly once`(status: Int) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", HttpStatusCode.fromValue(status), "{}")

            val error = assertFailsWith<IntervalsApiException> { client.getAthlete(ATHLETE) }

            assertEquals(1, server.requests.size)
            assertEquals(status, error.status)
            assertTrue(delays.isEmpty())
        }

    @Test
    fun `retry waits are 2, 4, 6 and 8 seconds through the injected delay`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", HttpStatusCode.TooManyRequests, "{}")

            assertFailsWith<IntervalsApiException> { client.getFolders(ATHLETE) }

            assertEquals(listOf(2000L, 4000L, 6000L, 8000L), delays)
        }

    /** A client whose retry waits record its [IntervalsClient.status] while they wait. */
    private fun statusClient(whileWaiting: MutableList<ConnectionStatus>): IntervalsClient {
        lateinit var watched: IntervalsClient
        watched =
            IntervalsClient(
                server.engine,
                ApiCredentials(TEST_API_KEY),
                IntervalsClient.BASE_URL,
                { whileWaiting += watched.status.value },
                {},
            )
        return watched
    }

    @Test
    fun `§0f AC 125 any response, an error status included, leaves the status CONNECTED and a 503 retry waits RECONNECTING`() =
        runTest {
            val waiting = mutableListOf<ConnectionStatus>()
            val watched = statusClient(waiting)
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = athleteJson)
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", HttpStatusCode.ServiceUnavailable, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/events", HttpStatusCode.NotFound, "{}")
            assertEquals(ConnectionStatus.UNKNOWN, watched.status.value)

            watched.getAthlete(ATHLETE)
            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
            watched.getFolders(ATHLETE)
            assertEquals(listOf(ConnectionStatus.RECONNECTING), waiting)
            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
            assertFailsWith<IntervalsApiException> { watched.getEvents(ATHLETE, LocalDate(2026, 1, 5), LocalDate(2026, 1, 11)) }
            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
        }

    @Test
    fun `§0f AC 125 network failures wait RECONNECTING, end OFFLINE once no retry is left, and the next response reconnects`() =
        runTest {
            val waiting = mutableListOf<ConnectionStatus>()
            val watched = statusClient(waiting)
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = athleteJson)

            assertFailsWith<IntervalsApiException> { watched.getFolders(ATHLETE) }
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS - 1) { ConnectionStatus.RECONNECTING }, waiting)
            assertEquals(ConnectionStatus.OFFLINE, watched.status.value)

            watched.getAthlete(ATHLETE)
            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("transportFailures")
    fun `§0f AC 125 every engine transport failure is retried, waits RECONNECTING and ends OFFLINE`(
        name: String,
        failure: () -> Throwable,
    ) = runTest {
        val waiting = mutableListOf<ConnectionStatus>()
        val watched = statusClient(waiting)
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw failure() }

        val error = assertFailsWith<IntervalsApiException>(name) { watched.getFolders(ATHLETE) }

        assertEquals(IntervalsClient.MAX_ATTEMPTS, server.requests.size, name)
        assertNull(error.status, name)
        assertEquals(List(IntervalsClient.MAX_ATTEMPTS - 1) { ConnectionStatus.RECONNECTING }, waiting, name)
        assertEquals(ConnectionStatus.OFFLINE, watched.status.value, name)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("transportFailures")
    fun `an engine transport failure followed by a response returns that response`(
        name: String,
        failure: () -> Throwable,
    ) = runTest {
        server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw failure() }
        server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = """[{"id":11,"name":"Plan A"}]""")

        assertEquals(listOf(FolderDto(11, "Plan A")), client.getFolders(ATHLETE), name)
        assertEquals(2, server.requests.size, name)
    }

    @Test
    fun `§0f AC 125 a first response with an error status turns a fresh client CONNECTED`() =
        runTest {
            val watched = statusClient(mutableListOf())
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", HttpStatusCode.NotFound, "{}")
            assertEquals(ConnectionStatus.UNKNOWN, watched.status.value)

            assertFailsWith<IntervalsApiException> { watched.getAthlete(ATHLETE) }

            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
        }

    @Test
    fun `§0f AC 125 an error-status response after going OFFLINE reconnects`() =
        runTest {
            val watched = statusClient(mutableListOf())
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", HttpStatusCode.NotFound, "{}")
            assertFailsWith<IntervalsApiException> { watched.getFolders(ATHLETE) }
            assertEquals(ConnectionStatus.OFFLINE, watched.status.value)

            assertFailsWith<IntervalsApiException> { watched.getAthlete(ATHLETE) }

            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
        }

    @Test
    fun `§0f AC 125 a server answering 503 to every attempt waits RECONNECTING and ends CONNECTED, not OFFLINE`() =
        runTest {
            val waiting = mutableListOf<ConnectionStatus>()
            val watched = statusClient(waiting)
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", HttpStatusCode.ServiceUnavailable, "{}")

            val error = assertFailsWith<IntervalsApiException> { watched.getFolders(ATHLETE) }

            assertEquals(503, error.status)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS - 1) { ConnectionStatus.RECONNECTING }, waiting)
            assertEquals(ConnectionStatus.CONNECTED, watched.status.value)
        }

    @Test
    fun `§0f AC 125 a POST failing on the network every attempt ends OFFLINE after its duplicate checks`() =
        runTest {
            val watched = statusClient(mutableListOf())
            server.on(HttpMethod.Post, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = "[]")

            assertFailsWith<IntervalsApiException> {
                watched.createFolder(ATHLETE, FolderCreateDto(name = "Plan A", startDateLocal = "2026-01-05"))
            }

            assertEquals(IntervalsClient.MAX_ATTEMPTS, server.requests.count { it.method == "POST" })
            assertEquals(ConnectionStatus.OFFLINE, watched.status.value)
        }

    @Test
    fun `the api key never appears in credentials, exception messages or log lines`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", HttpStatusCode.Unauthorized, "{}")
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/folders") { throw IOException("connection reset") }
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/42", HttpStatusCode.InternalServerError, "{}")

            val errors =
                listOf(
                    assertFailsWith<IntervalsApiException> { client.getAthlete(ATHLETE) },
                    assertFailsWith<IntervalsApiException> { client.getFolders(ATHLETE) },
                    assertFailsWith<IntervalsApiException> { client.updateWorkout(ATHLETE, 42, WorkoutUpdateDto("Easy", "x")) },
                )

            assertFalse(ApiCredentials(TEST_API_KEY).toString().contains(TEST_API_KEY))
            errors.forEach { assertFalse(it.toString().contains(TEST_API_KEY), it.toString()) }
            // One line per attempt: 1 (401) + 5 (transport) + 5 (500).
            assertEquals(11, logLines.size, logLines.toString())
            logLines.forEach { assertFalse(it.contains(TEST_API_KEY), it) }
        }

    @Test
    fun `an athlete payload with icu_api_key yields a model without the key`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = athleteJson)

            val athlete = client.getAthlete(ATHLETE)

            assertEquals(AthleteDto(ATHLETE, "Test Runner"), athlete)
            assertFalse(athlete.toString().contains(TEST_API_KEY))
            val reencoded = IntervalsJson.encodeToString(athlete)
            assertFalse(reencoded.contains("icu_api_key"), reencoded)
            assertFalse(reencoded.contains(TEST_API_KEY), reencoded)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"id":123,"name":"Test Runner","icu_api_key":"$TEST_API_KEY"}""",
            """{"id":"$ATHLETE","sportSettings":"none","icu_api_key":"$TEST_API_KEY"}""",
            """{"id":"$ATHLETE","icu_api_key":"$TEST_API_KEY","name":""",
        ],
    )
    fun `an unreadable athlete payload with icu_api_key fails without the key in the error`(payload: String) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = payload)

            val error = assertFailsWith<IntervalsApiException> { client.getAthlete(ATHLETE) }

            assertEquals("GET", error.method)
            assertEquals("/athlete/$ATHLETE", error.path)
            assertEquals(200, error.status)
            assertEquals(1, server.requests.size)
            generateSequence<Throwable>(error) { it.cause }.forEach {
                assertFalse(it.toString().contains(TEST_API_KEY), it.toString())
                assertFalse(it.stackTraceToString().contains(TEST_API_KEY), it.stackTraceToString())
            }
            logLines.forEach { assertFalse(it.contains(TEST_API_KEY), it) }
        }

    @Test
    fun `an unreadable response body fails with the method and path but without the body`() =
        runTest {
            val body = """{"unexpected":"synthetic-body-text"}"""
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = body)
            server.onJson(HttpMethod.Put, "/athlete/$ATHLETE/workouts/42", body = body)
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/wellness", body = """[{"restingHR":48}]""")

            val errors =
                listOf(
                    assertFailsWith<IntervalsApiException> { client.getFolders(ATHLETE) },
                    assertFailsWith<IntervalsApiException> { client.updateWorkout(ATHLETE, 42, WorkoutUpdateDto("Easy", "x")) },
                    assertFailsWith<IntervalsApiException> {
                        client.getWellness(ATHLETE, LocalDate(2026, 3, 1), LocalDate(2026, 3, 2))
                    },
                )

            assertEquals(listOf("GET", "PUT", "GET"), errors.map { it.method })
            assertEquals(3, server.requests.size)
            errors.forEach {
                assertTrue(it.message!!.contains("${it.method} ${it.path} returned an unreadable body"), it.message)
                assertFalse(it.toString().contains("synthetic-body-text"), it.toString())
                assertNull(it.cause)
            }
        }

    @ParameterizedTest
    @ValueSource(strings = ["""[{"name":"Plan A"}]""", """[{"id":"eleven","name":"Plan A"}]"""])
    fun `a missing or mistyped field is named with the method and endpoint path`(body: String) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = body)

            val error = assertFailsWith<IntervalsApiException> { client.getFolders(ATHLETE) }

            assertEquals("GET /athlete/$ATHLETE/folders returned an unreadable body at $[0].id", error.message)
        }

    @Test
    fun `a mistyped value that itself reads like a path is not reflected into the message`() =
        runTest {
            // kotlinx quotes a mistyped number before its own trailing "at path:" suffix.
            val body = """[{"id":"a1","start_date_local":"2026-03-01","distance":"at path: ${'$'}SECRET-BODY-VALUE-123"}]"""
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/activities", body = body)

            val oldest = LocalDate(2026, 1, 1)
            val newest = LocalDate(2026, 3, 31)

            val error = assertFailsWith<IntervalsApiException> { client.getActivities(ATHLETE, oldest, newest) }

            assertEquals("GET /athlete/$ATHLETE/activities returned an unreadable body at $[0].distance", error.message)
        }

    @Test
    fun `a profile missing its id names the field at the root of the athlete endpoint`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """{"name":"SECRET-BODY-VALUE-123","icu_api_key":"$TEST_API_KEY"}""")

            val error = assertFailsWith<IntervalsApiException> { client.getAthlete(ATHLETE) }

            assertEquals("GET /athlete/$ATHLETE returned an unreadable body at $.id", error.message)
        }

    @Test
    fun `a body that is not the expected JSON shape names the failure type when no path is reported`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE", body = """[{"id":"$ATHLETE","name":"SECRET-BODY-VALUE-123"}]""")

            val error = assertFailsWith<IntervalsApiException> { client.getAthlete(ATHLETE) }

            assertEquals("GET /athlete/$ATHLETE returned an unreadable body: IllegalArgumentException", error.message)
        }

    @Test
    fun `an unreadable body message holds neither the body nor the key nor any JSON value`() =
        runTest {
            val bodySentinel = "SECRET-BODY-VALUE-123"
            val keySentinel = "TEST-KEY-XYZ"
            server.onJson(HttpMethod.Get, "/athlete/$ATHLETE/folders", body = """[{"id":"$bodySentinel","name":"$keySentinel"}]""")

            val error = assertFailsWith<IntervalsApiException> { testClient(server, apiKey = keySentinel).getFolders(ATHLETE) }

            val message = error.message!!
            assertTrue(message.startsWith("GET /athlete/$ATHLETE/folders returned an unreadable body"), message)
            listOf(bodySentinel, keySentinel, "\"", "JSON input").forEach { assertFalse(message.contains(it), message) }
            assertNull(error.cause)
        }

    @ParameterizedTest
    @ValueSource(strings = ["i1/../../athlete/i2/workouts/5?", "i1?limit=1", "i1#x", "i1/folders", "i 1"])
    fun `an id with path or query characters is sent as one encoded path segment`(id: String) =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/[^/]+/folders", body = "[]")
            server.onJson(HttpMethod.Put, "/athlete/[^/]+/workouts/42", body = """{"id":42}""")

            client.getFolders(id)
            client.updateWorkout(id, 42, WorkoutUpdateDto("Easy", "x"))

            val (get, put) = server.requests.map { it.path.split("/") }
            assertEquals(listOf("", "athlete", get[2], "folders"), get)
            assertEquals(listOf("", "athlete", put[2], "workouts", "42"), put)
            assertEquals(listOf(id, id), listOf(get[2].decodeURLPart(), put[2].decodeURLPart()))
            server.requests.forEach { assertTrue(it.query.isEmpty(), it.query.toString()) }
        }

    @ParameterizedTest
    @ValueSource(strings = ["", ".", ".."])
    fun `an empty or dot-only id is rejected before any request`(id: String) =
        runTest {
            assertFailsWith<IllegalArgumentException> { client.getFolders(id) }
            assertFailsWith<IllegalArgumentException> { client.createFolder(id, FolderCreateDto(name = "P", startDateLocal = "x")) }

            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `activities page backwards from the oldest start date, stop on a short page and are deduplicated`() =
        runTest {
            val path = "/athlete/$ATHLETE/activities"
            server.onJson(HttpMethod.Get, path, body = activities("a5" to "2026-03-05T07:00:00", "a4" to "2026-03-04T07:00:00"))
            // The cursor date is inclusive, so the boundary activity a4 comes back on the next page. This page is not
            // sorted, so the cursor must be its oldest start date (a3), not its last item.
            server.onJson(HttpMethod.Get, path, body = activities("a3" to "2026-03-03T07:00:00", "a4" to "2026-03-04T07:00:00"))
            server.onJson(HttpMethod.Get, path, body = activities("a2" to "2026-03-02T07:00:00"))

            val result = client.getActivities(ATHLETE, LocalDate(2026, 1, 1), LocalDate(2026, 3, 31), pageLimit = 2)

            assertEquals(listOf("a5", "a4", "a3", "a2"), result.map { it.id })
            val queries = server.requests.map { it.query }
            assertEquals(3, queries.size)
            assertEquals(listOf("2026-03-31", "2026-03-04T07:00:00", "2026-03-03T07:00:00"), queries.map { it["newest"] })
            queries.forEach {
                assertEquals("2026-01-01", it["oldest"])
                assertEquals("2", it["limit"])
            }
        }

    @Test
    fun `a full last page is followed by one empty page`() =
        runTest {
            val path = "/athlete/$ATHLETE/activities"
            server.onJson(HttpMethod.Get, path, body = activities("a2" to "2026-03-02T07:00:00", "a1" to "2026-03-01T07:00:00"))
            server.onJson(HttpMethod.Get, path, body = "[]")

            val result = client.getActivities(ATHLETE, LocalDate(2026, 1, 1), LocalDate(2026, 3, 31), pageLimit = 2)

            assertEquals(listOf("a2", "a1"), result.map { it.id })
            assertEquals(2, server.requests.size)
        }

    @Test
    fun `workouts from other folders are dropped`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$ATHLETE/workouts",
                body =
                    """
                    [{"id":3,"folder_id":7,"day":2,"name":"Tempo"},
                     {"id":2,"folder_id":8,"day":0,"name":"Other folder"},
                     {"id":1,"folder_id":7,"day":0,"name":"Easy"},
                     {"id":4,"day":1,"name":"No folder"}]
                    """.trimIndent(),
            )

            val workouts = client.getWorkouts(ATHLETE, 7)

            assertEquals(listOf(1L, 3L), workouts.map { it.id })
            assertEquals("7", server.requests.single().query["folderId"])
        }

    @Test
    fun `activity details are fetched with intervals in chunks of 40 ids`() =
        runTest {
            server.on(HttpMethod.Get, "/athlete/$ATHLETE/activities/.+") { request ->
                val ids = idsInPath(request.url.encodedPath)
                respondJson(ids.joinToString(",", "[", "]") { """{"id":"$it"}""" })
            }
            val ids = (1..45).map { "a$it" }

            val details = client.getActivityDetails(ATHLETE, ids)

            assertEquals(ids, details.map { it.id })
            assertEquals(listOf(40, 5), server.requests.map { idsInPath(it.path).size })
            server.requests.forEach { assertEquals("true", it.query["intervals"]) }
        }

    @Test
    fun `wellness keeps only numeric fields keyed by name`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$ATHLETE/wellness",
                body =
                    """
                    [{"id":"2026-03-01","restingHR":48,"injury":2.0,"comments":"ok","sleepSecs":null},
                     {"id":"2026-03-02","restingHR":null,"injury":null}]
                    """.trimIndent(),
            )

            val wellness = client.getWellness(ATHLETE, LocalDate(2026, 3, 1), LocalDate(2026, 3, 2))

            assertEquals(
                listOf(
                    WellnessDto("2026-03-01", mapOf("restingHR" to 48.0, "injury" to 2.0)),
                    WellnessDto("2026-03-02", emptyMap()),
                ),
                wellness,
            )
        }

    private fun idsInPath(path: String) = path.substringAfterLast("/").split(",")

    private fun activities(vararg idAndStart: Pair<String, String>) =
        idAndStart.joinToString(",", "[", "]") { (id, start) -> """{"id":"$id","start_date_local":"$start","type":"Run"}""" }

    private companion object {
        const val ATHLETE = "i900001"

        /** What an engine throws when the network fails: CIO's unresolved host is no IOException; the rest are. */
        @JvmStatic
        fun transportFailures(): List<Arguments> =
            listOf<Pair<String, () -> Throwable>>(
                "UnresolvedAddressException" to { UnresolvedAddressException() },
                "ConnectException" to { ConnectException("Connection refused") },
                "UnknownHostException" to { UnknownHostException("intervals.icu") },
                "SocketTimeoutException" to { SocketTimeoutException("Read timed out") },
                "HttpRequestTimeoutException" to { HttpRequestTimeoutException("${IntervalsClient.BASE_URL}/athlete", 10_000L) },
            ).map { (name, failure) -> Arguments.of(name, failure) }
    }
}
