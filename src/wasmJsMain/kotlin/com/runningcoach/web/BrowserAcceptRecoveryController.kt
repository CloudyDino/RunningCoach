package com.runningcoach.web

import com.runningcoach.app.AcceptService
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
import com.runningcoach.ui.PendingWebAccept
import com.runningcoach.ui.WebAcceptRecovery
import com.runningcoach.ui.WebAcceptRecoveryState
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
) : WebAcceptRecovery {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(WebAcceptRecoveryState())
    override val state = mutable.asStateFlow()

    override suspend fun refresh() =
        mutex.withLock {
            runOperation {
                if (store.load(ownerId, setOf(PreferenceResources.DISPLAY)) == null) {
                    mutable.value = WebAcceptRecoveryState(busy = true)
                    return@runOperation
                }
                val results = accept.reconcile()
                updatePending(results.mapNotNull(::message).firstOrNull())
            }
        }

    override suspend fun confirmChecked(id: String) =
        mutex.withLock {
            runOperation { updatePending(message(accept.confirmCheckedAccept(id))) }
        }

    private suspend fun updatePending(message: String?) {
        when (val listed = accept.pendingAccepts()) {
            is PendingEdits.Failure -> mutable.update { it.copy(message = listed.message) }
            is PendingEdits.Listed ->
                mutable.update {
                    it.copy(
                        pending =
                            listed.pending.map { pending ->
                                PendingWebAccept(
                                    pending.id,
                                    pending.athleteId,
                                    pending.workoutPut?.before?.name ?: "Workout ${pending.workoutId}",
                                )
                            },
                        message = message,
                    )
                }
        }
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
