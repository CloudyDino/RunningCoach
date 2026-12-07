package com.runningcoach.testing

import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.apiKeyCredential
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FetchUpstreamTest {
    @Test
    fun fetchReachesTheFakeWithTheClientsRequestShape() =
        runTest {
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
    fun otherOriginsAndTransportFaultsRejectLikeNetworkFailures() =
        runTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.script(behavior = Faults.landThenDisconnect())
            upstream.serveFetch {
                assertFailsWith<UpstreamTransportFailure> {
                    fetchUpstream("DELETE", "/athlete/$RUNNER/events/$HOLIDAY_EVENT", apiKeyCredential)
                }
                assertTrue(rejectsElsewhere().await<JsString>().toString().startsWith("TypeError"))
            }
            assertEquals(1, upstream.requests.size)
            assertEquals(null, upstream.state.events[RUNNER]?.get(HOLIDAY_EVENT))
        }
}

private fun fetchIdentity(): String = js("String(globalThis.fetch)")

private fun rejectsElsewhere(): Promise<JsString> =
    js("""fetch("https://upstream.invalid/api/v1/athlete/x").then(() => "resolved", error => error.name + ": " + error.message)""")
