package com.runningcoach.testing

import com.runningcoach.app.CalendarEditRecoveryException
import com.runningcoach.testing.CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED
import com.runningcoach.testing.CalendarEditMutant.DESKTOP_SEMANTICS
import com.runningcoach.testing.CalendarEditMutant.IN_MEMORY_ONLY
import com.runningcoach.testing.CalendarEditMutant.IN_TAB_LOCK_ONLY
import com.runningcoach.testing.CalendarEditMutant.NO_CROSS_TAB_GUARD
import com.runningcoach.testing.CalendarEditMutant.RECORDS_AFTER_THE_FIRST_WRITE
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.UpstreamBehavior
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class CalendarEditWritePathTest {
    @Test
    fun movesPassTheWritePathFaultMatrix() = runHarnessTest(timeout = 10.minutes) { MoveWritePath(swap = false).everyScenario() }

    @Test
    fun swapsPassTheWritePathFaultMatrix() = runHarnessTest(timeout = 10.minutes) { MoveWritePath(swap = true).everyScenario() }

    @Test
    fun deletionsPassTheWritePathFaultMatrix() = runHarnessTest(timeout = 10.minutes) { WorkoutDeleteWritePath().everyScenario() }

    private suspend fun <P> CalendarEditPath<P>.everyScenario() {
        WritePathMatrix(this).runAll(createPath = false)
        CalendarEditScenarios(this).runAll()
    }
}

/**
 * Scenarios the shared matrix does not hold, for move, swap and delete: a crash once every write landed must settle with
 * no write, a write landing after its tab crashed must stay held until it lands, and storage failing after a write
 * landed must leave it pending.
 */
internal class CalendarEditScenarios<P>(
    private val path: CalendarEditPath<P>,
) {
    suspend fun runAll() {
        crashAfterTheLastWriteSettlesWithoutWriting()
        aWriteLandingAfterItsTabCrashedStaysHeldUntilItLands()
        storageFailingAfterALandedWriteLeavesItPending()
    }

    /** The tab crashes during its last write, which lands: the next review settles it with no further request. */
    suspend fun crashAfterTheLastWriteSettlesWithoutWriting() =
        scenario {
            val crashed = tab("A")
            val reviewed = path.review(crashed)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, skip = path.writesOnSuccess - 1, behavior = Faults.pause(entered, release))
            coroutineScope {
                val running = launch { path.write(crashed, reviewed) }
                entered.await()
                running.cancelAndJoin()
            }
            val inFlight = upstream.exchanges.last { it.request.isWrite }.sequence
            release.complete(Unit)
            assertTrue(eventually { upstream.exchanges[inFlight].landed }, "The released write did not land")
            val writes = upstream.writes().size
            val recovery = tab("Recovery")
            assertEquals(
                WriteOutcome.SUCCEEDED,
                retryWhileBusy { path.write(recovery, path.review(recovery)) },
                "A landed write was not settled",
            )
            assertEquals(writes, upstream.writes().size, "Settling a landed write sent another")
            path.verifySucceeded(this, reviewed)
        }

    /**
     * The tab crashes while each write in turn is still in flight. A fresh review must keep the operation held, sending
     * nothing, until the write lands; then it settles or stays pending, and nothing is sent again.
     */
    suspend fun aWriteLandingAfterItsTabCrashedStaysHeldUntilItLands() {
        for (index in 0 until path.writesOnSuccess) {
            scenario {
                val crashed = tab("A")
                val reviewed = path.review(crashed)
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, skip = index, behavior = Faults.pause(entered, release))
                try {
                    coroutineScope {
                        val running = launch { path.write(crashed, reviewed) }
                        entered.await()
                        running.cancelAndJoin()
                    }
                    val inFlight = upstream.exchanges.last { it.request.isWrite }.sequence
                    val writes = upstream.writes().size
                    val second = tab("B")
                    val meanwhile = retryWhileBusy { path.write(second, path.review(second)) }
                    assertTrue(
                        meanwhile in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.BLOCKED) && upstream.writes().size == writes,
                        "An in-flight write was released: write ${index + 1} returned $meanwhile",
                    )
                    path.verifyUncertainRecorded(this, reviewed)
                    release.complete(Unit)
                    assertTrue(eventually { upstream.exchanges[inFlight].landed }, "The released write did not land")
                    val later = retryWhileBusy { path.write(second, path.review(second)) }
                    assertTrue(later in setOf(WriteOutcome.SUCCEEDED, WriteOutcome.UNCERTAIN), "write ${index + 1}: $later")
                    if (later ==
                        WriteOutcome.SUCCEEDED
                    ) {
                        path.verifySucceeded(this, reviewed)
                    } else {
                        path.verifyUncertainRecorded(this, reviewed)
                    }
                } finally {
                    release.complete(Unit)
                }
            }
        }
    }

    /** Browser storage fails just after each write in turn lands: the write stays pending and later reconciles. */
    suspend fun storageFailingAfterALandedWriteLeavesItPending() {
        for (index in 0 until path.writesOnSuccess) {
            scenario {
                val tab = tab("A")
                val reviewed = path.review(tab)
                var restore: (() -> Unit)? = null
                val rule =
                    upstream.script(
                        ANY_WRITE,
                        skip = index,
                        behavior =
                            UpstreamBehavior {
                                val response = proceed()
                                restore = exceedQuota()
                                response
                            },
                    )
                val outcome =
                    try {
                        path.write(tab, reviewed)
                    } finally {
                        restore?.invoke()
                    }
                assertEquals(1, rule.applied, "Write ${index + 1}'s fault was never reached")
                assertEquals(WriteOutcome.UNCERTAIN, outcome, "Write ${index + 1} landed while storage failed")
                path.verifyUncertainRecorded(this, reviewed)
                upstream.clearScripts()
                val recovery = tab("Recovery")
                assertEquals(WriteOutcome.SUCCEEDED, retryWhileBusy { path.write(recovery, path.review(recovery)) })
                path.verifySucceeded(this, reviewed)
            }
        }
    }

    private suspend fun scenario(block: suspend WriteHarness.() -> Unit) =
        withWriteHarness(path.upstream()) {
            path.seed(this)
            block()
        }
}

