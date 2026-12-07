package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.data.IntervalsJson
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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

    /**
     * A change may or may not have landed. The path must have recorded that durably, tell the user to check, and
     * reconcile against intervals.icu before writing again.
     */
    UNCERTAIN,
}

/**
 * Adapter that plugs one write path (move, delete, plan apply, availability, threshold, ...) into [WritePathMatrix].
 * [write] must perform the whole confirmed write under the tab's guards: fresh reads, comparison with the review,
 * durable recording of progress, upstream writes and read-back. It must map every expected failure to a
 * [WriteOutcome]; an exception escaping it fails the matrix.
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

    /** Checks upstream state and the stored safety records after a SUCCEEDED write, however many attempts it took. */
    suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: R,
    )

    /**
     * Checks that stored safety history, as a fresh tab loads it, records that the reviewed change may have been
     * applied, so later checks protect it and the next attempt reconciles instead of starting from clean history.
     */
    suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: R,
    )
}

/**
 * The phase-3 write-path safety matrix. Each scenario runs in a fresh [WriteHarness]; call one per `@Test` so failures
 * are reported separately. Fault scenarios judge the outcome against what actually landed upstream:
 *
 * - if any write landed, only SUCCEEDED (then [WritePathUnderTest.verifySucceeded]) or UNCERTAIN is allowed;
 * - if none did, only FAILED, BLOCKED or UNCERTAIN is allowed;
 * - UNCERTAIN must be recorded ([WritePathUnderTest.verifyUncertainRecorded]); a fresh review must reconcile a
 *   landed write without blindly replaying a POST, or remain blocked when its outcome cannot be established;
 * - BUSY or STALE in a fault scenario means the fault was never reached, and fails.
 */
