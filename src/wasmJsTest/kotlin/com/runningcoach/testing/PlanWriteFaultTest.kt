package com.runningcoach.testing

import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The browser plan write's own fault scenarios ([PlanWriteFaultScenarios]), one per test. */
class PlanWriteFaultTest {
    private val scenarios = PlanWriteFaultScenarios()

    @Test
    fun journalFailingAtEachStepStopsAndIsFinishedLater() =
        runHarnessTest(10.minutes) {
            scenarios.journalFailingAtEachStepStopsAndIsFinishedLater()
        }

    @Test
    fun recordStoreFailingAfterTheApplyIsFinishedLater() = runHarnessTest { scenarios.recordStoreFailingAfterTheApplyIsFinishedLater() }

    @Test
    fun recoveryKeepsAConfirmedWorkoutMovedBeforeTheReplacementStart() =
        runHarnessTest { scenarios.recoveryKeepsAConfirmedWorkoutMovedBeforeTheReplacementStart() }

    @Test
    fun abandonWaitsForALiveWrite() = runHarnessTest { scenarios.abandonWaitsForALiveWrite() }

    @Test
    fun abandonWhileACrashedRequestIsInFlight() = runHarnessTest { scenarios.abandonWhileACrashedRequestIsInFlight() }

    @Test
    fun abandonRefusesAWriteThatChanged() = runHarnessTest { scenarios.abandonRefusesAWriteThatChanged() }

    @Test
    fun abandonKeepsTheWriteWhenItsRecordCantBeStored() = runHarnessTest { scenarios.abandonKeepsTheWriteWhenItsRecordCantBeStored() }

    @Test
    fun checkAgainIgnoresAFolderOfAnotherStart() = runHarnessTest { scenarios.checkAgainIgnoresAFolderOfAnotherStart() }

    @Test
    fun checkAgainAdoptsNoneOfSeveralFolders() = runHarnessTest { scenarios.checkAgainAdoptsNoneOfSeveralFolders() }

    @Test
    fun checkAgainLeavesAFolderWithWorkouts() = runHarnessTest { scenarios.checkAgainLeavesAFolderWithWorkouts() }

    @Test
    fun checkAgainLeavesAnAppliedFolder() = runHarnessTest { scenarios.checkAgainLeavesAnAppliedFolder() }

    @Test
    fun checkAgainLeavesARecordedFolder() = runHarnessTest { scenarios.checkAgainLeavesARecordedFolder() }

    @Test
    fun checkAgainLeavesAnotherWorkout() = runHarnessTest { scenarios.checkAgainLeavesAnotherWorkout() }

    @Test
    fun removesOnlyTheConfirmedWorkouts() = runHarnessTest { scenarios.removesOnlyTheConfirmedWorkouts() }

    @Test
    fun readBackMismatchesKeepTheWrite() = runHarnessTest { scenarios.readBackMismatchesKeepTheWrite() }

    @Test
    fun appliedPlanChangingDuringTheWorkoutsClosesTheWrite() =
        runHarnessTest { scenarios.appliedPlanChangingDuringTheWorkoutsClosesTheWrite() }

    @Test
    fun unknownTimeZoneAfterTheApplyRemovesNothing() = runHarnessTest { scenarios.unknownTimeZoneAfterTheApplyRemovesNothing() }

    @Test
    fun resumedOnALaterDayRemovesNothingThatPassed() = runHarnessTest { scenarios.resumedOnALaterDayRemovesNothingThatPassed() }

    @Test
    fun revisionOnANewDayIsNotApplied() = runHarnessTest { scenarios.revisionOnANewDayIsNotApplied() }

    @Test
    fun retriedRevisionOnANewDayIsNotSent() = runHarnessTest { scenarios.retriedRevisionOnANewDayIsNotSent() }

    @Test
    fun resumedWithoutATimeZoneRemovesNothingMore() = runHarnessTest { scenarios.resumedWithoutATimeZoneRemovesNothingMore() }

    @Test
    fun removalRecheckFailingToReadEventsSendsNothingMore() =
        runHarnessTest { scenarios.removalRecheckFailingToReadEventsSendsNothingMore() }

    @Test
    fun removalRecheckFailingToReadHistorySendsNothingMore() =
        runHarnessTest { scenarios.removalRecheckFailingToReadHistorySendsNothingMore() }

    @Test
    fun removalSentAgainOnALaterDayIsNotSent() = runHarnessTest { scenarios.removalSentAgainOnALaterDayIsNotSent() }

    @Test
    fun checkAgainWithHistoryHeldElsewhereStaysUnresolved() =
        runHarnessTest { scenarios.checkAgainWithHistoryHeldElsewhereStaysUnresolved() }

    @Test
    fun removalKeptBetweenReadsStaysUnresolved() = runHarnessTest { scenarios.removalKeptBetweenReadsStaysUnresolved() }
}
