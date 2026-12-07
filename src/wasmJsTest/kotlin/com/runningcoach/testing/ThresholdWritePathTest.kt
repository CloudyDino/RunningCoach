package com.runningcoach.testing

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.BrowserThresholdRecovery
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.ThresholdSession
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.WriteAccess
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThresholdWritePathTest {
    @Test
    fun thresholdChangesPassTheWritePathFaultMatrix() =
        runHarnessTest {
            val matrix = WritePathMatrix(ThresholdWritePath())
            matrix.succeeds()
            matrix.concurrentWritesInTwoTabsCannotOverlap()
            matrix.staleReviewIsRefusedWithoutWriting()
            matrix.readBackMismatchIsUncertain()
            matrix.everyRejectedWriteIsJudgedByWhatLanded()
            matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain()
            matrix.crashAfterCommitIsRecordedAndReconciled()
            matrix.persistenceFailureIsNeverSuccess()
            matrix.unavailableStorageBlocksEveryWrite()
            matrix.corruptSafetyHistoryBlocksEveryWrite()
            matrix.missingSafetyHistoryBlocksEveryWrite()
            matrix.unavailableWebLocksBlockEveryWrite()
        }
}

internal class ThresholdWritePath : WritePathUnderTest<SuggestionAction.WriteThreshold> {
    override val athleteId: String = RUNNER
    private val anchor = AnchorCandidate(AnchorSource.RACE, TODAY, 10_000.0, 2_500.0, "synthetic-race")
    private val reviewed = SuggestionAction.WriteThreshold(RUN_SETTINGS + 1, 450.0, anchor, METERS_PER_MILE / 4.0)

    override suspend fun seed(harness: WriteHarness) {
        harness.seedPreferences(AppPreferences(ownerAthleteId = COACH))
    }

    override suspend fun review(tab: HarnessTab): SuggestionAction.WriteThreshold = reviewed

    override suspend fun write(
        tab: HarnessTab,
        reviewed: SuggestionAction.WriteThreshold,
    ): WriteOutcome {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            val session =
                object : ThresholdSession {
                    override val client = client
                    override val writes: WriteAccess = BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)

                    override suspend fun currentThresholdAnchor(athleteId: String) = anchor
                }
            val recovery = BrowserThresholdRecovery(BrowserWriteJournal(tab.harness.databaseName, COACH))
            when (val result = ThresholdWriter(session, recovery).write(RUNNER, reviewed)) {
                is AcceptResult.Success -> WriteOutcome.SUCCEEDED
                is AcceptResult.VerificationFailed -> if (result.warning != null) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
                is AcceptResult.Failure -> if (result.uncertain.isNotEmpty()) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
                is AcceptResult.NotWritable -> WriteOutcome.BLOCKED
                AcceptResult.Busy -> WriteOutcome.BUSY
                AcceptResult.Stale -> WriteOutcome.STALE
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            WriteOutcome.BLOCKED
        } finally {
            client.close()
        }
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: SuggestionAction.WriteThreshold,
    ): UpstreamState =
        state.copy(
            sportSettings =
                state.sportSettings +
                    (RUNNER to state.sportSettings.getValue(RUNNER).map { it.copy(thresholdPace = 3.0) }),
        )

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: SuggestionAction.WriteThreshold,
    ) {
        val pace =
            requireNotNull(
                harness.upstream.state.sportSettings
                    .getValue(RUNNER)
                    .single()
                    .thresholdPace,
            )
        assertTrue(kotlin.math.abs(pace - METERS_PER_MILE / reviewed.tPaceSecPerMi) < ThresholdWriter.READ_BACK_TOLERANCE_MPS)
        assertTrue(BrowserWriteJournal(harness.databaseName, COACH).pending().isEmpty())
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: SuggestionAction.WriteThreshold,
    ) {
        assertEquals(1, BrowserThresholdRecovery(BrowserWriteJournal(harness.databaseName, COACH)).pending(RUNNER).size)
    }
}
