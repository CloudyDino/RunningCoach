package com.runningcoach.testing

import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The production plan writer's browser replace through the shared write-path matrix, one scenario per test. */
class PlanWritePathTest {
    private val matrix = WritePathMatrix(PlanReplacePath())
    private val scenarios = PlanWriteScenarios.replace()
    private val revision = WritePathMatrix(AwayRevisionPath())
    private val revisionScenarios = PlanWriteScenarios.awayRevision()

    @Test
    fun succeeds() = runHarnessTest { matrix.succeeds() }

    @Test
    fun concurrentWritesInTwoTabsCannotOverlap() = runHarnessTest { matrix.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun staleReviewIsRefusedWithoutWriting() = runHarnessTest { matrix.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun readBackMismatchIsUncertain() = runHarnessTest { matrix.readBackMismatchIsUncertain() }

    @Test
    fun everyRejectedWriteIsJudgedByWhatLanded() = runHarnessTest(10.minutes) { matrix.everyRejectedWriteIsJudgedByWhatLanded() }

    @Test
    fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() =
        runHarnessTest(10.minutes) { matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

    @Test
    fun crashAfterCommitIsRecordedAndReconciled() = runHarnessTest(10.minutes) { matrix.crashAfterCommitIsRecordedAndReconciled() }

    @Test
    fun persistenceFailureIsNeverSuccess() = runHarnessTest { matrix.persistenceFailureIsNeverSuccess() }

    @Test
    fun unavailableStorageBlocksEveryWrite() = runHarnessTest { matrix.unavailableStorageBlocksEveryWrite() }

    @Test
    fun corruptSafetyHistoryBlocksEveryWrite() = runHarnessTest { matrix.corruptSafetyHistoryBlocksEveryWrite() }

    @Test
    fun missingSafetyHistoryBlocksEveryWrite() = runHarnessTest { matrix.missingSafetyHistoryBlocksEveryWrite() }

    @Test
    fun unavailableWebLocksBlockEveryWrite() = runHarnessTest { matrix.unavailableWebLocksBlockEveryWrite() }

    @Test
    fun everyInFlightRequestBlocksAFreshAttemptUntilItLands() =
        runHarnessTest(10.minutes) { scenarios.everyInFlightRequestBlocksAFreshAttemptUntilItLands() }

    @Test
    fun reservesEverythingItMayTouch() = runHarnessTest { scenarios.reservesEverythingItMayTouch() }

    @Test
    fun awayRevisionSucceedsAndRefusesAStaleReview() =
        runHarnessTest {
            revision.succeeds()
            revision.concurrentWritesInTwoTabsCannotOverlap()
            revision.staleReviewIsRefusedWithoutWriting()
            revision.readBackMismatchIsUncertain()
        }

    @Test
    fun awayRevisionIsJudgedByWhatLanded() =
        runHarnessTest(10.minutes) {
            revision.everyRejectedWriteIsJudgedByWhatLanded()
            revision.everyLandedWriteWithALostResponseIsReconciledOrUncertain()
        }

    @Test
    fun awayRevisionRecoversFromACrash() =
        runHarnessTest(10.minutes) {
            revision.crashAfterCommitIsRecordedAndReconciled()
            revisionScenarios.everyInFlightRequestBlocksAFreshAttemptUntilItLands()
            revisionScenarios.reservesEverythingItMayTouch()
        }

    @Test
    fun awayRevisionIsBlockedWithoutSafeStorage() =
        runHarnessTest {
            revision.persistenceFailureIsNeverSuccess()
            revision.unavailableStorageBlocksEveryWrite()
            revision.corruptSafetyHistoryBlocksEveryWrite()
            revision.unavailableWebLocksBlockEveryWrite()
        }
}
