package com.runningcoach.testing

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.apiKeyCredential
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.await
import kotlinx.coroutines.withTimeout
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FetchUpstreamTest {
    @Test
    fun fetchReachesTheFakeWithTheClientsRequestShape() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            val before = fetchIdentity()
            upstream.serveFetch {
                assertEquals(200, fetchUpstream("GET", "/athlete/$RUNNER", apiKeyCredential).status)
                val put = fetchUpstream("PUT", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", apiKeyCredential, """{"name":"Via fetch"}""")
                assertEquals(200, put.status)
            }
            assertEquals(before, fetchIdentity())
            assertEquals("Via fetch", upstream.state.event(RUNNER, HOLIDAY_EVENT).name)
            val write = upstream.writes().single()
            assertEquals(apiKeyCredential.authorization, write.header("Authorization"))
            assertEquals("application/json", write.header("Content-Type"))
        }

    @Test
    fun otherOriginsAreRefusedWithoutCallingTheRealFetch() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(behavior = Faults.landThenDisconnect())
            val previous = installSentinelFetch()
            try {
                upstream.serveFetch {
                    assertFailsWith<UpstreamTransportFailure> {
                        fetchUpstream("DELETE", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", apiKeyCredential)
                    }
                    val refused = rejectsElsewhere().await<JsString>().toString()
                    assertEquals("TypeError: Fake upstream refuses https://upstream.invalid", refused)
                }
                assertEquals(0, sentinelCalls())
            } finally {
                restoreFetch(previous)
            }
            assertEquals(1, upstream.requests.size)
            assertNull(upstream.state.events[RUNNER]?.get(HOLIDAY_EVENT))
        }

    @Test
    fun browserEngineNeverFallsBackToTheOriginalFetch() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            val previous = installSentinelFetch()
            try {
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials("synthetic"), "https://upstream.invalid/api/v1", {}, {})
                    try {
                        assertFailsWith<IntervalsApiException> { client.getAthlete(RUNNER) }
                    } finally {
                        client.close()
                    }
                }
                assertEquals(0, sentinelCalls())
                assertEquals(0, upstream.requests.size)
            } finally {
                restoreFetch(previous)
            }
        }

    @Test
    fun onlyCorsSafelistedAndExposedHeadersAreReadable() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(times = 2, behavior = Faults.rateLimited(9))
            val hidden = upstream.serveFetch { fetchUpstream("GET", "/athlete/$RUNNER", apiKeyCredential) }
            val exposed = upstream.serveFetch(setOf("Retry-After")) { fetchUpstream("GET", "/athlete/$RUNNER", apiKeyCredential) }
            assertEquals(429, hidden.status)
            assertNull(hidden.headers["retry-after"])
            assertEquals("application/json", hidden.headers["content-type"])
            assertEquals("9", exposed.headers["retry-after"])
        }

    @Test
    fun harnessTestsUseRealTimeSoTimeoutsDoNotFireDuringBrowserWork() =
        runHarnessTest {
            withTimeout(30_000) {
                withWriteHarness {
                    seedPreferences(AppPreferences(ownerAthleteId = COACH))
                    repeat(5) {
                        assertEquals(200, fetchUpstream("GET", "/athlete/$RUNNER", apiKeyCredential).status)
                        assertEquals(COACH, storedPreferences()?.ownerAthleteId)
                    }
                }
            }
        }
}

private fun fetchIdentity(): String = js("String(globalThis.fetch)")

private fun rejectsElsewhere(): Promise<JsString> =
    js("""fetch("https://upstream.invalid/api/v1/athlete/x").then(() => "resolved", error => error.name + ": " + error.message)""")

private fun installSentinelFetch(): JsAny? =
    js(
        """
        (() => {
            const previous = globalThis.fetch;
            globalThis.__sentinelFetchCalls = 0;
            globalThis.fetch = () => { globalThis.__sentinelFetchCalls++; return Promise.reject(new Error("real fetch called")); };
            return previous === undefined ? null : previous;
        })()
        """,
    )

private fun sentinelCalls(): Int = js("globalThis.__sentinelFetchCalls")

private fun restoreFetch(previous: JsAny?): Unit =
    js("{ globalThis.fetch = previous === null ? undefined : previous; delete globalThis.__sentinelFetchCalls; }")
