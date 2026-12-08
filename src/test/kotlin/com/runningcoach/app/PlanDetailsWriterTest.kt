package com.runningcoach.app

import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlanDetailsWriterTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val record = PlanRecord(42, "owner", "runner", "DANIELS", goalTimeSec = 3300)
    private var folder =
        IntervalsJson
            .parseToJsonElement(
                """{"id":42,"athlete_id":"owner","name":"Plan","description":"Personal notes","future":{"setting":true}}""",
            ).jsonObject

    private fun writer(): Pair<PlanDetailsWriter, AthleteSession> {
        val services =
            AppServices(
                { server.engine },
                InMemorySecretStore(),
                PreferencesStore(dir.resolve("prefs.json")),
                Clock.systemUTC(),
                {},
                {},
            )
        val session = AthleteSession(testClient(server), "owner", listOf("owner", "runner"), services)
        return PlanDetailsWriter(session, null) to session
    }

    @Test
    fun `goal write sends only id name and description and verifies every field`() =
        runTest {
            server.on(HttpMethod.Get, "/athlete/owner/folders") { respondJson("[$folder]") }
            server.on(HttpMethod.Put, "/athlete/owner/folders/42") { request ->
                folder = JsonObject(folder + IntervalsJson.parseToJsonElement(request.bodyText()).jsonObject)
                respondJson(folder.toString())
            }
            val (writer) = writer()

            assertEquals(PlanDetailsWriteResult.Verified, writer.updateGoal(record))
            val sent = IntervalsJson.parseToJsonElement(server.writes().single().body).jsonObject
            assertEquals(JsonPrimitive("Plan"), sent["name"])
            assertEquals(setOf("id", "name", "description"), sent.keys)
            val description = (sent["description"] as JsonPrimitive).content
            assertTrue(description.startsWith("Personal notes\n"))
            assertEquals(
                3300,
                assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "owner", "runner", 42)).record.goalTimeSec,
            )
            assertEquals(listOf("GET", "PUT", "GET"), server.requests.map { it.method })
        }

    @Test
    fun `missing ownership and duplicate folder ids refuse to write`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/owner/folders", body = """[{"id":42,"name":"Plan"}]""")
            server.onJson(HttpMethod.Get, "/athlete/owner/folders", body = "[$folder,$folder]")
            val (writer) = writer()
            assertIs<PlanDetailsWriteResult.Refused>(writer.updateGoal(record))
            assertIs<PlanDetailsWriteResult.Refused>(writer.updateGoal(record))
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `readback field changes and failed put remain uncertain without replay`() =
        runTest {
            server.on(HttpMethod.Get, "/athlete/owner/folders") { respondJson("[$folder]") }
            server.on(HttpMethod.Put, "/athlete/owner/folders/42") { request ->
                val sent = IntervalsJson.parseToJsonElement(request.bodyText()).jsonObject
                folder = JsonObject(folder + sent + ("future" to JsonPrimitive("Changed remotely")))
                respondJson(folder.toString())
            }
            server.onJson(HttpMethod.Put, "/athlete/owner/folders/42", HttpStatusCode.BadGateway, "{}")
            val (writer) = writer()

            assertIs<PlanDetailsWriteResult.Uncertain>(writer.updateGoal(record))
            assertIs<PlanDetailsWriteResult.Uncertain>(writer.updateGoal(record.copy(goalTimeSec = 3400)))
            assertEquals(2, server.writes().size)
        }

    @Test
    fun `a missing folder name refuses to send`() =
        runTest {
            folder = JsonObject(folder - "name")
            server.on(HttpMethod.Get, "/athlete/owner/folders") { respondJson("[$folder]") }
            val (writer) = writer()
            assertIs<PlanDetailsWriteResult.Refused>(writer.updateGoal(record))
            assertTrue(server.writes().isEmpty())
        }

    @Test
    fun `setup refuses an existing block and write gate refuses busy`() =
        runTest {
            folder =
                JsonObject(
                    folder + ("description" to JsonPrimitive(PlanDetailsBlock.descriptionFor(record, "Personal notes"))),
                )
            server.on(HttpMethod.Get, "/athlete/owner/folders") { respondJson("[$folder]") }
            val (writer, session) = writer()
            assertIs<PlanDetailsWriteResult.Refused>(writer.setup(record))
            val busy = session.writes.runOrBusy("runner", false) { writer.updateGoal(record) == PlanDetailsWriteResult.Busy }
            assertTrue(busy)
            assertTrue(server.writes().isEmpty())
        }
}
