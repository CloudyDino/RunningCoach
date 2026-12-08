package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DesktopPreferencesAccess
import com.runningcoach.data.IntervalsClient.Companion.MAX_ATTEMPTS
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ThresholdWriterTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val delays = mutableListOf<Long>()
    private val today = PlanFixtures.TODAY
    private val raceDay = today.minusDays(RACE_DAYS_AGO)
    private val prefs by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    /** What a 9:49/mi T pace is sent as, in m/s. */
    private val sentMps = METERS_PER_MILE / T_PACE_SEC_PER_MI

    private val putPath = "/athlete/$COACHED/sport-settings/$SETTINGS_ID"
    private val readPath = "/athlete/$COACHED/sport-settings"

    /** The coached athlete's Run threshold pace in m/s as intervals.icu holds it; each answered PUT sets it. */
    private var runPaceMps = OLD_THRESHOLD_MPS

    /** The card's write as the analysis built it: the 5K race 10 days ago as anchor, against the old setting. */
    private val write =
        SuggestionAction.WriteThreshold(
            SETTINGS_ID,
            T_PACE_SEC_PER_MI,
            AnchorCandidate(AnchorSource.RACE, raceDay.toKotlinLocalDate(), RACE_M, RACE_SEC, RACE_ID),
            METERS_PER_MILE / OLD_THRESHOLD_MPS,
        )

    private lateinit var session: AthleteSession

    /** A writer for a session with the coached athlete selected on [day], whose settings the write targets. */
    private fun writer(
        day: LocalDate = today,
        preferences: PreferencesAccess = DesktopPreferencesAccess(prefs, Dispatchers.IO),
    ): ThresholdWriter {
        val clock = Clock.fixed(day.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), prefs, clock, {}, {}, Dispatchers.IO, preferences = preferences)
        session = AthleteSession(testClient(server, delays = delays), OWNER, listOf(OWNER, COACHED), services)
        session.select(COACHED)
        return ThresholdWriter(session)
    }

    /** A Ride record first, then the shared Run record [runId] holding [runPaceMps], as `GET /sport-settings` lists them. */
    private fun settings(runId: Long = SETTINGS_ID) =
        """[{"id":$RIDE_SETTINGS_ID,"types":["Ride","VirtualRide"],"threshold_pace":null},""" +
            """{"id":$runId,"types":["Run","TrailRun","VirtualRun"],"threshold_pace":$runPaceMps}]"""

    /** The coached athlete's reads the write checks the card against: its plan's timezone, the race and its settings. */
    private fun athleteReads() {
        server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$COACHED/activities",
            body =
                """[{"id":"$TEMPO_ID","start_date_local":"${today.minusDays(3)}T07:00:00","type":"Run","distance":$RACE_M,""" +
                    """"moving_time":${TEMPO_SEC.toInt()},"elapsed_time":${TEMPO_SEC.toInt()},"name":"Tempo"},""" +
                    """{"id":"$RACE_ID","start_date_local":"${raceDay}T09:00:00","type":"Run","distance":$RACE_M,""" +
                    """"moving_time":${RACE_SEC.toInt()},"elapsed_time":${RACE_SEC.toInt()},"race":true,"name":"Parkrun"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$COACHED/activities/.+", body = """[{"id":"$RACE_ID","icu_intervals":[]}]""")
        server.on(HttpMethod.Get, readPath) { respondJson(settings()) }
    }

    /** A PUT that stores the threshold pace it was sent, as intervals.icu does, with [stored] in place of it when given. */
    private fun putStores(stored: Double? = null) =
        server.on(HttpMethod.Put, putPath) { request ->
            runPaceMps = stored ?: sentThresholdPace(request.bodyText())
            respondJson("""{"id":$SETTINGS_ID,"threshold_pace":$runPaceMps}""")
        }

    private fun sentThresholdPace(body: String) =
        Json
            .parseToJsonElement(body)
            .jsonObject
            .getValue("threshold_pace")
            .jsonPrimitive.double

    private fun afterFirstPut() = server.requests.dropWhile { it.method != "PUT" }

    @Test
    fun `missing safety history stops the threshold write before the PUT`() =
        runTest {
            athleteReads()
            val unavailable =
                object : PreferencesAccess {
                    override suspend fun load(): AppPreferences = throw PreferencesAccessException("safety history is missing")

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = error("unexpected update")
                }
            val writer = writer(preferences = unavailable)
            val failure = assertIs<AcceptResult.Failure>(writer.write(COACHED, write))
            assertEquals(PREFERENCES_CALL, failure.failedCall)
            assertTrue("safety history is missing" in failure.message)
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `§0d AC 89 AC 90 one PUT with only threshold_pace in m per s and HR zones kept, after the checks and before a GET read-back`() =
        runTest {
            athleteReads()
            putStores(sentMps + READ_BACK_DRIFT)

            val result = assertIs<AcceptResult.Success>(writer().write(COACHED, write))

            assertEquals(listOf(WrittenObject(WrittenObject.SPORT_SETTINGS, "$SETTINGS_ID")), result.written)
            assertEquals(listOf(CheckStatus.PASS), result.report.checks.map { it.status })
            assertEquals(
                ThresholdWriter.READ_BACK_CHECK,
                result.report.checks
                    .single()
                    .name,
            )
            // The checks read the record and the anchor first; nothing but the one PUT and its read-back follows them.
            assertEquals("GET" to readPath, server.requests.first().let { it.method to it.path })
            assertEquals(listOf("PUT" to putPath, "GET" to readPath), afterFirstPut().map { it.method to it.path })
            assertTrue(server.requests.all { it.path.startsWith("/athlete/$COACHED") }, "${server.requests}")
            val put = server.writes().single()
            assertEquals(mapOf("recalcHrZones" to "false"), put.query)
            val body = Json.parseToJsonElement(put.body).jsonObject
            assertEquals(setOf("threshold_pace"), body.keys)
            assertEquals(METERS_PER_MILE / T_PACE_SEC_PER_MI, sentThresholdPace(put.body), 0.001)
        }

    @Test
    fun `§0d AC 90 a read-back that differs from the sent value, or has no such record, is written but fails verification`() =
        runTest {
            athleteReads()
            putStores(sentMps + 2 * ThresholdWriter.READ_BACK_TOLERANCE_MPS)
            val writer = writer()

            val differs = assertIs<AcceptResult.VerificationFailed>(writer.write(COACHED, write))

            assertEquals(listOf(ThresholdWriter.READ_BACK_CHECK), differs.failingChecks)
            assertEquals(listOf(WrittenObject(WrittenObject.SPORT_SETTINGS, "$SETTINGS_ID")), differs.written)
            val detail =
                differs.report.checks
                    .single()
                    .detail
            assertTrue("reads back 2.734 m/s" in detail, detail)

            // The record is gone once the PUT has answered; the card was otherwise still current.
            runPaceMps = OLD_THRESHOLD_MPS
            server.on(HttpMethod.Get, readPath) {
                respondJson(
                    if (server.writes().size <
                        2
                    ) {
                        settings()
                    } else {
                        """[{"id":$RIDE_SETTINGS_ID,"types":["Ride"],"threshold_pace":$sentMps}]"""
                    },
                )
            }
            val missing = assertIs<AcceptResult.VerificationFailed>(writer.write(COACHED, write))
            assertTrue(
                "reads back no threshold pace" in
                    missing.report.checks
                        .single()
                        .detail,
                "${missing.report}",
            )
        }

    @Test
    fun `§0d AC 92 a 503 then 200 succeeds through the write retry, and the athlete's lock makes a second write Busy`() =
        runTest {
            athleteReads()
            val putStarted = CompletableDeferred<Unit>()
            val releasePut = CompletableDeferred<Unit>()
            server.onJson(HttpMethod.Put, putPath, HttpStatusCode.ServiceUnavailable, "{}")
            server.on(HttpMethod.Put, putPath) {
                putStarted.complete(Unit)
                releasePut.await()
                runPaceMps = sentMps
                respondJson("""{"id":$SETTINGS_ID,"threshold_pace":$sentMps}""")
            }
            val writer = writer()

            val first = async { writer.write(COACHED, write) }
            putStarted.await()
            val sent = server.requests.size

            assertEquals(AcceptResult.Busy, writer.write(COACHED, write))
            assertEquals(sent, server.requests.size)
            assertTrue(COACHED in session.writes.inFlight.value)

            releasePut.complete(Unit)
            assertIs<AcceptResult.Success>(first.await())
            assertEquals(2, server.writes().size)
            assertEquals(1, delays.size)
            assertTrue(COACHED !in session.writes.inFlight.value)
        }

    @Test
    fun `a PUT failing every retry names the call, warns it may have landed and reads nothing back`() =
        runTest {
            athleteReads()
            server.onJson(HttpMethod.Put, putPath, HttpStatusCode.ServiceUnavailable, "{}")

            val result = assertIs<AcceptResult.Failure>(writer().write(COACHED, write))

            assertEquals("PUT $putPath", result.failedCall)
            assertTrue("may still have been applied" in result.message, result.message)
            assertEquals(emptyList(), result.written)
            assertEquals(listOf(WrittenObject(WrittenObject.SPORT_SETTINGS, "$SETTINGS_ID")), result.uncertain)
            assertEquals(MAX_ATTEMPTS, server.writes().size)
            assertTrue(afterFirstPut().all { it.method == "PUT" }, "${server.requests}")
        }

    @Test
    fun `a PUT answering 2xx with an unreadable body is checked by the read-back like any other`() =
        runTest {
            athleteReads()
            server.on(HttpMethod.Put, putPath) { request ->
                runPaceMps = sentThresholdPace(request.bodyText())
                respondJson("not json")
            }

            assertIs<AcceptResult.Success>(writer().write(COACHED, write))
            assertEquals(listOf("PUT" to putPath, "GET" to readPath), afterFirstPut().map { it.method to it.path })
        }

    @Test
    fun `a read-back GET failing after the PUT landed is a failure naming the read, with the setting reported written`() =
        runTest {
            athleteReads()
            putStores()
            server.on(HttpMethod.Get, readPath) {
                if (server.writes().isEmpty()) respondJson(settings()) else respondJson("{}", HttpStatusCode.ServiceUnavailable)
            }

            val result = assertIs<AcceptResult.Failure>(writer().write(COACHED, write))

            assertEquals("GET $readPath", result.failedCall)
            assertTrue("was sent, but" in result.message, result.message)
            assertEquals(listOf(WrittenObject(WrittenObject.SPORT_SETTINGS, "$SETTINGS_ID")), result.written)
            assertEquals(1, server.writes().size)
            assertEquals(MAX_ATTEMPTS, afterFirstPut().count { it.method == "GET" && it.path == readPath })
        }

    @Test
    fun `a card whose setting changed since the analysis, or whose Run record is another, is out of date and sends nothing`() =
        runTest {
            athleteReads()
            val writer = writer()

            runPaceMps = OLD_THRESHOLD_MPS + 0.1
            assertEquals(AcceptResult.Stale, writer.write(COACHED, write))
            runPaceMps = OLD_THRESHOLD_MPS
            assertEquals(AcceptResult.Stale, writer.write(COACHED, write.copy(settingsId = RIDE_SETTINGS_ID)))
            assertEquals(AcceptResult.Stale, writer.write(COACHED, write.copy(settingSecPerMi = null)))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a card whose anchor was unmarked, displaced by a faster hand-entered result or aged out is out of date and sends nothing`() =
        runTest {
            athleteReads()
            // The faster tempo run was a marked hard effort, and the anchor, when the card was analysed; it is unmarked now.
            val tempo = AnchorCandidate(AnchorSource.HARD_EFFORT, today.minusDays(3).toKotlinLocalDate(), RACE_M, TEMPO_SEC, TEMPO_ID)
            val hardEffort = write.copy(anchor = tempo)
            assertEquals(AcceptResult.Stale, writer().write(COACHED, hardEffort))

            // A faster 5K entered by hand since becomes the default anchor, which may never write the setting.
            prefs.update {
                val faster = ManualRaceRecord(today.minusDays(2).toString(), RACE_M, RACE_SEC - 60)
                it.copy(athletes = mapOf(COACHED to AthleteSettings(manualRaceResults = listOf(faster))))
            }
            assertEquals(AcceptResult.Stale, writer().write(COACHED, write))
            prefs.update { it.copy(athletes = emptyMap()) }

            // Confirmed the day after the race left the lookback window.
            val pastWindow = raceDay.plusWeeks(LOOKBACK_WEEKS.toLong()).plusDays(1)
            assertEquals(AcceptResult.Stale, writer(pastWindow).write(COACHED, write))

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            // The same card is still current on the analysis day.
            putStores()
            assertIs<AcceptResult.Success>(writer().write(COACHED, write))
        }

    private companion object {
        const val OWNER = "i900031"
        const val COACHED = "i900032"
        const val SETTINGS_ID = 576_001L
        const val RIDE_SETTINGS_ID = 576_000L
        const val T_PACE_SEC_PER_MI = 589.0
        const val RACE_ID = "r1"
        const val RACE_DAYS_AGO = 10L
        const val RACE_M = 5000.0
        const val RACE_SEC = 1200.0
        const val TEMPO_ID = "t1"
        const val TEMPO_SEC = 1170.0

        // 10:44/mi, the setting the card was analysed against.
        const val OLD_THRESHOLD_MPS = 2.5

        // Within the read-back tolerance, as a server rounding the stored float might return it.
        const val READ_BACK_DRIFT = 0.0004
    }
}