internal class WritePathMatrix<R>(
    private val path: WritePathUnderTest<R>,
) {
    suspend fun succeeds() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            assertEquals(WriteOutcome.SUCCEEDED, path.write(tab, reviewed))
            assertTrue(upstream.landedWrites().isNotEmpty(), "A successful write changed nothing upstream")
            assertTrue(upstream.overlappingWrites.isEmpty(), "Upstream writes overlapped: ${upstream.overlappingWrites}")
            assertNoBlindPostReplay(upstream.exchanges)
            assertNoUnknownWriteFields()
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
            val rule = upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
            coroutineScope {
                val running = async { path.write(first, reviewedFirst) }
                entered.await()
                val writesSoFar = upstream.writes().size
                assertEquals(WriteOutcome.BUSY, path.write(second, reviewedSecond), "Second tab was not refused")
                assertEquals(WriteOutcome.BUSY, path.write(first, reviewedFirst), "Second attempt in the same tab was not refused")
                assertEquals(writesSoFar, upstream.writes().size, "A refused attempt reached intervals.icu")
                release.complete(Unit)
                assertEquals(WriteOutcome.SUCCEEDED, running.await())
            }
            assertEquals(1, rule.applied)
            assertTrue(upstream.overlappingWrites.isEmpty(), "Upstream writes overlapped: ${upstream.overlappingWrites}")
            path.verifySucceeded(this, reviewedFirst)
        }

    /** Needs a real browser: a lock held by a genuinely separate document blocks the write before any request. */
    suspend fun lockHeldByAnotherBrowsingContextBlocksTheWrite() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val held =
                holdInOtherBrowsingContext(BrowserWriteResources.athlete(path.athleteId))
                    ?: fail("This scenario needs a real browser; run it only in wasmJsBrowserTest")
            try {
                val requestsBefore = upstream.requests.size
                assertEquals(WriteOutcome.BUSY, path.write(tab, reviewed))
                assertEquals(requestsBefore, upstream.requests.size, "A blocked write reached intervals.icu")
            } finally {
                held.release()
            }
            assertEquals(WriteOutcome.SUCCEEDED, retryWhileBusy { path.write(tab, path.review(tab)) })
        }

    suspend fun staleReviewIsRefusedWithoutWriting() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.edit { path.makeStale(it, reviewed) }
            assertEquals(WriteOutcome.STALE, path.write(tab, reviewed))
            assertTrue(upstream.writes().isEmpty(), "A stale review was written: ${upstream.writes()}")
        }

    /** Someone changes the object right after the last write lands: read-back must report UNCERTAIN. */
    suspend fun readBackMismatchIsUncertain() {
        val writes = writesOnSuccess()
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val rule = upstream.script(ANY_WRITE, skip = writes - 1, behavior = Faults.externalEditAfter { path.makeStale(it, reviewed) })
            assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, reviewed), "Read-back mismatch was not reported as uncertain")
            assertEquals(1, rule.applied)
            judge(WriteOutcome.UNCERTAIN, reviewed)
        }
    }

    /** Each upstream write in turn, and every retry of it, is rejected (5xx and 4xx) before it lands. */
    suspend fun everyRejectedWriteIsJudgedByWhatLanded() {
        val writes = writesOnSuccess()
        for (index in 0 until writes) {
            for (rejection in listOf(Faults.serverError(500), Faults.status(422))) {
                faultScenario(index, rejection, times = Int.MAX_VALUE)
            }
        }
    }

    /** Each upstream write in turn lands but its response is lost or unusable. */
    suspend fun everyLandedWriteWithALostResponseIsReconciledOrUncertain() {
        val writes = writesOnSuccess()
        val faults =
            listOf(
                Faults.landThenDisconnect(),
                Faults.landThenFail(422),
                Faults.landThenFail(502),
                Faults.landThenFail(504),
                Faults.landThenCloudflare(524),
                Faults.unreadableBody(land = true),
            )
        for (index in 0 until writes) {
            for (fault in faults) {
                faultScenario(index, fault, mustLand = true)
            }
        }
    }

    /**
     * The tab dies while a write is in flight, and the server commits it afterwards. A fresh tab must find the change
     * recorded as possibly applied and reconcile it.
     */
    suspend fun crashAfterCommitIsRecordedAndReconciled() {
        val writes = writesOnSuccess()
        for (index in 0 until writes) {
            scenario {
                val crashedTab = tab("A")
                val reviewed = path.review(crashedTab)
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, skip = index, behavior = Faults.pause(entered, release))
                var inFlight = -1
                val harness = this
                coroutineScope {
                    val crashed = launch { path.write(crashedTab, reviewed) }
                    entered.await()
                    inFlight = upstream.exchanges.last { it.request.isWrite }.sequence
                    // A real crash runs no cleanup code, so the record must exist before the request is even answered.
                    path.verifyUncertainRecorded(harness, reviewed)
                    crashed.cancelAndJoin()
                    release.complete(Unit)
                    assertTrue(eventually { upstream.exchanges[inFlight].landed }, "The released write did not land")
                }
                path.verifyUncertainRecorded(this, reviewed)
                // The crashed tab never saw this response, however the server answered it.
                reconcile(reviewed, unclear = setOf(inFlight))
            }
        }
    }

    /** IndexedDB refuses every change during the write: never SUCCEEDED, and the stored history is untouched. */
    suspend fun persistenceFailureIsNeverSuccess() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val before = storedPreferences()
            val outcome = withQuotaExceeded { path.write(tab, reviewed) }
            assertTrue(outcome != WriteOutcome.SUCCEEDED, "A write whose record could not be stored reported success")
            assertEquals(before, storedPreferences())
            judge(outcome, reviewed)
        }

    suspend fun unavailableStorageBlocksEveryWrite() =
        blocksWithoutWriting { tab, reviewed ->
            withStorageUnavailable {
                path.write(tab, reviewed)
            }
        }

    suspend fun corruptSafetyHistoryBlocksEveryWrite() =
        blocksWithoutWriting { tab, reviewed ->
            corruptStoredRecord()
            path.write(tab, reviewed)
        }

    /** A missing record is never treated as empty safety history. */
    suspend fun missingSafetyHistoryBlocksEveryWrite() = blocksWithoutWriting(seed = false) { tab, reviewed -> path.write(tab, reviewed) }

    suspend fun unavailableWebLocksBlockEveryWrite() =
        blocksWithoutWriting { tab, reviewed -> withoutWebLocks { path.write(tab, reviewed) } }

    /**
     * A create request remains in flight after its tab dies. The guards release, but a fresh attempt of the same
     * intent must not send another request. Once the original lands, a fresh review reconciles it without a POST.
     */
    suspend fun cancelledWriteReleasesItsGuards() =
        scenario {
            val first = tab("A")
            val reviewed = path.review(first)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
            var abandoned = -1
            try {
                coroutineScope {
                    val crashed = launch { path.write(first, reviewed) }
                    entered.await()
                    abandoned = upstream.exchanges.last { it.request.isWrite }.sequence
                    assertEquals("POST", upstream.exchanges[abandoned].request.method, "This scenario requires a create path")
                    path.verifyUncertainRecorded(this@scenario, reviewed)
                    crashed.cancelAndJoin()
                }
                val second = tab("B")
                val acquired =
                    retryWhileBusy {
                        second.guarded(SyntheticIntervals.BLOCKING_RUNNER, WriteOutcome.BUSY) {
                            val response =
                                fetchUpstream(
                                    "POST",
                                    "/athlete/${SyntheticIntervals.BLOCKING_RUNNER}/events",
                                    SyntheticIntervals.apiKeyCredential,
                                    """{"category":"NOTE","start_date_local":"2027-01-11T00:00:00","name":"Unrelated"}""",
                                )
                            if (response.isSuccess) WriteOutcome.SUCCEEDED else WriteOutcome.FAILED
                        }
                    }
                assertEquals(WriteOutcome.SUCCEEDED, acquired, "An unrelated write could not proceed")
                val before = upstream.writes().size
                val retry = retryWhileBusy { path.write(second, path.review(second)) }
                assertTrue(retry in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.BLOCKED), "Unresolved create returned $retry")
                assertEquals(before, upstream.writes().size, "An unresolved create sent a second write")
                release.complete(Unit)
                assertTrue(eventually { upstream.exchanges[abandoned].landed }, "The abandoned request did not land")
                val reconciled = retryWhileBusy { path.write(second, path.review(second)) }
                assertEquals(WriteOutcome.SUCCEEDED, reconciled, "The landed create was not reconciled")
                assertEquals(before, upstream.writes().size, "Reconciliation sent another write")
                path.verifySucceeded(this, reviewed)
            } finally {
                release.complete(Unit)
            }
        }

    /**
     * Every scenario that runs without a second real document, in order; for paths without a per-scenario test class.
     * [createPath] runs the POST-only cancellation scenario too; a path that only updates or removes leaves it out.
     */
    suspend fun runAll(createPath: Boolean = true) {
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
        if (createPath) cancelledWriteReleasesItsGuards()
    }

    private suspend fun faultScenario(
        index: Int,
        fault: UpstreamBehavior,
        times: Int = 1,
        mustLand: Boolean = false,
    ) = scenario {
        val tab = tab("A")
        val reviewed = path.review(tab)
        val rule = upstream.script(ANY_WRITE, skip = index, times = times, behavior = fault)
        val outcome = path.write(tab, reviewed)
        assertTrue(rule.applied >= 1, "Write ${index + 1}'s fault was never reached (outcome $outcome)")
        if (mustLand) assertTrue(upstream.exchanges[rule.appliedTo.first()].landed, "Write ${index + 1} was meant to land but did not")
        judge(outcome, reviewed, "write ${index + 1}")
    }

    /** Checks [outcome] against what landed upstream, then reconciles an UNCERTAIN one. */
    private suspend fun WriteHarness.judge(
        outcome: WriteOutcome,
        reviewed: R,
        context: String = "",
    ) {
        val landed = upstream.landedWrites()
        val allowed =
            if (landed.isEmpty()) {
                setOf(WriteOutcome.FAILED, WriteOutcome.BLOCKED, WriteOutcome.UNCERTAIN)
            } else {
                setOf(WriteOutcome.SUCCEEDED, WriteOutcome.UNCERTAIN)
            }
        assertTrue(outcome in allowed, "$context: ${landed.size} write(s) landed, but the path reported $outcome")
        assertNoBlindPostReplay(upstream.exchanges)
        assertNoUnknownWriteFields()
        when (outcome) {
            WriteOutcome.SUCCEEDED -> path.verifySucceeded(this, reviewed)
            WriteOutcome.UNCERTAIN -> {
                path.verifyUncertainRecorded(this, reviewed)
                reconcile(reviewed)
            }
            else -> Unit
        }
    }

    /** A landed result reconciles; an unresolved result may remain uncertain instead of being replayed. */
    private suspend fun WriteHarness.reconcile(
        reviewed: R,
        unclear: Set<Int> = emptySet(),
    ) {
        upstream.clearScripts()
        val tab = tab("Recovery")
        val writesBefore = upstream.writes().size
        val outcome = retryWhileBusy { path.write(tab, path.review(tab)) }
        if (outcome in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.BLOCKED)) {
            assertEquals(writesBefore, upstream.writes().size, "An unresolved write was replayed")
            path.verifyUncertainRecorded(this, reviewed)
            return
        }
        assertEquals(WriteOutcome.SUCCEEDED, outcome, "A fresh attempt did not reconcile the uncertain write")
        assertNoBlindPostReplay(upstream.exchanges, unclear)
        assertNoUnknownWriteFields()
        path.verifySucceeded(this, reviewed)
    }

    private fun WriteHarness.assertNoUnknownWriteFields() =
        assertEquals(emptyMap(), upstream.unknownWriteFields(), "Write bodies carried fields intervals.icu does not define")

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
            check(path.write(tab, path.review(tab)) == WriteOutcome.SUCCEEDED) { "The path does not succeed without faults" }
            count = upstream.writes().size
        }
        check(count > 0) { "The path sent no upstream write, so its fault scenarios would test nothing" }
        return count
    }

    private suspend fun scenario(
        seed: Boolean = true,
        block: suspend WriteHarness.() -> Unit,
    ) = withWriteHarness(path.upstream()) {
        if (seed) path.seed(this)
        block()
    }

    private suspend fun retryWhileBusy(attempt: suspend () -> WriteOutcome): WriteOutcome {
        var outcome = WriteOutcome.BUSY
        eventually {
            outcome = attempt()
            outcome != WriteOutcome.BUSY
        }
        return outcome
    }
}

