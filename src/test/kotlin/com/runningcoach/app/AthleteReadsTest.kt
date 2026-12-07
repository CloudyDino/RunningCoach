package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class AthleteReadsTest {
    @Test
    fun `reads selected athlete and owner library without writes`() =
        runTest {
            val server = FakeIntervalsServer()
            val athlete = "/athlete/runner"
            server.onJson(HttpMethod.Get, athlete, body = """{"id":"runner"}""")
            server.onJson(HttpMethod.Get, "$athlete/training-plan", body = """{"timezone":"Pacific/Auckland"}""")
            server.onJson(
                HttpMethod.Get,
                "$athlete/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run"}]""",
            )
            server.onJson(HttpMethod.Get, "$athlete/activities/a1", body = """[{"id":"a1","icu_intervals":[]}]""")
            server.onJson(HttpMethod.Get, "$athlete/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "$athlete/events", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/coach/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/coach/workouts", body = "[]")
            val client = testClient(server)
            try {
                val reads =
                    AthleteReads(client, "coach", listOf("coach", "runner"), {
                        Instant.parse("2027-03-04T05:30:00Z")
                    }, { TimeZone.of("America/Chicago") })
                reads.select("runner")
                val from = LocalDate(2027, 2, 1)
                val to = LocalDate(2027, 3, 3)
                assertEquals("runner", reads.athlete().id)
                assertEquals(LocalDate(2027, 3, 4), reads.today(reads.trainingPlan()))
                assertEquals(listOf("a1"), reads.activities(from, to, setOf("a1")).map { it.id })
                reads.wellness(from, to)
                reads.eventsOverlapping(from, to)
                reads.ownerFolders()
                reads.folderWorkouts(42)
                assertEquals("2026-02-01", server.requests.single { it.path == "$athlete/events" }.query["oldest"])
                assertTrue(server.requests.any { it.path == "/athlete/coach/workouts" && it.query["folderId"] == "42" })
                assertTrue(server.writes().isEmpty())
                reads.setCoached(emptyList())
                assertEquals("coach", reads.selectedAthleteId.value)
                assertEquals(2L, reads.selectionEpoch)
            } finally {
                client.close()
            }
        }

    @Test
    fun `read failures are not presented as empty results`() =
        runTest {
            val client = testClient(FakeIntervalsServer())
            try {
                val reads = AthleteReads(client, "coach", listOf("coach"), { Instant.parse("2027-03-04T05:30:00Z") }, { TimeZone.UTC })
                assertFailsWith<IntervalsApiException> { reads.ownerFolders() }
            } finally {
                client.close()
            }
        }
}
