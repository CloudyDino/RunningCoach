package com.runningcoach.web

import com.runningcoach.app.PlanDetailsCheckResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.ui.PendingWrite
import com.runningcoach.ui.PendingWrites
import com.runningcoach.ui.PendingWritesState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class BrowserDetailsRecovery(
    private val writer: PlanDetailsWriter,
    private val selected: () -> String,
) : PendingWrites {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(PendingWritesState())
    override val state = mutable.asStateFlow()

    override suspend fun refresh() = mutex.withLock { runOperation { list(null) } }

    override suspend fun check(write: PendingWrite) =
        mutex.withLock {
            runOperation {
                if (write.athleteId == selected()) {
                    list("Compare this plan's details in intervals.icu; the earlier request could still arrive.")
                }
            }
        }

    override suspend fun release(write: PendingWrite) =
        mutex.withLock {
            runOperation {
                if (write.athleteId != selected()) return@runOperation
                val pending = writer.pending().singleOrNull { it.id == write.id && it.athleteId == write.athleteId }
                val message =
                    when (val result = pending?.let { writer.confirmChecked(it) }) {
                        null, PlanDetailsCheckResult.NotPending -> "This change is no longer pending."
                        PlanDetailsCheckResult.Busy -> "Another change is in progress. Try again."
                        is PlanDetailsCheckResult.Checked -> result.message
                        is PlanDetailsCheckResult.Failure -> result.message
                    }
                list(message)
            }
        }

    private suspend fun list(message: String?) {
        val pending = writer.pending()
        mutable.update {
            it.copy(
                pending = pending.map { item -> PendingWrite(item.id, item.athleteId, "Plan folder ${item.folderId}") },
                message = message,
            )
        }
    }

    private suspend fun runOperation(block: suspend () -> Unit) {
        mutable.update { it.copy(busy = true, message = null) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Plan details recovery failed: ${e::class.simpleName}")
            mutable.update { it.copy(message = "Could not check earlier plan-details changes. Try again.") }
        } finally {
            mutable.update { it.copy(busy = false) }
        }
    }
}
