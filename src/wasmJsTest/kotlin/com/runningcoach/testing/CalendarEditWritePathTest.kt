package com.runningcoach.testing

import com.runningcoach.testing.CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED
import com.runningcoach.testing.CalendarEditMutant.DESKTOP_SEMANTICS
import com.runningcoach.testing.CalendarEditMutant.IN_MEMORY_ONLY
import com.runningcoach.testing.CalendarEditMutant.IN_TAB_LOCK_ONLY
import kotlin.test.Test
import kotlin.test.assertFailsWith

class CalendarEditWritePathTest {
    @Test
    fun movesPassTheWritePathFaultMatrix() =
        runHarnessTest(timeout = HARNESS_TIMEOUT) { WritePathMatrix(MoveWritePath(swap = false)).all() }

    @Test
    fun swapsPassTheWritePathFaultMatrix() = runHarnessTest(timeout = HARNESS_TIMEOUT) { WritePathMatrix(MoveWritePath(swap = true)).all() }

    @Test
    fun deletionsPassTheWritePathFaultMatrix() =
        runHarnessTest(timeout = HARNESS_TIMEOUT) { WritePathMatrix(WorkoutDeleteWritePath()).all() }

    private suspend fun <R> WritePathMatrix<R>.all() {
        succeeds()
        concurrentWritesInTwoTabsCannotOverlap()
        staleReviewIsRefusedWithoutWriting()
        readBackMismatchIsUncertain()
        everyRejectedWriteIsJudgedByWhatLanded()
        everyLandedWriteWithALostResponseIsReconciledOrUncertain()
        crashAfterCommitIsRecordedAndReconciled()
        persistenceFailureIsNeverSuccess()
        unavailableStorageBlocksEveryWrite()
        corruptSafetyHistoryBlocksEveryWrite()
        missingSafetyHistoryBlocksEveryWrite()
        unavailableWebLocksBlockEveryWrite()
    }
}

/** Each unsafe way to run the production move and delete services fails the matrix scenario meant to catch it. */
class CalendarEditMutantTest {
    private suspend fun catches(block: suspend () -> Unit) {
        assertFailsWith<AssertionError> { block() }
    }

    private fun move(mutant: CalendarEditMutant) = WritePathMatrix(MoveWritePath(swap = false, mutant))

    private fun delete(mutant: CalendarEditMutant) = WritePathMatrix(WorkoutDeleteWritePath(mutant))

    @Test
    fun desktopSemanticsRestoreAfterAWriteThatLanded() =
        runHarnessTest {
            catches { move(DESKTOP_SEMANTICS).everyRejectedWriteIsJudgedByWhatLanded() }
            catches { delete(DESKTOP_SEMANTICS).everyRejectedWriteIsJudgedByWhatLanded() }
        }

    @Test
    fun inTabLockOnly() =
        runHarnessTest {
            catches { move(IN_TAB_LOCK_ONLY).concurrentWritesInTwoTabsCannotOverlap() }
            catches { move(IN_TAB_LOCK_ONLY).unavailableWebLocksBlockEveryWrite() }
            catches { delete(IN_TAB_LOCK_ONLY).concurrentWritesInTwoTabsCannotOverlap() }
            catches { delete(IN_TAB_LOCK_ONLY).unavailableWebLocksBlockEveryWrite() }
        }

    @Test
    fun keepsItsProgressOnlyInMemory() =
        runHarnessTest {
            catches { move(IN_MEMORY_ONLY).crashAfterCommitIsRecordedAndReconciled() }
            catches { delete(IN_MEMORY_ONLY).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun releasesAnUnresolvedResultWithoutTheUser() =
        runHarnessTest {
            catches { move(AUTO_CONFIRMS_UNRESOLVED).everyRejectedWriteIsJudgedByWhatLanded() }
            catches { delete(AUTO_CONFIRMS_UNRESOLVED).everyRejectedWriteIsJudgedByWhatLanded() }
        }
}

private val HARNESS_TIMEOUT = kotlin.time.Duration.parse("10m")
