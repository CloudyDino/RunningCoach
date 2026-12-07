package com.runningcoach.testing

import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.EventDto
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The whole matrix against [ReferenceCreateWrite], which exercises the POST-specific rules. */
class CreateWritePathMatrixTest {
    @Test
    fun referenceCreatePassesEveryScenario() = runHarnessTest { WritePathMatrix(ReferenceCreateWrite()).runAll() }

    @Test
    fun lookalikeEventDoesNotResolveAnotherIntent() =
        runHarnessTest {
            val path = ReferenceCreateWrite()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val first = tab("A")
                val reviewed = path.review(first)
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
                try {
                    coroutineScope {
                        val running = launch { path.write(first, reviewed) }
                        entered.await()
                        running.cancelAndJoin()
                    }
                    upstream.edit {
                        it.withEvent(
                            RUNNER,
                            EventDto(
                                id = 9002,
                                category = "HOLIDAY",
                                startDateLocal = "2027-01-10T00:00:00",
                                endDateLocal = "2027-01-13T00:00:00",
                                name = "Synthetic away",
                                description = "Another intent",
                            ),
                        )
                    }
                    val second = tab("B")
                    assertTrue(eventually { second.guarded(RUNNER, false) { true } })
                    val before = upstream.writes().size
                    assertEquals(WriteOutcome.UNCERTAIN, path.write(second, path.review(second)))
                    assertEquals(before, upstream.writes().size)
                } finally {
                    release.complete(Unit)
                }
            }
        }

    @Test
    fun corruptOrMissingPendingHistoryNeverReconciles() =
        runHarnessTest {
            for (corrupt in listOf(false, true)) {
                val path = ReferenceCreateWrite()
                withWriteHarness(path.upstream()) {
                    path.seed(this)
                    val records = BrowserRecordStore(databaseName)
                    val initial = checkNotNull(records.load())
                    val intent = "create:synthetic-away-period"
                    assertTrue(records.beginPending(initial.revision, intent))
                    if (corrupt) {
                        val pending = checkNotNull(records.load())
                        assertTrue(records.replacePending(pending.revision, "{invalid", intent))
                    }
                    val tab = tab("Recovery")
                    assertEquals(WriteOutcome.BLOCKED, path.write(tab, path.review(tab)))
                    assertEquals(intent, checkNotNull(records.load()).pending)
                    assertTrue(upstream.writes().isEmpty())
                }
            }
        }

    @Test
    fun missingCreateNeedsExplicitConfirmationBeforeRetry() =
        runHarnessTest {
            val path = ReferenceCreateWrite()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val tab = tab("A")
                upstream.script(ANY_WRITE, behavior = Faults.transportFailure())
                assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, path.review(tab)))
                assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, path.review(tab)))
                assertEquals(1, upstream.writes().size)
                assertFalse(path.confirmMissingAfterUserCheck(tab, confirmed = false))
                assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, path.review(tab)))
                assertEquals(1, upstream.writes().size)
                assertTrue(path.confirmMissingAfterUserCheck(tab, confirmed = true))
                assertEquals(WriteOutcome.SUCCEEDED, path.write(tab, path.review(tab)))
                assertEquals(2, upstream.writes().size)
            }
        }

    @Test
    fun editedEventWithSameIdentityIsNotTreatedAsMissing() =
        runHarnessTest {
            val path = ReferenceCreateWrite()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val tab = tab("A")
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
                try {
                    coroutineScope {
                        val running = launch { path.write(tab, path.review(tab)) }
                        entered.await()
                        running.cancelAndJoin()
                    }
                    release.complete(Unit)
                    assertTrue(eventually { upstream.landedWrites().isNotEmpty() })
                    val created = upstream.state.eventsOf(RUNNER).single { it.description == "Synthetic intent: synthetic-away-period" }
                    upstream.edit { it.editEvent(RUNNER, created.id) { event -> event.copy(name = "Edited elsewhere") } }
                    assertTrue(eventually { tab.guarded(RUNNER, false) { true } })
                    assertFalse(path.confirmMissingAfterUserCheck(tab, confirmed = true))
                    assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, path.review(tab)))
                    assertEquals(1, upstream.writes().size)
                } finally {
                    release.complete(Unit)
                }
            }
        }
}
