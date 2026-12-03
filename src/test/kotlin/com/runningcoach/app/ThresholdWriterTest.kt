package com.runningcoach.app

import com.runningcoach.data.IntervalsClient.Companion.MAX_ATTEMPTS
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ThresholdWriterTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val delays = mutableListOf<Long>()
    private val clock = Clock.fixed(PlanFixtures.TODAY.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)

    /** What a 9:49/mi T pace is sent as, in m/s. */
    private val sentMps = METERS_PER_MILE / T_PACE_SEC_PER_MI

    private val putPath = "/athlete/$COACHED/sport-settings/$SETTINGS_ID"
    private val readPath = "/athlete/$COACHED/sport-settings"

    private lateinit var session: AthleteSession

    /** A writer for a session with the coached athlete selected, whose settings the write targets. */
    private fun writer(): ThresholdWriter {
        val services =
            AppServices(
                { server.engine },
                InMemorySecretStore(),
                PreferencesStore(dir.resolve("preferences.json")),
                clock,
                {},
                {},
                Dispatchers.IO,
            )
        session = AthleteSession(testClient(server, delays = delays), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return ThresholdWriter(session)
    }

    /** A Ride record first, then the shared Run record holding [runPace] m/s, as `GET /sport-settings` lists them. */
    private fun settings(runPace: Double) =
        """[{"id":$RIDE_SETTINGS_ID,"types":["Ride","VirtualRide"],"threshold_pace":null},""" +
            """{"id":$SETTINGS_ID,"types":["Run","TrailRun","VirtualRun"],"threshold_pace":$runPace}]"""

    private fun putAnswers() = server.onJson(HttpMethod.Put, putPath, body = """{"id":$SETTINGS_ID,"threshold_pace":$sentMps}""")

    @Test
    fun `§0d AC 89 AC 90 one PUT with only threshold_pace in m per s and HR zones kept, then a GET read-back`() =
        runTest {
            putAnswers()
            server.onJson(HttpMethod.Get, readPath, body = settings(sentMps + READ_BACK_DRIFT))

            val result = writer().write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI)

            assertEquals(ThresholdResult.Success(WrittenObject(WrittenObject.SPORT_SETTINGS, "$SETTINGS_ID")), result)
            assertEquals(listOf("PUT" to putPath, "GET" to readPath), server.requests.map { it.method to it.path })
            val put = server.writes().single()
            assertEquals(mapOf("recalcHrZones" to "false"), put.query)
            val body = Json.parseToJsonElement(put.body).jsonObject
            assertEquals(setOf("threshold_pace"), body.keys)
            assertEquals(METERS_PER_MILE / T_PACE_SEC_PER_MI, body.getValue("threshold_pace").jsonPrimitive.double, 0.001)
        }

    @Test
    fun `§0d AC 90 a read-back that differs from the sent value, or has no such record, is a failure`() =
        runTest {
            putAnswers()
            server.onJson(HttpMethod.Get, readPath, body = settings(sentMps + 2 * ThresholdWriter.READ_BACK_TOLERANCE_MPS))
            server.onJson(HttpMethod.Get, readPath, body = """[{"id":$RIDE_SETTINGS_ID,"types":["Ride"],"threshold_pace":$sentMps}]""")
            val writer = writer()

            val differs = assertIs<ThresholdResult.Failure>(writer.write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI))
            val missing = assertIs<ThresholdResult.Failure>(writer.write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI))

            assertEquals("GET $readPath", differs.call)
            assertTrue("reads back 2.734 m/s" in differs.message, differs.message)
            assertTrue("reads back no threshold pace" in missing.message, missing.message)
        }

    @Test
    fun `§0d AC 92 a 503 then 200 succeeds through the write retry, and the athlete's lock makes a second write Busy`() =
        runTest {
            val putStarted = CompletableDeferred<Unit>()
            val releasePut = CompletableDeferred<Unit>()
            server.onJson(HttpMethod.Put, putPath, HttpStatusCode.ServiceUnavailable, "{}")
            server.on(HttpMethod.Put, putPath) {
                putStarted.complete(Unit)
                releasePut.await()
                respondJson("""{"id":$SETTINGS_ID,"threshold_pace":$sentMps}""")
            }
            server.onJson(HttpMethod.Get, readPath, body = settings(sentMps))
            val writer = writer()

            val first = async { writer.write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI) }
            putStarted.await()
            val sent = server.requests.size

            assertEquals(ThresholdResult.Busy, writer.write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI))
            assertEquals(sent, server.requests.size)
            assertTrue(COACHED in session.writes.inFlight.value)

            releasePut.complete(Unit)
            assertIs<ThresholdResult.Success>(first.await())
            assertEquals(2, server.writes().size)
            assertEquals(1, delays.size)
            assertTrue(COACHED !in session.writes.inFlight.value)
        }

    @Test
    fun `a PUT failing every retry names the call, warns it may have landed and reads nothing back`() =
        runTest {
            server.onJson(HttpMethod.Put, putPath, HttpStatusCode.ServiceUnavailable, "{}")

            val result = assertIs<ThresholdResult.Failure>(writer().write(COACHED, SETTINGS_ID, T_PACE_SEC_PER_MI))

            assertEquals("PUT $putPath", result.call)
            assertTrue("may still have been applied" in result.message, result.message)
            assertEquals(MAX_ATTEMPTS, server.writes().size)
            assertTrue(server.requests.none { it.path == readPath }, "${server.requests}")
        }

    private companion object {
        const val OWNER = "i900031"
        const val COACHED = "i900032"
        const val SETTINGS_ID = 576_001L
        const val RIDE_SETTINGS_ID = 576_000L
        const val T_PACE_SEC_PER_MI = 589.0

        // Within the read-back tolerance, as a server rounding the stored float might return it.
        const val READ_BACK_DRIFT = 0.0004
    }
}
