package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.Availability
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrowserAvailabilityServiceTest {
    private val fields =
        SpanFields(
            AvailabilityCategory.HOLIDAY,
            LocalDate(2027, 1, 15),
            LocalDate(2027, 1, 17),
            Availability.UNAVAILABLE,
            null,
            "Synthetic holiday",
            null,
        )

    @Test
    fun createReadsBackAndDoesNotDuplicateAnExistingEntry() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val session = session(client)
                    val service = AvailabilityService(session)
                    val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0))
                    assertEquals(fields.first, saved.span.first)
                    assertEquals(fields.last, saved.span.last)
                    assertEquals(SpanWriteResult.AlreadyThere, service.create(fields, RUNNER, 0))
                    assertEquals(1, upstream.landedWrites().size)
                    assertEquals(listOf("GET", "POST", "GET", "GET"), upstream.requests.map { it.method })
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun staleSelectionAndAnotherTabsLockPreventWrites() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val session = session(client)
                    val service = AvailabilityService(session)
                    assertIs<SpanWriteResult.NotWritable>(service.create(fields, RUNNER, 1))
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val anotherTab = BrowserWriteCoordinator(COACH)
                    val held =
                        async {
                            anotherTab.runOrBusy(RUNNER, false) {
                                entered.complete(Unit)
                                release.await()
                                true
                            }
                        }
                    try {
                        entered.await()
                        assertEquals(SpanWriteResult.Busy, service.create(fields, RUNNER, 0))
                    } finally {
                        release.complete(Unit)
                        assertTrue(held.await())
                    }
                    assertTrue(upstream.requests.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun rejectedResponseAfterACommittedCreateIsUnconfirmed() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.script(method = "POST", route = "/athlete/$RUNNER/events", behavior = Faults.landThenFail(422))
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val result = assertIs<SpanWriteResult.Unconfirmed>(AvailabilityService(session(client)).create(fields, RUNNER, 0))
                    assertTrue(result.message.contains("uncertain outcome"))
                    assertEquals(1, upstream.landedWrites().size)
                    assertEquals(listOf("GET", "POST"), upstream.requests.map { it.method })
                } finally {
                    client.close()
                }
            }
        }

    private fun session(client: IntervalsClient): SelectedAthleteSession =
        object : SelectedAthleteSession {
            override val client = client
            override val selectedAthleteId = MutableStateFlow(RUNNER)
            override val selectionEpoch = 0L
            override val writes: WriteAccess = BrowserWriteCoordinator(COACH)
        }
}
