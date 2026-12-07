package com.runningcoach.testing

import kotlin.test.Test

/**
 * The write-path matrix run against [ReferenceSwapWrite]. Copy this class for each ported write service, replacing the
 * adapter; keep one `@Test` per scenario. The separate-document lock scenario is in [BrowserOnlyWritePathTest].
 */
class WritePathMatrixTest {
    private val matrix = WritePathMatrix(ReferenceSwapWrite())

    @Test
    fun succeeds() = runHarnessTest { matrix.succeeds() }

    @Test
    fun concurrentWritesInTwoTabsCannotOverlap() = runHarnessTest { matrix.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun staleReviewIsRefusedWithoutWriting() = runHarnessTest { matrix.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun readBackMismatchIsUncertain() = runHarnessTest { matrix.readBackMismatchIsUncertain() }

    @Test
    fun everyRejectedWriteIsJudgedByWhatLanded() = runHarnessTest { matrix.everyRejectedWriteIsJudgedByWhatLanded() }

    @Test
    fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() =
        runHarnessTest { matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

    @Test
    fun crashAfterCommitIsRecordedAndReconciled() = runHarnessTest { matrix.crashAfterCommitIsRecordedAndReconciled() }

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
    fun cancelledWriteReleasesItsGuards() = runHarnessTest { matrix.cancelledWriteReleasesItsGuards() }
}