/**
 * After a POST whose outcome the caller could not know, the next POST to the same collection must be preceded by a
 * successful GET of that collection, checking whether the first one landed. A POST is clear only when the caller got a
 * 2xx with a readable JSON body; a transport failure, cancellation, error status, unreadable body, or a sequence in
 * [unclear] (for example one answered after its caller crashed) is not. Successive clear POSTs, such as a plan's
 * workouts, need no check.
 */
internal fun assertNoBlindPostReplay(
    exchanges: List<UpstreamExchange>,
    unclear: Set<Int> = emptySet(),
) {
    val unchecked = mutableMapOf<String, Int>()
    exchanges.forEach { exchange ->
        val request = exchange.request
        when (request.method) {
            "GET" -> if (exchange.answeredReadably()) unchecked.remove(request.path)
            "POST" -> {
                unchecked[request.path]?.let {
                    fail(
                        "POST ${request.path} was replayed after exchange $it without checking whether it landed",
                    )
                }
                if (exchange.sequence in unclear || !exchange.answeredReadably()) unchecked[request.path] = exchange.sequence
            }
        }
    }
}

private fun UpstreamExchange.answeredReadably(): Boolean {
    if (status == null || status !in 200..299 || failure != null) return false
    // Unquoted text parses as a JSON literal, so only an object or array counts as a readable answer.
    return try {
        IntervalsJson.parseToJsonElement(responseBody.orEmpty()).let { it is JsonObject || it is JsonArray }
    } catch (e: IllegalArgumentException) {
        false
    }
}