internal suspend fun retryWhileBusy(attempt: suspend () -> WriteOutcome): WriteOutcome {
    var outcome = WriteOutcome.BUSY
    eventually {
        outcome = attempt()
        outcome != WriteOutcome.BUSY
    }
    return outcome
}

/** Each unsafe way to run the production move and delete services fails the scenario meant to catch it, for its reason. */
class CalendarEditMutantTest {
    private suspend fun catches(
        reason: String,
        block: suspend () -> Unit,
    ) {
        val failure = assertFailsWith<AssertionError> { block() }
        assertTrue(reason in failure.message.orEmpty(), "Failed for another reason: ${failure.message}")
    }

    private suspend fun catchesOrRejectsInvalidHistory(
        reason: String,
        block: suspend () -> Unit,
    ) {
        val failure = runCatching { block() }.exceptionOrNull()
        if (failure is CalendarEditRecoveryException) {
            assertTrue("Browser safety history is invalid" in failure.message.orEmpty(), "Failed for another reason: ${failure.message}")
        } else {
            val assertion = assertIs<AssertionError>(failure)
            assertTrue(reason in assertion.message.orEmpty(), "Failed for another reason: ${assertion.message}")
        }
    }

    private fun move(mutant: CalendarEditMutant) = MoveWritePath(swap = false, mutant)

    private fun delete(mutant: CalendarEditMutant) = WorkoutDeleteWritePath(mutant)

    @Test
    fun desktopSemanticsReportFailedAfterAWriteThatLanded() =
        runHarnessTest {
            catches("but the path reported FAILED") { WritePathMatrix(move(DESKTOP_SEMANTICS)).everyRejectedWriteIsJudgedByWhatLanded() }
            catches("but the path reported FAILED") { WritePathMatrix(delete(DESKTOP_SEMANTICS)).everyRejectedWriteIsJudgedByWhatLanded() }
        }

    @Test
    fun inTabLockOnlyWritesWithoutWebLocks() =
        runHarnessTest {
            catches("Expected the write to be blocked") { WritePathMatrix(move(IN_TAB_LOCK_ONLY)).unavailableWebLocksBlockEveryWrite() }
            catches("Expected the write to be blocked") { WritePathMatrix(delete(IN_TAB_LOCK_ONLY)).unavailableWebLocksBlockEveryWrite() }
        }

    @Test
    fun withNoCrossTabGuardASecondTabMovesAlongsideTheFirst() =
        runHarnessTest {
            catches("Second tab was not refused") { WritePathMatrix(move(NO_CROSS_TAB_GUARD)).concurrentWritesInTwoTabsCannotOverlap() }
            assertTrue(overlapsWhileTheFirstIsPaused(move(NO_CROSS_TAB_GUARD)), "The second tab's move did not overlap the first's")
            assertTrue(!overlapsWhileTheFirstIsPaused(MoveWritePath(swap = false)), "Moves overlapped without a mutant")
        }

    @Test
    fun keepsItsProgressOnlyInMemory() =
        runHarnessTest {
            catches("not recorded as pending") { WritePathMatrix(move(IN_MEMORY_ONLY)).crashAfterCommitIsRecordedAndReconciled() }
            catches("not recorded as pending") { WritePathMatrix(delete(IN_MEMORY_ONLY)).crashAfterCommitIsRecordedAndReconciled() }
        }

    @Test
    fun releasesAnUnresolvedResultWithoutTheUser() =
        runHarnessTest {
            catches("An in-flight write was released") {
                CalendarEditScenarios(move(AUTO_CONFIRMS_UNRESOLVED)).aWriteLandingAfterItsTabCrashedStaysHeldUntilItLands()
            }
            catches("An in-flight write was released") {
                CalendarEditScenarios(delete(AUTO_CONFIRMS_UNRESOLVED)).aWriteLandingAfterItsTabCrashedStaysHeldUntilItLands()
            }
        }

    @Test
    fun recordsItsWritesOnlyAfterTheFirstCompletes() =
        runHarnessTest {
            catchesOrRejectsInvalidHistory("does not record the requests it sent") {
                WritePathMatrix(move(RECORDS_AFTER_THE_FIRST_WRITE)).crashAfterCommitIsRecordedAndReconciled()
            }
            catchesOrRejectsInvalidHistory("does not record the requests it sent") {
                WritePathMatrix(delete(RECORDS_AFTER_THE_FIRST_WRITE)).crashAfterCommitIsRecordedAndReconciled()
            }
        }

    /** Whether a second tab's writes overlap upstream with the first tab's, paused on its first write. */
    private suspend fun <P> overlapsWhileTheFirstIsPaused(path: CalendarEditPath<P>): Boolean =
        withWriteHarness(path.upstream()) {
            path.seed(this)
            val first = tab("A")
            val second = tab("B")
            val reviewedFirst = path.review(first)
            val reviewedSecond = path.review(second)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
            coroutineScope {
                val running = async { path.write(first, reviewedFirst) }
                entered.await()
                path.write(second, reviewedSecond)
                release.complete(Unit)
                running.await()
            }
            upstream.overlappingWrites.isNotEmpty()
        }
}
