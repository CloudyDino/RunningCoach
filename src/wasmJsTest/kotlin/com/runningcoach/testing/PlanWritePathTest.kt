package com.runningcoach.testing

import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * The production plan writer's browser writes through the shared write-path matrix, one scenario per test: a plan
 * replace ([PlanReplacePath]) and an Away revision through RevisionService ([AwayRevisionPath]).
 */
class PlanWritePathTest {
    private val replace = WritePathMatrix(PlanReplacePath())
    private val replaceScenarios = PlanWriteScenarios.replace()
    private val revision = WritePathMatrix(AwayRevisionPath())
    private val revisionScenarios = PlanWriteScenarios.awayRevision()

    @Test
    fun succeeds() = runHarnessTest { replace.succeeds() }

    @Test
    fun concurrentWritesInTwoTabsCannotOverlap() = runHarnessTest { replace.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun staleReviewIsRefusedWithoutWriting() = runHarnessTest { replace.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun readBackMismatchIsUncertain() = runHarnessTest { replace.readBackMismatchIsUncertain() }

    @Test
    fun everyRejectedWriteIsJudgedByWhatLanded() = runHarnessTest(10.minutes) { replace.everyRejectedWriteIsJudgedByWhatLanded() }

    @Test
    fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() =
        runHarnessTest(10.minutes) { replace.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

    @Test
    fun crashAfterCommitIsRecordedAndReconciled() = runHarnessTest(10.minutes) { replace.crashAfterCommitIsRecordedAndReconciled() }

    @Test
    fun persistenceFailureIsNeverSuccess() = runHarnessTest { replace.persistenceFailureIsNeverSuccess() }

    @Test
    fun unavailableStorageBlocksEveryWrite() = runHarnessTest { replace.unavailableStorageBlocksEveryWrite() }

    @Test
    fun corruptSafetyHistoryBlocksEveryWrite() = runHarnessTest { replace.corruptSafetyHistoryBlocksEveryWrite() }

    @Test
    fun missingSafetyHistoryBlocksEveryWrite() = runHarnessTest { replace.missingSafetyHistoryBlocksEveryWrite() }

    @Test
    fun unavailableWebLocksBlockEveryWrite() = runHarnessTest { replace.unavailableWebLocksBlockEveryWrite() }

    @Test
    fun everyInFlightRequestBlocksAFreshAttemptUntilItLands() =
        runHarnessTest(10.minutes) { replaceScenarios.everyInFlightRequestBlocksAFreshAttemptUntilItLands() }

    @Test
    fun reservesEverythingItMayTouch() = runHarnessTest { replaceScenarios.reservesEverythingItMayTouch() }

    @Test
    fun awayRevisionSucceeds() = runHarnessTest { revision.succeeds() }

    @Test
    fun awayRevisionInTwoTabsCannotOverlap() = runHarnessTest { revision.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun awayRevisionStaleReviewIsRefused() = runHarnessTest { revision.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun awayRevisionReadBackMismatchIsUncertain() = runHarnessTest { revision.readBackMismatchIsUncertain() }

    @Test
    fun awayRevisionRejectedWritesAreJudgedByWhatLanded() = runHarnessTest(10.minutes) { revision.everyRejectedWriteIsJudgedByWhatLanded() }

    @Test
    fun awayRevisionLostResponsesAreReconciledOrUncertain() =
        runHarnessTest(10.minutes) { revision.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

    @Test
    fun awayRevisionCrashAfterCommitIsReconciled() = runHarnessTest(10.minutes) { revision.crashAfterCommitIsRecordedAndReconciled() }

    @Test
    fun awayRevisionPersistenceFailureIsNeverSuccess() = runHarnessTest { revision.persistenceFailureIsNeverSuccess() }

    @Test
    fun awayRevisionUnavailableStorageBlocks() = runHarnessTest { revision.unavailableStorageBlocksEveryWrite() }

    @Test
    fun awayRevisionCorruptSafetyHistoryBlocks() = runHarnessTest { revision.corruptSafetyHistoryBlocksEveryWrite() }

    @Test
    fun awayRevisionMissingSafetyHistoryBlocks() = runHarnessTest { revision.missingSafetyHistoryBlocksEveryWrite() }

    @Test
    fun awayRevisionUnavailableWebLocksBlock() = runHarnessTest { revision.unavailableWebLocksBlockEveryWrite() }

    @Test
    fun awayRevisionInFlightRequestsBlockAFreshAttempt() =
        runHarnessTest(10.minutes) { revisionScenarios.everyInFlightRequestBlocksAFreshAttemptUntilItLands() }

    @Test
    fun awayRevisionReservesEverythingItMayTouch() = runHarnessTest { revisionScenarios.reservesEverythingItMayTouch() }
}
