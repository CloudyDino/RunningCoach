package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrowserThresholdWriterTest {
    private val anchor = AnchorCandidate(AnchorSource.MANUAL, LocalDate(2026, 12, 1), 10_000.0, 2_500.0, null)
    private val action = SuggestionAction.WriteThreshold(RUN_SETTINGS + 1, 400.0, anchor, METERS_PER_MILE / 4.0)

    @Test
    fun thresholdChangeIsReadBackThroughBrowserClient() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val result = ThresholdWriter(session(client, anchor)).write(RUNNER, action)
                    assertIs<AcceptResult.Success>(result)
                    assertEquals(listOf("GET", "PUT", "GET"), upstream.requests.map { it.method })
                    assertEquals(1, upstream.landedWrites().size)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun changedAnchorRefusesTheThresholdWrite() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val result = ThresholdWriter(session(client, null)).write(RUNNER, action)
                    assertEquals(AcceptResult.Stale, result)
                    assertTrue(upstream.landedWrites().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    private fun session(
        client: IntervalsClient,
        anchor: AnchorCandidate?,
    ): ThresholdSession =
        object : ThresholdSession {
            override val client = client
            override val writes: WriteAccess = BrowserWriteCoordinator(COACH)

            override suspend fun currentThresholdAnchor(athleteId: String): AnchorCandidate? = anchor
        }
}
