package com.runningcoach.testing

import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * The write-path matrix run against [ReferenceMoveWrite]. Copy this class for each ported write service, replacing the
 * adapter; keep one `@Test` per scenario.
 */
class WritePathMatrixTest {
    private val matrix = WritePathMatrix(ReferenceMoveWrite())

    @Test
    fun succeeds() = runTest { matrix.succeeds() }

    @Test
    fun concurrentWritesInTwoTabsCannotOverlap() = runTest { matrix.concurrentWritesInTwoTabsCannotOverlap() }

    @Test
    fun lockHeldByAnotherBrowsingContextBlocksTheWrite() = runTest { matrix.lockHeldByAnotherBrowsingContextBlocksTheWrite() }

    @Test
    fun staleReviewIsRefusedWithoutWriting() = runTest { matrix.staleReviewIsRefusedWithoutWriting() }

    @Test
    fun readBackMismatchIsNotSuccess() = runTest { matrix.readBackMismatchIsNotSuccess() }

    @Test
    fun everyRejectedWriteStopsWithoutSuccess() = runTest { matrix.everyRejectedWriteStopsWithoutSuccess() }

    @Test
    fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() =
        runTest { matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain() }

    @Test
    fun persistenceFailureIsNeverSuccess() = runTest { matrix.persistenceFailureIsNeverSuccess() }

    @Test
    fun unavailableStorageBlocksEveryWrite() = runTest { matrix.unavailableStorageBlocksEveryWrite() }

    @Test
    fun corruptSafetyHistoryBlocksEveryWrite() = runTest { matrix.corruptSafetyHistoryBlocksEveryWrite() }

    @Test
    fun missingSafetyHistoryBlocksEveryWrite() = runTest { matrix.missingSafetyHistoryBlocksEveryWrite() }

    @Test
    fun unavailableWebLocksBlockEveryWrite() = runTest { matrix.unavailableWebLocksBlockEveryWrite() }

    @Test
    fun cancelledWriteReleasesItsGuards() = runTest { matrix.cancelledWriteReleasesItsGuards() }
}
