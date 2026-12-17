package com.runningcoach.web

import com.runningcoach.app.AcceptService
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
import com.runningcoach.ui.AcceptPendingRecovery
import com.runningcoach.ui.AcceptPendingRecoveryState
import com.runningcoach.ui.PendingAccept
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class BrowserAcceptRecoveryController(
    private val ownerId: String,
    private val store: BrowserPreferencesStore,
    private val accept: AcceptService,
) : AcceptPendingRecovery {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(AcceptPendingRecoveryState())
    override val state = mutable.asStateFlow()

    override suspend fun refresh() =
        mutex.withLock {
            runOperation {
                if (store.load(ownerId, setOf(PreferenceResources.DISPLAY)) == null) {
                    mutable.value = AcceptPendingRecoveryState(busy = true)
                    return@runOperation
                }
                val results = accept.reconcile() + accept.reconcileAcceptBatches()
                updatePending(results.mapNotNull(::message).firstOrNull())
            }
        }

    override suspend fun confirmChecked(id: String) =
        mutex.withLock {
            runOperation {
                val isBatch =
                    when (val batches = accept.pendingAcceptBatches()) {
                        is PendingEdits.Failure -> return@runOperation updatePending(batches.message)
                        is PendingEdits.Listed -> batches.pending.any { it.id == id }
                    }
                val result =
                    if (isBatch) accept.confirmCheckedAcceptBatch(id) else accept.confirmCheckedAccept(id)
                updatePending(message(result))
            }
        }

    private suspend fun updatePending(message: String?) {
        val accepts = accept.pendingAccepts()
        val batches = accept.pendingAcceptBatches()
        val error =
            (accepts as? PendingEdits.Failure)?.message
                ?: (batches as? PendingEdits.Failure)?.message
        val pending =
            (accepts as? PendingEdits.Listed)?.pending.orEmpty().map {
                PendingAccept(it.id, it.athleteId, it.workoutPut?.before?.name ?: "Workout ${it.workoutId}")
            } +
                (batches as? PendingEdits.Listed)?.pending.orEmpty().map {
                    val label =
                        when {
                            it.workoutIds.isNotEmpty() -> "Week Accept (${it.workoutIds.size} workouts)"
                            it.eventIds.size == 1 -> "Calendar workout ${it.eventIds.single()}"
                            else -> "Calendar workouts (${it.eventIds.size})"
                        }
                    PendingAccept(it.id, it.athleteId, label)
                }
        mutable.update { it.copy(pending = pending, message = error ?: message) }
    }

    private suspend fun runOperation(block: suspend () -> Unit) {
        mutable.update { it.copy(busy = true, message = null) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Accept recovery failed: ${e::class.simpleName}")
            mutable.update { it.copy(message = "Could not check earlier suggestion changes. Try again before editing.") }
        } finally {
            mutable.update { it.copy(busy = false) }
        }
    }

    private fun message(result: PendingEditResult): String? =
        when (result) {
            is PendingEditResult.Unresolved -> result.message
            is PendingEditResult.Failure -> result.message
            is PendingEditResult.Checked -> result.message
            PendingEditResult.Busy -> "Another change is in progress. Try checking again."
            PendingEditResult.NotPending -> "This change is no longer pending."
            PendingEditResult.Released, PendingEditResult.Settled -> null
        }
}
