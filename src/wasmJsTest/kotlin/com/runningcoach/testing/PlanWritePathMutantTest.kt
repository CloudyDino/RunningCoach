package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanWriteRecovery
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Deliberately unsafe variants of the browser plan write, each of which a scenario of [PlanWritePathTest] must catch,
 * so a green run means something.
 */
class PlanWritePathMutantTest {
    private suspend fun catches(block: suspend () -> Unit) {
        assertFailsWith<AssertionError> { block() }
    }

    /** Reads a sent request as never sent, so a fresh attempt sends its step again while the first is in flight. */
    @Test
    fun forgetsTheRequestInFlight() =
        runHarnessTest(10.minutes) {
            val unsafe = PlanReplacePath(recovery = { Translated(BrowserPlanWriteRecovery(it), onRead = { p -> p.copy(sent = false) }) })
            catches { PlanWriteScenarios.replace(unsafe).everyInFlightRequestBlocksAFreshAttemptUntilItLands() }
        }

    /** Records progress but never that a request is about to be sent, so a crash loses the request in flight. */
    @Test
    fun recordsProgressOnlyAfterEachRequest() =
        runHarnessTest(10.minutes) {
            val unsafe = PlanReplacePath(recovery = { Translated(BrowserPlanWriteRecovery(it), onWrite = { p -> p.copy(sent = false) }) })
            catches { WritePathMatrix(unsafe).crashAfterCommitIsRecordedAndReconciled() }
        }

    /** Sends an unresolved request again without the user's confirmation that they checked intervals.icu. */
    @Test
    fun retriesWithoutConfirmation() =
        runHarnessTest(10.minutes) {
            catches { PlanWriteScenarios.replace(PlanReplacePath(retry = true)).everyInFlightRequestBlocksAFreshAttemptUntilItLands() }
        }

    /** Reports a write whose last request may still arrive as plainly failed. */
    @Test
    fun reportsAnUnresolvedWriteAsFailed() =
        runHarnessTest(10.minutes) {
            catches {
                WritePathMatrix(
                    PlanReplacePath(uncertainAsFailed = true),
                ).everyLandedWriteWithALostResponseIsReconciledOrUncertain()
            }
        }

    /** Reserves only its own intent and record, leaving the replaced plan, its events and the new folder open. */
    @Test
    fun reservesOnlyItsOwnIntent() =
        runHarnessTest {
            catches { PlanWriteScenarios.replace(PlanReplacePath(recovery = ::NarrowPlanWriteRecovery)).reservesEverythingItMayTouch() }
        }
}

/** [delegate] with what the writer reads ([onRead]) or stores ([onWrite]) altered, keeping the journal consistent. */
private class Translated(
    private val delegate: PlanWriteRecovery,
    private val onRead: (PendingPlanWrite) -> PendingPlanWrite = { it },
    private val onWrite: (PendingPlanWrite) -> PendingPlanWrite = { it },
) : PlanWriteRecovery {
    private val stored = mutableMapOf<PendingPlanWrite, PendingPlanWrite>()

    private fun real(seen: PendingPlanWrite) = stored[seen] ?: seen

    override suspend fun pending(): List<PendingPlanWrite> =
        delegate.pending().map { actual -> onRead(actual).also { stored[it] = actual } }

    override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite? = delegate.begin(draft)

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean {
        val actual = onWrite(next)
        return delegate.update(real(previous), actual).also { if (it) stored[next] = actual }
    }

    override suspend fun finish(pending: PendingPlanWrite): Boolean = delegate.finish(real(pending))

    override suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T = delegate.withPending(real(pending), block)
}

/** The browser recovery reserving only the write's own intent and, once it exists, the new folder's record. */
private class NarrowPlanWriteRecovery(
    private val journal: BrowserWriteJournal,
) : PlanWriteRecovery {
    override suspend fun pending() = journal.pending().filter { it.operation == OPERATION }.map { decode(it.details) }

    override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite? =
        draft.copy(id = Uuid.random().toString()).takeIf { journal.begin(record(it)) }

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ) = journal.expand(record(previous), record(next))

    override suspend fun finish(pending: PendingPlanWrite) = journal.finish(record(pending))

    override suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun decode(details: String) = Json.decodeFromString(PendingPlanWrite.serializer(), details)

    private fun record(pending: PendingPlanWrite) =
        BrowserScopedWriteIntent(
            pending.id,
            OPERATION,
            listOf(WriteReservations.eventIntent(pending.athleteId, pending.id)) +
                listOfNotNull(pending.folderId?.let { BrowserPreferenceResources.plan(it.toString()) }),
            Json.encodeToString(PendingPlanWrite.serializer(), pending),
        )

    private companion object {
        const val OPERATION = "plan-write"
    }
}
