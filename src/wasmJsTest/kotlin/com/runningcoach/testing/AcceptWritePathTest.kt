package com.runningcoach.testing

import com.runningcoach.testing.AcceptMutant.AUTO_CONFIRMS_UNRESOLVED
import com.runningcoach.testing.AcceptMutant.BLIND_RE_PUT
import com.runningcoach.testing.AcceptMutant.DESKTOP_SEMANTICS
import com.runningcoach.testing.AcceptMutant.EXPAND_AFTER_FIRST_PUT
import com.runningcoach.testing.AcceptMutant.IN_MEMORY_ONLY
import com.runningcoach.testing.AcceptMutant.RESTORE_WITHOUT_JOURNAL
import com.runningcoach.testing.AcceptMutant.WRONG_EVENT
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class AcceptWritePathTest {
    @Test
    fun acceptsPassTheWritePathFaultMatrix() =
        runHarnessTest(timeout = 10.minutes) {
            WritePathMatrix(AcceptWritePath()).runAll(createPath = false)
        }

    @Test
    fun acceptsPassTheCalendarEditScenarios() = runHarnessTest(timeout = 10.minutes) { CalendarEditScenarios(AcceptWritePath()).runAll() }

    @Test
    fun anEventChangedMidwayRestoresTheWorkoutThroughTheJournal() = runHarnessTest { AcceptScenarios(AcceptWritePath()).runAll() }
}

/** Each unsafe way to run the production Accept fails the scenario meant to catch it, for its reason. */
class AcceptMutantTest {
    private suspend fun catches(
        reason: String,
        block: suspend () -> Unit,
    ) {
        val failure = assertFailsWith<AssertionError> { block() }
        assertTrue(reason in failure.message.orEmpty(), "Failed for another reason: ${failure.message}")
    }

    private fun accept(mutant: AcceptMutant) = AcceptWritePath(mutant)

    @Test
    fun desktopSemanticsReportFailedAfterAWriteThatLanded() =
        runHarnessTest {
            catches("but the path reported FAILED") { WritePathMatrix(accept(DESKTOP_SEMANTICS)).everyRejectedWriteIsJudgedByWhatLanded() }
        }

    @Test
    fun blindlyPuttingAFailedWriteAgainIsCaught() =
        runHarnessTest {
            catches("was sent again") { WritePathMatrix(accept(BLIND_RE_PUT)).everyLandedWriteWithALostResponseIsReconciledOrUncertain() }
        }

    @Test
    fun restoringWithoutRecordingTheRestoreIsCaught() =
        runHarnessTest {
            catches(
                "does not record its restore",
            ) { AcceptScenarios(accept(RESTORE_WITHOUT_JOURNAL)).aCrashWhileRestoringIsRecordedAndSettles() }
        }

    @Test
    fun recordingTheWritesOnlyAfterTheFirstPutIsCaught() =
        runHarnessTest {
            catches("does not record the requests it sent") {
                WritePathMatrix(accept(EXPAND_AFTER_FIRST_PUT)).crashAfterCommitIsRecordedAndReconciled()
            }
        }

    @Test
    fun keepingProgressOnlyInMemoryIsCaught() =
        runHarnessTest {
            catches("not recorded as pending") { WritePathMatrix(accept(IN_MEMORY_ONLY)).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun releasingAnUnresolvedResultWithoutTheUserIsCaught() =
        runHarnessTest {
            catches("An in-flight write was released") {
                CalendarEditScenarios(accept(AUTO_CONFIRMS_UNRESOLVED)).aWriteLandingAfterItsTabCrashedStaysHeldUntilItLands()
            }
        }

    @Test
    fun reservingAnotherEventThanTheOneWrittenIsCaught() =
        runHarnessTest {
            catches(
                "does not reserve the event it writes",
            ) { WritePathMatrix(accept(WRONG_EVENT)).crashAfterCommitIsRecordedAndReconciled() }
        }
}
