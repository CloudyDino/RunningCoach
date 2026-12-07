package com.runningcoach.testing

import kotlin.test.Test

/**
 * The write-path matrix run against [ReferenceMoveWrite]. Copy this class for each ported write service, replacing the
 * adapter; keep one `@Test` per scenario.
 */
class WritePathMatrixTest {
    private val matrix = WritePathMatrix(ReferenceMoveWrite())

    @Test
    fun succeeds() = runHarnessTest { matrix.succeeds() }

    @Test
    fun concurrentWritesInTwoTabsCannotOverlap() = runHarnessTest { matrix.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun lockHeldByAnotherBrowsingContextBlocksTheWrite() = runHarnessTest { matrix.lockHeldByAnotherBrowsingContextBlocksTheWrite() }

    @Test
    fun staleReviewIsRefusedWithoutWriting() = runHarnessTest { matrix.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun readBackMismatchIsNotSuccess() = runHarnessTest { matrix.readBackMismatchIsNotSuccess() }

    @Test
    fun everyRejectedWriteStopsWithoutSuccess() = runHarnessTest { matrix.everyRejectedWriteStopsWithoutSuccess() }

    @Test
    fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() =
        runHarnessTest { matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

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
