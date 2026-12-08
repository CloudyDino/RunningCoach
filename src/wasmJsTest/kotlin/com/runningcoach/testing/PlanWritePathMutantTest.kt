package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.PlanWriteRecovery
import com.runningcoach.app.PlanWriteStep
import com.runningcoach.app.FolderCandidate
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanWriteMatch
import com.runningcoach.app.PlanWriteMatching
import com.runningcoach.app.SafePlanWriteMatching
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Deliberately unsafe variants of the browser plan write, each killed by the scenario meant to catch it, for the reason
 * named: a green run of [PlanWritePathTest] and [PlanWriteFaultTest] means something.
 */
class PlanWritePathMutantTest {
    /** Fails unless [block] fails an assertion whose message holds every one of [reasons]. */
    private suspend fun catches(
        vararg reasons: String,
        block: suspend () -> Unit,
    ) {
        val message = assertFailsWith<AssertionError> { block() }.message.orEmpty()
        reasons.forEach { assertTrue(it in message, "Caught for another reason than '$it': $message") }
    }

    /** Reads a sent request as never sent, so a fresh attempt sends its step again while the first is in flight. */
    @Test
    fun forgetsTheRequestInFlight() =
        runHarnessTest(10.minutes) {
            val unsafe =
                PlanReplacePath(recovery = { journal, _ ->
                    Translated(BrowserPlanWriteRecovery(journal), onRead = { p -> p.copy(sent = false) })
                })
            // From the first workout on: a write that recorded nothing yet is cleared before anything could be resent.
            catches("sent again while the first was in flight") {
                PlanWriteScenarios.replace(unsafe).everyInFlightRequestBlocksAFreshAttemptUntilItLands(1 until PlanReplacePath.WRITES)
            }
        }

