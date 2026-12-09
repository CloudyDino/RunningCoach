package com.runningcoach.web

import com.runningcoach.app.BrowserPlanWriting
import com.runningcoach.app.PlanAbandonResult
import com.runningcoach.app.PlanWriteRecoveryException
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.ui.WebPlanRecovery
import com.runningcoach.ui.WebPlanRecoveryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class BrowserPlanRecovery(
    private val writing: BrowserPlanWriting,
    private val store: BrowserPreferencesStore,
    private val ownerId: String,
) : WebPlanRecovery {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(WebPlanRecoveryState())
    override val state = mutable.asStateFlow()

    override suspend fun refresh(
        athleteId: String,
        preserveFeedback: Boolean,
    ) = mutex.withLock {
        val previous = mutable.value
        runOperation(athleteId) { }
        if (preserveFeedback && mutable.value.message == null) {
            mutable.update { it.copy(message = previous.message, result = previous.result) }
        }
    }

    override suspend fun check(
        id: String,
        athleteId: String,
        retry: Boolean,
    ) = mutex.withLock {
        runOperation(mutable.value.athleteId ?: athleteId) {
            if (mutable.value.athleteId != athleteId) {
                mutable.update { it.copy(message = "Select this athlete before checking or retrying the unfinished plan write.") }
            } else if (writing.pending(athleteId).none { it.id == id }) {
                mutable.update { it.copy(message = "This plan write is no longer pending.") }
            } else {
                val result = writing.writer.resume(id, retry)
                mutable.update { it.copy(result = result) }
            }
        }
    }

    override suspend fun abandon(
        id: String,
        athleteId: String,
    ) = mutex.withLock {
        runOperation(mutable.value.athleteId ?: athleteId) {
            val result =
                if (writing.pending(athleteId).none { it.id == id }) {
                    PlanAbandonResult.NotPending
                } else {
                    writing.writer.abandon(id)
                }
            val message =
                when (result) {
                    is PlanAbandonResult.Abandoned -> result.message
                    is PlanAbandonResult.Failure -> result.message
                    PlanAbandonResult.NotPending -> "This plan write is no longer pending."
                    PlanAbandonResult.Busy -> "Another change is in progress."
                }
            mutable.update { it.copy(message = message) }
        }
    }

    private suspend fun runOperation(
        athleteId: String,
        action: suspend () -> Unit,
    ) {
        mutable.update {
            if (it.athleteId == athleteId) {
                it.copy(busy = true, message = null, result = null)
            } else {
                WebPlanRecoveryState(athleteId = athleteId, busy = true)
            }
        }
        try {
            if (store.load(ownerId, setOf(PreferenceResources.DISPLAY)) == null) {
                mutable.update { it.copy(pending = emptyList()) }
                return
            }
            action()
            val pending = writing.pending()
            mutable.update { it.copy(pending = pending) }
        } catch (e: PlanWriteRecoveryException) {
            mutable.update { it.copy(message = e.message) }
        } catch (e: BrowserStorageException) {
            mutable.update { it.copy(message = "Browser safety history is unavailable; try again.") }
        } catch (e: BrowserPendingWriteException) {
            mutable.update { it.copy(message = e.message) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Plan recovery failed: ${e::class.simpleName}")
            val message =
                if (e.message == "Set your time zone in intervals.icu before editing.") {
                    e.message
                } else {
                    "Could not check the unfinished plan write. Check intervals.icu and try again."
                }
            mutable.update { it.copy(message = message) }
        } finally {
            mutable.update { it.copy(busy = false) }
        }
    }
}
