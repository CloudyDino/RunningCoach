package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** What a guarded write path reported; adapters map each service's own result type onto these. */
internal enum class WriteOutcome {
    /** Written, durably recorded and verified by read-back. */
    SUCCEEDED,

    /** Another write for the same athlete or library is in progress, in this tab or another. */
    BUSY,

    /** The reviewed snapshot no longer matches a fresh read; nothing was written. */
    STALE,

    /** A precondition (safety history, storage, cross-tab locking) is unavailable; nothing was written. */
    BLOCKED,

    /** Nothing changed upstream, as far as the path can tell. */
    FAILED,

    /** A change may or may not have landed; the user must be told to check and the path must reconcile before retrying. */
    UNCERTAIN,
}

/**
 * Adapter that plugs one write path (move, delete, plan apply, availability, threshold, ...) into [WritePathMatrix].
 * [write] must perform the whole confirmed write under the tab's guards: fresh reads, comparison with the review,
 * upstream writes, durable recording and read-back.
 */
internal interface WritePathUnderTest<R> {
    /** The athlete whose calendar or settings the path changes. */
    val athleteId: String

    /** Synthetic upstream state for each scenario; defaults to [SyntheticIntervals]. */
    fun upstream(): FakeIntervalsUpstream = SyntheticIntervals.upstream()

    /** Stores whatever safety history the path needs before the user reviews anything. */
    suspend fun seed(harness: WriteHarness)

    /** Reads what the user is shown and confirms. */
    suspend fun review(tab: HarnessTab): R

    suspend fun write(
        tab: HarnessTab,
        reviewed: R,
    ): WriteOutcome

    /** An external change to the reviewed objects; applied after review it must make [write] return STALE. */
    fun makeStale(
        state: UpstreamState,
        reviewed: R,
    ): UpstreamState

    /** Checks upstream state and the stored safety records after a SUCCEEDED write. */
    suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: R,
    )
}

/**
 * The phase-3 write-path safety matrix. Each scenario runs in a fresh [WriteHarness]; call one per `@Test` so failures
 * are reported separately. A scenario that needs a real browser returns early in Node.
 */