    /** Records progress but never that a request is about to be sent, so a crash loses the request in flight. */
    @Test
    fun recordsProgressOnlyAfterEachRequest() =
        runHarnessTest(10.minutes) {
            val unsafe =
                PlanReplacePath(recovery = { journal, _ ->
                    Translated(BrowserPlanWriteRecovery(journal), onWrite = { p -> p.copy(sent = false) })
                })
            catches("recorded as sent or done") { WritePathMatrix(unsafe).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun refusesToDeleteAfterTheSelectedAthleteChanges() =
        runHarnessTest {
            val path =
                PlanReplacePath(
                    selectionEpoch = 0L,
                    recovery = { journal, session ->
                        val delegate = BrowserPlanWriteRecovery(journal)
                        object : PlanWriteRecovery by delegate {
                            override suspend fun update(
                                previous: PendingPlanWrite,
                                next: PendingPlanWrite,
                            ): Boolean {
                                val updated = delegate.update(previous, next)
                                if (updated && next.step == PlanWriteStep.REMOVE && next.sent) {
                                    (session.selectedAthleteId as MutableStateFlow<String>).value = COACH
                                }
                                return updated
                            }
                        }
                    },
                )
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val tab = tab("A")
                val reviewed = path.review(tab)

                assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, reviewed))
                assertTrue(upstream.writes().none { it.method == "DELETE" })
                val pending = BrowserPlanWriteRecovery(BrowserWriteJournal(databaseName, COACH)).pending().single()
                assertTrue(!pending.sent)
            }
        }

    /** Sends an unresolved request again without the user's confirmation that they checked intervals.icu. */
    @Test
    fun retriesWithoutConfirmation() =
        runHarnessTest(10.minutes) {
            catches("sent again while the first was in flight") {
                PlanWriteScenarios.replace(PlanReplacePath(retry = true)).everyInFlightRequestBlocksAFreshAttemptUntilItLands()
            }
        }

    /** Reserves only its own intent and record, leaving the replaced plan, its events and the new folder open. */
    @Test
    fun reservesOnlyItsOwnIntent() =
        runHarnessTest {
            val unsafe =
                PlanReplacePath(
                    recovery = { journal, _ ->
                        ResourcesRecovery(journal) { p ->
                            listOf(WriteReservations.eventIntent(p.athleteId, p.id)) +
                                listOfNotNull(p.folderId?.let { id -> BrowserPreferenceResources.plan(id.toString()) })
                        }
                    },
                )
            catches("request 1:", "was not reserved") { PlanWriteScenarios.replace(unsafe).reservesEverythingItMayTouch() }
        }

    /** Reserves the new folder only once all its workouts exist, leaving it open while they are sent. */
    @Test
    fun reservesTheNewFolderLate() =
        runHarnessTest {
            val unsafe =
                PlanReplacePath(
                    recovery = { journal, _ ->
                        ResourcesRecovery(journal) { p ->
                            BrowserPlanWriteRecovery.resources(
                                p.copy(folderId = p.folderId.takeIf { p.workoutIds.size == p.workouts.size }),
                            )
                        }
                    },
                )
            catches("request 2:", "was not reserved") { PlanWriteScenarios.replace(unsafe).reservesEverythingItMayTouch() }
        }

    /** Takes over the first folder of the name and start, whatever it holds. */
    @Test
    fun adoptsAnyFolderOfTheName() =
        runHarnessTest {
            val unsafe =
                object : PlanWriteMatching by SafePlanWriteMatching {
                    override fun folder(
                        pending: PendingPlanWrite,
                        candidates: List<FolderCandidate>,
                    ) = candidates.firstOrNull()?.let { PlanWriteMatch.Found(it.id) } ?: PlanWriteMatch.Missing
                }
            val scenarios = PlanWriteFaultScenarios(PlanReplacePath(matching = unsafe))
            catches("Check again sent a request") { scenarios.checkAgainAdoptsNoneOfSeveralFolders() }
            catches("Check again sent a request") { scenarios.checkAgainLeavesAFolderWithWorkouts() }
            catches("Check again sent a request") { scenarios.checkAgainLeavesAnAppliedFolder() }
            catches("Check again sent a request") { scenarios.checkAgainLeavesARecordedFolder() }
        }

    /** Takes over any one new workout in the folder, whatever its day and name. */
    @Test
    fun adoptsAnyWorkout() =
        runHarnessTest {
            val unsafe =
                object : PlanWriteMatching by SafePlanWriteMatching {
                    override fun workout(
                        pending: PendingPlanWrite,
                        extra: List<PlanWorkout>,
                    ) = extra.firstOrNull()?.let { PlanWriteMatch.Found(it.id) } ?: PlanWriteMatch.Missing
                }
            catches(
                "Check again sent a request",
            ) { PlanWriteFaultScenarios(PlanReplacePath(matching = unsafe)).checkAgainLeavesAnotherWorkout() }
        }

    /** Removes every replaced workout found, not only those the confirmed prompt counted. */
    @Test
    fun removesUnconfirmedWorkouts() =
        runHarnessTest {
            val unsafe =
                object : PlanWriteMatching by SafePlanWriteMatching {
                    override fun removals(
                        pending: PendingPlanWrite,
                        replaced: List<Long>,
                    ) = replaced
                }
            catches("deleted an event the user didn't confirm") {
                PlanWriteFaultScenarios(PlanReplacePath(matching = unsafe)).removesOnlyTheConfirmedWorkouts()
            }
        }

    /** Once the athlete's time zone is unknown, removes every workout left anyway. */
    @Test
    fun removesWithoutATimeZone() =
        runHarnessTest {
            val unsafe =
                object : PlanWriteMatching by SafePlanWriteMatching {
                    override fun kept(
                        pending: PendingPlanWrite,
                        left: List<Long>,
                        eligible: List<Long>?,
                    ) = left.filter { eligible != null && it !in eligible }
                }
            catches("removed without the athlete's time zone") {
                PlanWriteFaultScenarios(PlanReplacePath(matching = unsafe)).resumedWithoutATimeZoneRemovesNothingMore()
            }
        }

    /** An Away revision's write loses the events its card's prompt counted, so the replaced workouts stay. */
    @Test
    fun revisionLosesItsConfirmedWorkouts() =
        runHarnessTest {
            val unsafe =
                AwayRevisionPath(recovery = {
                    Translated(BrowserPlanWriteRecovery(it), onBegin = { p ->
                        p.copy(confirmedEvents = emptyList(), confirmedEventDates = emptyMap())
                    })
                })
            catches("Replaced workouts remain") { WritePathMatrix(unsafe).succeeds() }
        }

    /** An Away revision's write forgets that it revises a plan, so it is applied although the day changed. */
    @Test
    fun revisionForgetsWhatItRevises() =
        runHarnessTest {
            val unsafe =
                AwayRevisionPath(recovery = {
                    Translated(BrowserPlanWriteRecovery(it), onBegin = { p ->
                        p.copy(revises = null)
                    })
                })
            catches("applied on a new day") { PlanWriteFaultScenarios(away = unsafe).revisionOnANewDayIsNotApplied() }
        }
}
