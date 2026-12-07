package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
                    val result = ThresholdWriter(session(client, anchor), null).write(RUNNER, action)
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
                    val result = ThresholdWriter(session(client, null), null).write(RUNNER, action)
                    assertEquals(AcceptResult.Stale, result)
                    assertTrue(upstream.landedWrites().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun cancelledThresholdWriteBlocksItsTargetUntilExplicitReconciliation() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(method = "PUT", behavior = Faults.pause(entered, release))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                val journal = BrowserWriteJournal(databaseName, COACH)
                val writer = ThresholdWriter(session(client, anchor), BrowserThresholdRecovery(journal))
                try {
                    val request = async { writer.write(RUNNER, action) }
                    entered.await()
                    request.cancel()
                    assertFailsWith<CancellationException> { request.await() }
                    val pending = BrowserThresholdRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER).single()
                    assertEquals(action.settingsId, pending.settingsId)

                    var retry: AcceptResult = AcceptResult.Busy
                    assertTrue(
                        eventually {
                            retry = writer.write(RUNNER, action)
                            retry != AcceptResult.Busy
                        },
                    )
                    assertIs<AcceptResult.NotWritable>(retry)
                    assertEquals(1, upstream.writes().size)

                    val other =
                        BrowserScopedWriteIntent(
                            id = "unrelated-display",
                            operation = "display",
                            resources = listOf(BrowserPreferenceResources.DISPLAY),
                            details = "synthetic",
                        )
                    assertTrue(journal.begin(other))
                    withContext(BrowserPendingWriteContext(other)) {
                        BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                            .update { it.copy(display = DisplayPrefs(theme = "DARK")) }
                    }
                    assertTrue(journal.finish(other))
                    assertEquals(1, journal.pending().size)

                    release.complete(Unit)
                    assertTrue(eventually { upstream.landedWrites().size == 1 })
                    assertIs<AcceptResult.NotWritable>(writer.write(RUNNER, action))
                    upstream.script(method = "GET", route = "/athlete/$RUNNER/sport-settings", behavior = Faults.status(403))
                    assertIs<ThresholdReconcileResult.Failure>(writer.confirmCheckedChange(RUNNER, action.settingsId))
                    assertEquals(1, journal.pending().size)
                    upstream.clearScripts()
                    val result = assertIs<ThresholdReconcileResult.Checked>(writer.confirmCheckedChange(RUNNER, action.settingsId))
                    assertTrue(result.settingsFound)
                    assertEquals(METERS_PER_MILE / action.tPaceSecPerMi, result.currentMps)
                    assertTrue(journal.pending().isEmpty())
                    assertEquals(1, upstream.writes().size)
                } finally {
                    release.complete(Unit)
                    client.close()
                }
            }
        }

    @Test
    fun unconfiguredBrowserRecoveryRefusesWrites() =
        runHarnessTest {
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    assertIs<AcceptResult.NotWritable>(ThresholdWriter(session(client, anchor)).write(RUNNER, action))
                    assertTrue(upstream.requests.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun thresholdReadsItsReservedPreferencesWhileUnrelatedWorkIsPending() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                val journal = BrowserWriteJournal(databaseName, COACH)
                val unrelated =
                    BrowserScopedWriteIntent("other", "display", listOf(BrowserPreferenceResources.DISPLAY), "synthetic")
                val conflicting =
                    BrowserScopedWriteIntent(
                        "conflict",
                        "athlete-settings",
                        listOf(BrowserPreferenceResources.athlete(RUNNER)),
                        "synthetic",
                    )
                val session =
                    object : ThresholdSession {
                        override val client = client
                        override val writes: WriteAccess = BrowserWriteCoordinator(COACH)

                        override suspend fun currentThresholdAnchor(athleteId: String): AnchorCandidate {
                            BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH).load().settings(athleteId)
                            return anchor
                        }
                    }
                try {
                    assertTrue(journal.begin(unrelated))
                    val writer = ThresholdWriter(session, BrowserThresholdRecovery(journal))
                    assertIs<AcceptResult.Success>(writer.write(RUNNER, action))
                    assertEquals(listOf(unrelated), journal.pending())
                    assertTrue(journal.begin(conflicting))
                    val requests = upstream.requests.size
                    assertIs<AcceptResult.NotWritable>(writer.write(RUNNER, action))
                    assertEquals(requests, upstream.requests.size)
                    assertTrue(journal.finish(conflicting))
                    assertTrue(journal.finish(unrelated))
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