internal class WritePathMatrix<R>(
    private val path: WritePathUnderTest<R>,
) {
    suspend fun succeeds() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            assertEquals(WriteOutcome.SUCCEEDED, attempt(tab, reviewed))
            assertTrue(upstream.writes().isNotEmpty(), "A successful write sent no upstream write")
            assertTrue(upstream.overlappingWrites.isEmpty(), "Upstream writes overlapped: ${upstream.overlappingWrites}")
            assertNoBlindPostReplay(upstream.requests)
            path.verifySucceeded(this, reviewed)
        }

    /** A second tab, and a second attempt in the same tab, are refused while the first write is mid-flight. */
    suspend fun concurrentWritesInTwoTabsCannotOverlap() =
        scenario {
            val first = tab("A")
            val second = tab("B")
            val reviewedFirst = path.review(first)
            val reviewedSecond = path.review(second)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
            coroutineScope {
                val running = async { attempt(first, reviewedFirst) }
                entered.await()
                val writesSoFar = upstream.writes().size
                assertEquals(WriteOutcome.BUSY, attempt(second, reviewedSecond), "Second tab was not refused")
                assertEquals(WriteOutcome.BUSY, attempt(first, reviewedFirst), "Second attempt in the same tab was not refused")
                assertEquals(writesSoFar, upstream.writes().size, "A refused attempt reached intervals.icu")
                release.complete(Unit)
                assertEquals(WriteOutcome.SUCCEEDED, running.await())
            }
            assertTrue(upstream.overlappingWrites.isEmpty(), "Upstream writes overlapped: ${upstream.overlappingWrites}")
        }

    /** Chrome only: a lock held by a genuinely separate document blocks the write before any upstream request. */
    suspend fun lockHeldByAnotherBrowsingContextBlocksTheWrite() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val held = holdInOtherBrowsingContext(BrowserWriteResources.athlete(path.athleteId)) ?: return@scenario
            try {
                val requestsBefore = upstream.requests.size
                assertEquals(WriteOutcome.BUSY, attempt(tab, reviewed))
                assertEquals(requestsBefore, upstream.requests.size, "A blocked write reached intervals.icu")
            } finally {
                held.release()
            }
            assertTrue(eventually { attempt(tab, path.review(tab)) == WriteOutcome.SUCCEEDED })
        }

    suspend fun staleReviewIsRefusedWithoutWriting() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.edit { path.makeStale(it, reviewed) }
            assertEquals(WriteOutcome.STALE, attempt(tab, reviewed))
            assertTrue(upstream.writes().isEmpty(), "A stale review was written: ${upstream.writes()}")
        }

    /** Someone changes the object right after the write lands: read-back must not report success. */
    suspend fun readBackMismatchIsNotSuccess() {
        val writes = writesOnSuccess()
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, skip = writes - 1, behavior = Faults.externalEditAfter { path.makeStale(it, reviewed) })
            val outcome = attempt(tab, reviewed)
            assertTrue(outcome in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.FAILED), "Read-back mismatch reported $outcome")
        }
    }

    /** Fails each upstream write in turn (and every retry of it) before it lands. */
    suspend fun everyRejectedWriteStopsWithoutSuccess() {
        repeat(writesOnSuccess()) { index ->
            scenario {
                val tab = tab("A")
                val reviewed = path.review(tab)
                upstream.script(ANY_WRITE, skip = index, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                val outcome = attempt(tab, reviewed)
                assertTrue(outcome != WriteOutcome.SUCCEEDED, "Write ${index + 1} was rejected but the path reported success")
                assertNoBlindPostReplay(upstream.requests)
            }
        }
    }

    /** Each upstream write in turn lands but its response is lost: the path must not claim nothing happened. */
    suspend fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() {
        repeat(writesOnSuccess()) { index ->
            scenario {
                val tab = tab("A")
                val reviewed = path.review(tab)
                upstream.script(ANY_WRITE, skip = index, behavior = Faults.landThenDisconnect())
                val outcome = attempt(tab, reviewed)
                assertTrue(
                    outcome in setOf(WriteOutcome.SUCCEEDED, WriteOutcome.UNCERTAIN),
                    "Write ${index + 1} landed but the path reported $outcome",
                )
                assertNoBlindPostReplay(upstream.requests)
            }
        }
    }

    /** IndexedDB refuses every change during the write: never SUCCEEDED, and the stored history is untouched. */
    suspend fun persistenceFailureIsNeverSuccess() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val before = storedPreferences()
            val outcome = withQuotaExceeded { attempt(tab, reviewed) }
            assertTrue(outcome != WriteOutcome.SUCCEEDED, "A write whose record could not be stored reported success")
            assertEquals(before, storedPreferences())
        }

    suspend fun unavailableStorageBlocksEveryWrite() =
        blocksWithoutWriting { tab, reviewed -> withStorageUnavailable { attempt(tab, reviewed) } }

    suspend fun corruptSafetyHistoryBlocksEveryWrite() =
        blocksWithoutWriting { tab, reviewed ->
            corruptStoredRecord()
            attempt(tab, reviewed)
        }

    /** A missing record is never treated as empty safety history. */
    suspend fun missingSafetyHistoryBlocksEveryWrite() = blocksWithoutWriting(seed = false) { tab, reviewed -> attempt(tab, reviewed) }

    suspend fun unavailableWebLocksBlockEveryWrite() = blocksWithoutWriting { tab, reviewed -> withoutWebLocks { attempt(tab, reviewed) } }

    /** A tab that dies mid-request releases its locks; a fresh review in another tab can then write. */
    suspend fun cancelledWriteReleasesItsGuards() =
        scenario {
            val first = tab("A")
            val reviewed = path.review(first)
            val entered = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, behavior = Faults.pause(entered, CompletableDeferred<Unit>()))
            coroutineScope {
                val crashed = launch { attempt(first, reviewed) }
                entered.await()
                crashed.cancelAndJoin()
            }
            val second = tab("B")
            // The abandoned request is still in flight upstream, as after a real crash: only a fresh review may write.
            assertTrue(eventually { attempt(second, path.review(second)) != WriteOutcome.BUSY }, "Locks were not released")
        }

    private suspend fun blocksWithoutWriting(
        seed: Boolean = true,
        block: suspend WriteHarness.(HarnessTab, R) -> WriteOutcome,
    ) = scenario(seed) {
        val tab = tab("A")
        val reviewed = path.review(tab)
        val outcome = block(tab, reviewed)
        assertTrue(outcome in setOf(WriteOutcome.BLOCKED, WriteOutcome.FAILED), "Expected the write to be blocked, was $outcome")
        assertTrue(upstream.writes().isEmpty(), "A blocked write reached intervals.icu: ${upstream.writes()}")
    }

    private suspend fun writesOnSuccess(): Int {
        var count = 0
        scenario {
            val tab = tab("A")
            check(attempt(tab, path.review(tab)) == WriteOutcome.SUCCEEDED) { "The path does not succeed without faults" }
            count = upstream.writes().size
        }
        return count
    }

    private suspend fun scenario(
        seed: Boolean = true,
        block: suspend WriteHarness.() -> Unit,
    ) = withWriteHarness(path.upstream()) {
        if (seed) path.seed(this)
        block()
    }

    /** Maps an exception escaping the path to FAILED so blocked-path scenarios can accept it; assertion errors propagate. */
    private suspend fun attempt(
        tab: HarnessTab,
        reviewed: R,
    ): WriteOutcome =
        try {
            path.write(tab, reviewed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssertionError) {
            throw e
        } catch (e: Exception) {
            WriteOutcome.FAILED
        }
}

/** An identical POST may be sent again only after a GET has checked whether the first one landed. */
internal fun assertNoBlindPostReplay(requests: List<UpstreamRequest>) {
    requests.forEachIndexed { index, request ->
        if (request.method != "POST") return@forEachIndexed
        val previous = requests.subList(0, index).indexOfLast { it.method == "POST" && it.path == request.path && it.body == request.body }
        if (previous >= 0 && requests.subList(previous + 1, index).none { it.method == "GET" }) {
            fail("POST ${request.path} was replayed without checking whether it had landed")
        }
    }
}
