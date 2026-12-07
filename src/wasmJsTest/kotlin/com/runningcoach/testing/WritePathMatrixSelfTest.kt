package com.runningcoach.testing

import com.runningcoach.testing.ReferenceSwapWrite.Unsafe
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Negative self-tests: each deliberately unsafe variant of [ReferenceSwapWrite] must fail the matrix scenario meant to
 * catch it, so a green matrix means something.
 */
class WritePathMatrixSelfTest {
    private fun matrix(unsafe: Unsafe) = WritePathMatrix(ReferenceSwapWrite(unsafe))

    private suspend fun catches(block: suspend () -> Unit) {
        assertFailsWith<AssertionError> { block() }
    }

    @Test
    fun noStaleCheck() = runHarnessTest { catches { matrix(Unsafe.NO_STALE_CHECK).staleReviewIsRefusedWithoutWriting() } }

    @Test
    fun inTabLockOnly() =
        runHarnessTest {
            catches { matrix(Unsafe.IN_TAB_LOCK_ONLY).concurrentWritesInTwoTabsCannotOverlap() }
            catches { matrix(Unsafe.IN_TAB_LOCK_ONLY).unavailableWebLocksBlockEveryWrite() }
        }

    @Test
    fun noReadBack() = runHarnessTest { catches { matrix(Unsafe.NO_READ_BACK).readBackMismatchIsUncertain() } }

    @Test
    fun throwsOnReadBackMismatch() =
        runHarnessTest {
            assertFailsWith<ReferenceSwapWrite.UnexpectedReadBack> {
                matrix(
                    Unsafe.THROWS_ON_READ_BACK_MISMATCH,
                ).readBackMismatchIsUncertain()
            }
        }

    @Test
    fun recordsOnlyInACancellationHandler() =
        runHarnessTest {
            catches { matrix(Unsafe.RECORDS_IN_FINALLY).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun blindlyRetriesAnUnclearPost() =
        runHarnessTest {
            val unsafe = ReferenceCreateWrite(ReferenceCreateWrite.Unsafe.BLIND_RETRY)
            catches { WritePathMatrix(unsafe).everyLandedWriteWithALostResponseIsReconciledOrUncertain() }
            // Nothing lands here, so no duplicate appears: only the blind-replay check can catch it.
            catches { WritePathMatrix(unsafe).everyRejectedWriteIsJudgedByWhatLanded() }
        }

    @Test
    fun postsAgainAfterACrashAlthoughTheEventExists() =
        runHarnessTest {
            val unsafe = ReferenceCreateWrite(ReferenceCreateWrite.Unsafe.IGNORES_EXISTING)
            catches { WritePathMatrix(unsafe).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun retriesWhileTheOriginalCreateIsStillInFlight() =
        runHarnessTest {
            val unsafe = ReferenceCreateWrite(ReferenceCreateWrite.Unsafe.RETRIES_IN_FLIGHT)
            catches { WritePathMatrix(unsafe).cancelledWriteReleasesItsGuards() }
        }

    @Test
    fun recordsOnlyAfterWriting() =
        runHarnessTest {
            catches { matrix(Unsafe.RECORDS_ONLY_AFTER_WRITING).crashAfterCommitIsRecordedAndReconciled() }
            catches { matrix(Unsafe.RECORDS_ONLY_AFTER_WRITING).everyLandedWriteWithALostResponseIsReconciledOrUncertain() }
        }

    @Test
    fun missingHistoryAsEmpty() =
        runHarnessTest {
            catches { matrix(Unsafe.MISSING_HISTORY_AS_EMPTY).missingSafetyHistoryBlocksEveryWrite() }
            catches { matrix(Unsafe.MISSING_HISTORY_AS_EMPTY).corruptSafetyHistoryBlocksEveryWrite() }
            catches { matrix(Unsafe.MISSING_HISTORY_AS_EMPTY).unavailableStorageBlocksEveryWrite() }
        }

    @Test
    fun serverErrorAsFailed() =
        runHarnessTest { catches { matrix(Unsafe.SERVER_ERROR_AS_FAILED).everyLandedWriteWithALostResponseIsReconciledOrUncertain() } }

    @Test
    fun transportFailureAsFailed() =
        runHarnessTest { catches { matrix(Unsafe.TRANSPORT_FAILURE_AS_FAILED).everyLandedWriteWithALostResponseIsReconciledOrUncertain() } }

    @Test
    fun partialWriteAsFailed() =
        runHarnessTest { catches { matrix(Unsafe.PARTIAL_WRITE_AS_FAILED).everyRejectedWriteIsJudgedByWhatLanded() } }

    @Test
    fun ignoresPersistenceFailure() =
        runHarnessTest { catches { matrix(Unsafe.IGNORES_PERSISTENCE_FAILURE).persistenceFailureIsNeverSuccess() } }
}
