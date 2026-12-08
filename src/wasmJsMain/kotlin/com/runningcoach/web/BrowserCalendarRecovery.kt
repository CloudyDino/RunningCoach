package com.runningcoach.web

import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.CalendarEditSession
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.ui.CalendarPendingEdit
import com.runningcoach.ui.CalendarRecovery
import com.runningcoach.ui.CalendarRecoveryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reconciles all athletes' pending calendar operations without resending writes. */
internal class BrowserCalendarRecovery(
    private val ownerId: String,
    private val store: BrowserPreferencesStore,
    private val edits: BrowserCalendarEdits,
    private val session: CalendarEditSession,
) : CalendarRecovery {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(CalendarRecoveryState())
    override val state = mutable.asStateFlow()

    override suspend fun refresh() =
        mutex.withLock {
            runOperation {
                if (store.load(ownerId, setOf(PreferenceResources.DISPLAY)) == null) {
                    mutable.value = CalendarRecoveryState()
                    return@runOperation
                }
                val results = edits.moves.reconcile() + edits.deletes.reconcilePending() + edits.loose.reconcileLooseEdits()
                updatePending(results.mapNotNull(::message).firstOrNull())
            }
        }

    override suspend fun confirmChecked(edit: CalendarPendingEdit) =
        mutex.withLock {
            runOperation {
                val result =
                    if (edit.loose) {
                        edits.loose.confirmCheckedLooseEdit(edit.id)
                    } else if (edit.deletion) {
                        edits.deletes.confirmCheckedDeletion(edit.id)
                    } else {
                        edits.moves.confirmCheckedMove(edit.id)
                    }
                updatePending(message(result))
            }
        }

    private suspend fun updatePending(message: String?) {
        val moves = edits.moves.pendingMoves()
        val deletions = edits.deletes.pendingDeletions()
        val loose = edits.loose.pendingLooseEdits()
        val errors =
            listOfNotNull(
                (moves as? PendingEdits.Failure)?.message,
                (deletions as? PendingEdits.Failure)?.message,
                (loose as? PendingEdits.Failure)?.message,
            )
        val pendingMoves =
            (moves as? PendingEdits.Listed)?.pending.orEmpty().map {
                val workout = it.workoutPuts.firstOrNull { put -> put.workoutId == it.sourceWorkoutId }
                val event = it.eventPuts.firstOrNull { put -> put.slotId == it.sourceWorkoutId }
                val title = workout?.before?.name ?: "Workout ${it.sourceWorkoutId}"
                val from = event?.from?.toString() ?: "unknown date"
                CalendarPendingEdit(it.id, "$title: $from → ${it.destination}", false, it.athleteId)
            }
        val pendingDeletes =
            (deletions as? PendingEdits.Listed)?.pending.orEmpty().map {
                val title =
                    try {
                        session.folderWorkouts(it.folderId).firstOrNull { workout -> workout.id == it.workoutId }?.name
                    } catch (e: IntervalsApiException) {
                        null
                    } ?: "Workout ${it.workoutId}"
                val date = it.deletion?.date ?: "unknown date"
                CalendarPendingEdit(it.id, "$title: delete on $date", true, it.athleteId)
            }
        val pendingLoose =
            (loose as? PendingEdits.Listed)?.pending.orEmpty().map {
                val label =
                    if (it.destination == null) {
                        "Calendar workout: delete on ${it.date}"
                    } else {
                        "Calendar workout: ${it.date} → ${it.destination}"
                    }
                CalendarPendingEdit(it.id, label, it.destination == null, it.athleteId, loose = true)
            }
        mutable.value = CalendarRecoveryState(pendingMoves + pendingDeletes + pendingLoose, message = errors.firstOrNull() ?: message)
    }

    private suspend fun runOperation(block: suspend () -> Unit) {
        mutable.update { it.copy(busy = true, message = null) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Calendar recovery failed: ${e::class.simpleName}")
            mutable.update { it.copy(message = "Could not check earlier calendar changes. Try again before editing.") }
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
