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
                    val before = upstream.writes().size
                    assertEquals(WriteOutcome.UNCERTAIN, path.write(second, path.review(second)))
                    assertEquals(before, upstream.writes().size)
                } finally {
                    release.complete(Unit)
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
            }
        }
}
