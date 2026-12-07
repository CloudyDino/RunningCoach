package com.runningcoach.data

import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.OAUTH_TOKEN
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserIntervalsClientTest {
    @Test
    fun realClientUsesBrowserFetchForBasicAndBearerCredentials() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                for (credentials in listOf(ApiCredentials(API_KEY), ApiCredentials(OAUTH_TOKEN, oauth = true))) {
                    val client = IntervalsClient(engine(), credentials, IntervalsClient.BASE_URL, {}, {})
                    try {
                        assertEquals(COACH, client.getAthlete(COACH).id)
                        assertEquals(ConnectionStatus.CONNECTED, client.status.value)
                    } finally {
                        client.close()
                    }
                }
            }
            assertEquals(
                listOf(SyntheticIntervals.apiKeyCredential.authorization, SyntheticIntervals.oauthCredential.authorization),
                upstream.requests.map { it.header("Authorization") },
            )
            assertTrue(upstream.requests.all { it.header("User-Agent") != AppInfo.USER_AGENT })
        }

    @Test
    fun fetchFailuresRetryWithoutLeakingTheirDetails() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(times = 2, behavior = Faults.transportFailure("synthetic private detail"))
            val delays = mutableListOf<Long>()
            val logs = mutableListOf<String>()
            upstream.serveFetchWithClientEngine { engine ->
                val client =
                    IntervalsClient(
                        engine(),
                        ApiCredentials(API_KEY),
                        IntervalsClient.BASE_URL,
                        { delays += it },
                        { logs += it },
                    )
                try {
                    assertEquals(COACH, client.getAthlete(COACH).id)
                    assertEquals(ConnectionStatus.CONNECTED, client.status.value)
                } finally {
                    client.close()
                }
            }
            assertEquals(listOf(2_000L, 4_000L), delays)
            assertEquals(3, upstream.requests.size)
            assertFalse(logs.any { API_KEY in it || "synthetic private detail" in it })
            assertNull(transportFailure(IllegalStateException("programming error")))
        }

    @Test
    fun persistentFetchFailureEndsOffline() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(times = 5, behavior = Faults.transportFailure())
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val failure = assertFailsWith<IntervalsApiException> { client.getAthlete(COACH) }
                    assertNull(failure.status)
                    assertEquals(ConnectionStatus.OFFLINE, client.status.value)
                    assertFalse(API_KEY in failure.message.orEmpty())
                } finally {
                    client.close()
                }
            }
            assertEquals(5, upstream.requests.size)
        }

    @Test
    fun lostPostResponseNeverTriggersAutomaticReplay() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(method = "POST", route = "/athlete/$COACH/folders", behavior = Faults.landThenDisconnect())
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val failure =
                        assertFailsWith<IntervalsApiException> {
                            client.createFolder(
                                COACH,
                                FolderCreateDto(name = "Synthetic new plan", startDateLocal = "2026-12-07T00:00:00"),
                            )
                        }
                    assertTrue(failure.message.orEmpty().contains("uncertain outcome"))
                    assertTrue(failure.writeOutcomeUncertain)
                } finally {
                    client.close()
                }
            }
            assertEquals(listOf("POST"), upstream.requests.map { it.method })
            assertEquals(1, upstream.landedWrites().size)
        }

    @Test
    fun rejectedTransientPostNeverTriggersAutomaticReplay() =
        runHarnessTest {
            for (
            fault in
            listOf(
                Faults.transportFailure(),
                Faults.serverError(500),
                Faults.status(422),
                Faults.landThenCloudflare(524),
                Faults.unreadableBody(),
            )
            ) {
                val upstream = SyntheticIntervals.upstream()
                upstream.script(method = "POST", route = "/athlete/$COACH/folders", behavior = fault)
                val delays = mutableListOf<Long>()
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, { delays += it }, {})
                    try {
                        val failure =
                            assertFailsWith<IntervalsApiException> {
                                client.createFolder(
                                    COACH,
                                    FolderCreateDto(name = "Synthetic new plan", startDateLocal = "2026-12-07T00:00:00"),
                                )
                            }
                        assertTrue(failure.message.orEmpty().contains("uncertain outcome"))
                        assertTrue(failure.writeOutcomeUncertain)
                    } finally {
                        client.close()
                    }
                }
                assertEquals(listOf("POST"), upstream.requests.map { it.method })
                assertTrue(delays.isEmpty())
            }
        }

    @Test
    fun uncertainUpdatesAndDeletesAreNotAutomaticallyReplayed() =
        runHarnessTest {
            for (method in listOf("PUT", "DELETE")) {
                for (fault in listOf(Faults.landThenFail(422), Faults.landThenDisconnect(), Faults.serverError(500))) {
                    val upstream = SyntheticIntervals.upstream()
                    val route = "/athlete/$RUNNER/events/$HOLIDAY_EVENT"
                    upstream.script(method = method, route = route, behavior = fault)
                    val delays = mutableListOf<Long>()
                    upstream.serveFetchWithClientEngine { engine ->
                        val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, { delays += it }, {})
                        try {
                            val failure =
                                assertFailsWith<IntervalsApiException> {
                                    if (method == "PUT") {
                                        client.updateEvent(
                                            RUNNER,
                                            HOLIDAY_EVENT,
                                            EventUpdateDto(name = "Synthetic change", planFolderId = null, planWorkoutId = null),
                                        )
                                    } else {
                                        client.deleteEvent(RUNNER, HOLIDAY_EVENT)
                                    }
                                }
                            assertTrue(failure.writeOutcomeUncertain)
                            assertTrue(failure.message.orEmpty().contains("uncertain outcome"))
                        } finally {
                            client.close()
                        }
                    }
                    assertEquals(listOf(method), upstream.requests.map { it.method })
                    assertTrue(delays.isEmpty())
                }
            }
        }

    @Test
    fun unreadableUpdateResponseIsReportedAsUncertain() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(method = "PUT", route = "/athlete/$RUNNER/events/$HOLIDAY_EVENT", behavior = Faults.unreadableBody())
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val failure =
                        assertFailsWith<IntervalsApiException> {
                            client.updateEvent(
                                RUNNER,
                                HOLIDAY_EVENT,
                                EventUpdateDto(name = "Synthetic change", planFolderId = null, planWorkoutId = null),
                            )
                        }
                    assertTrue(failure.writeOutcomeUncertain)
                    assertEquals(200, failure.status)
                } finally {
                    client.close()
                }
            }
            assertEquals(listOf("PUT"), upstream.requests.map { it.method })
            assertEquals(1, upstream.landedWrites().size)
        }

    @Test
    fun cancellingAnInFlightRequestDoesNotRetry() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(behavior = Faults.pause(entered, release))
            val delays = mutableListOf<Long>()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, { delays += it }, {})
                try {
                    val request = async { client.getAthlete(COACH) }
                    entered.await()
                    request.cancel()
                    assertFailsWith<CancellationException> { request.await() }
                } finally {
                    release.complete(Unit)
                    client.close()
                }
            }
            assertEquals(1, upstream.requests.size)
            assertTrue(delays.isEmpty())
        }

    @Test
    fun cancelledCreateCanStillLandWithoutAnAutomaticRetry() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(method = "POST", route = "/athlete/$COACH/folders", behavior = Faults.pause(entered, release))
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val request =
                        async {
                            client.createFolder(
                                COACH,
                                FolderCreateDto(name = "Synthetic new plan", startDateLocal = "2026-12-07T00:00:00"),
                            )
                        }
                    entered.await()
                    request.cancel()
                    assertFailsWith<CancellationException> { request.await() }
                    release.complete(Unit)
                    assertTrue(eventually { upstream.landedWrites().size == 1 })
                } finally {
                    release.complete(Unit)
                    client.close()
                }
            }
            assertEquals(listOf("POST"), upstream.requests.map { it.method })
        }

    @Test
    fun oauthFormEncodingMatchesDesktopForValidUnicode() {
        assertEquals("a+b%2Bc%7E*%21%27%28%29-%C3%A9", oauthEncode("a b+c~*!'()-é"))
    }
}
