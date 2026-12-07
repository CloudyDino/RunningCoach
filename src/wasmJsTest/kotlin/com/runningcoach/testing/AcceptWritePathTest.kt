package com.runningcoach.testing

import com.runningcoach.testing.AcceptMutant.AUTO_CONFIRMS_UNRESOLVED
import com.runningcoach.testing.AcceptMutant.BLIND_RE_PUT
import com.runningcoach.testing.AcceptMutant.DESKTOP_SEMANTICS
import com.runningcoach.testing.AcceptMutant.DROPS_DEVIATIONS_EARLY
import com.runningcoach.testing.AcceptMutant.EXPAND_AFTER_FIRST_PUT
import com.runningcoach.testing.AcceptMutant.IN_MEMORY_ONLY
import com.runningcoach.testing.AcceptMutant.MAPPED_EVENT_UNRESERVED
import com.runningcoach.testing.AcceptMutant.OVERWRITES_CHANGED_WORKOUT
import com.runningcoach.testing.AcceptMutant.RELEASES_RESTORE_IN_FLIGHT
import com.runningcoach.testing.AcceptMutant.RELEASES_UNLANDED_PUT
import com.runningcoach.testing.AcceptMutant.RESTORE_WITHOUT_JOURNAL
import com.runningcoach.testing.AcceptMutant.SENDS_EVENT_WHEN_SKIP_UNRECORDED
import com.runningcoach.testing.AcceptMutant.SETTLES_WITHOUT_READING
import com.runningcoach.testing.AcceptMutant.WRONG_EVENT
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class AcceptWritePathTest {
    private fun scenarios() = AcceptScenarios(AcceptWritePath())

    @Test
    fun acceptsPassTheWritePathFaultMatrix() =
        runHarnessTest(timeout = 10.minutes) {
            WritePathMatrix(AcceptWritePath()).runAll(createPath = false)
        }

    /**
     * Index 0 of the storage scenario shows that an event PUT needs no journal write after the workout's; the one this
     * path can make between them, recording an event that needs no PUT, has its own scenario.
     */
    @Test
    fun acceptsPassTheCalendarEditScenarios() = runHarnessTest(timeout = 10.minutes) { CalendarEditScenarios(AcceptWritePath()).runAll() }

    @Test
    fun anEventChangedMidwayPutsTheWorkoutBack() = runHarnessTest { scenarios().anEventChangedMidwayPutsTheWorkoutBack() }

    @Test
    fun aCrashWhileRestoringIsRecordedThenReleased() = runHarnessTest { scenarios().aCrashWhileRestoringIsRecordedThenReleased() }

    @Test
    fun aWorkoutChangedSinceIsNotPutBack() = runHarnessTest { scenarios().aWorkoutChangedSinceIsNotPutBack() }

    @Test
    fun aRestoreWhoseAnswerIsLostIsReadNotResent() = runHarnessTest { scenarios().aRestoreWhoseAnswerIsLostIsReadNotResent() }

    @Test
    fun aRefusedRestoreStaysPending() = runHarnessTest { scenarios().aRefusedRestoreStaysPending() }

    @Test
    fun anUnreadableWorkoutIsNotPutBack() = runHarnessTest { scenarios().anUnreadableWorkoutIsNotPutBack() }

    @Test
    fun aWorkoutPutAnsweredBeforeItLandsStaysPending() = runHarnessTest { scenarios().aWorkoutPutAnsweredBeforeItLandsStaysPending() }

    @Test
    fun storageFailingWhileRecordingTheRestoreSendsNoRestore() =
        runHarnessTest { scenarios().storageFailingWhileRecordingTheRestoreSendsNoRestore() }

    @Test
    fun storageFailingAfterTheRestoreLeavesItPendingUntilReviewed() =
        runHarnessTest { scenarios().storageFailingAfterTheRestoreLeavesItPendingUntilReviewed() }

    @Test
    fun storageFailingRightAfterBeginSendsNothing() = runHarnessTest { scenarios().storageFailingRightAfterBeginSendsNothing() }

    @Test
    fun storageFailingWhileRecordingASkippedEventSendsNoEventPut() =
        runHarnessTest { scenarios().storageFailingWhileRecordingASkippedEventSendsNoEventPut() }

    @Test
    fun storageFailingAtReleaseLeavesItPendingUntilReviewed() =
        runHarnessTest { scenarios().storageFailingAtReleaseLeavesItPendingUntilReviewed() }

    @Test
    fun aMappedEventIsReservedByItsWorkout() = runHarnessTest { scenarios().aMappedEventIsReservedByItsWorkout() }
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

    private fun scenarios(mutant: AcceptMutant) = AcceptScenarios(accept(mutant))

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
            catches("does not record its restore") { scenarios(RESTORE_WITHOUT_JOURNAL).aCrashWhileRestoringIsRecordedThenReleased() }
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

    @Test
    fun releasingAWorkoutPutThatMayStillLandIsCaught() =
        runHarnessTest {
            catches("A workout PUT that may still land was released") {
                scenarios(RELEASES_UNLANDED_PUT).aWorkoutPutAnsweredBeforeItLandsStaysPending()
            }
        }

    @Test
    fun overwritingAWorkoutChangedSinceIsCaught() =
        runHarnessTest {
            catches(
                "The outside edit to the workout was overwritten",
            ) { scenarios(OVERWRITES_CHANGED_WORKOUT).aWorkoutChangedSinceIsNotPutBack() }
        }

    @Test
    fun droppingDeviationsBeforeTheReadBackIsCaught() =
        runHarnessTest {
            catches("dropped its deviations before the edit was written") {
                WritePathMatrix(accept(DROPS_DEVIATIONS_EARLY)).everyRejectedWriteIsJudgedByWhatLanded()
            }
        }

    @Test
    fun settlingWithoutReadingIsCaught() =
        runHarnessTest {
            catches("The event does not hold the edit") {
                WritePathMatrix(accept(SETTLES_WITHOUT_READING)).crashAfterCommitIsRecordedAndReconciled()
            }
        }

    @Test
    fun releasingARestoreInFlightIsCaught() =
        runHarnessTest {
            catches(
                "An in-flight restore was released",
            ) { scenarios(RELEASES_RESTORE_IN_FLIGHT).aCrashWhileRestoringIsRecordedThenReleased() }
        }

    @Test
    fun sendingAnEventPutWhenItsSkipIsUnrecordedIsCaught() =
        runHarnessTest {
            catches("An event PUT was sent while its skip was unrecorded") {
                scenarios(SENDS_EVENT_WHEN_SKIP_UNRECORDED).storageFailingWhileRecordingASkippedEventSendsNoEventPut()
            }
        }

    @Test
    fun notReservingAMappedEventIsCaught() =
        runHarnessTest {
            catches(
                "The mapped event is not reserved by its workout",
            ) { scenarios(MAPPED_EVENT_UNRESERVED).aMappedEventIsReservedByItsWorkout() }
        }
}
