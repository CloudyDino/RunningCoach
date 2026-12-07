package com.runningcoach.testing

import com.runningcoach.data.AppPreferences
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.apiKeyCredential
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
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

    @Test
    fun virtualTimeFiresTimeoutsWhileWaitingOnBrowserWork() =
        runTest {
            // The hazard runHarnessTest avoids: virtual time skips 30 s while a real macrotask is pending.
            assertFailsWith<TimeoutCancellationException> { withTimeout(30_000) { nextMacrotask().await<JsAny?>() } }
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

private fun nextMacrotask(): Promise<JsAny?> = js("new Promise(resolve => setTimeout(() => resolve(null), 10))")
