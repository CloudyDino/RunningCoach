package com.runningcoach.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A change made on one screen that others react to. */
sealed interface AppEvent {
    /** A calendar workout was moved, swapped or deleted, or its write may have gone through. */
    data object CalendarEdited : AppEvent

    /** A sick, injured or holiday entry was added, changed or deleted on the calendar. */
    data object SpansChanged : AppEvent

    /** Time off or an injury report changed in Settings: an entry, an away period or a report. */
    data object TimeOffChanged : AppEvent

    /** The plan builder wrote a plan (it may also have applied it: [PlanApplied]). */
    data object PlanWritten : AppEvent

    /** A write may have changed which plan [athleteId] has applied; [folderId] is the one it applied, null when unknown. */
    data class PlanApplied(
        val athleteId: String,
        val folderId: Long?,
    ) : AppEvent

    /** A Realign card was applied or rejected. */
    data object RealignChanged : AppEvent

    /** A suggestion was accepted, rejected or saved (a goal, a threshold, an Away revision). */
    data object SuggestionWritten : AppEvent

    /** A user explicitly checked or released an unfinished write, so dependent reads may run once more. */
    data object RecoverySettled : AppEvent
}

/**
 * The session's changes, delivered to every listener synchronously, on the emitting thread, in the order subscribed, so
 * a screen marked out of date by a change is marked before the change's own write returns.
 */
class AppEvents {
    private val listeners = MutableStateFlow<List<(AppEvent) -> Unit>>(emptyList())

    /** Calls [listener] with every later event; the returned function stops it. */
    fun subscribe(listener: (AppEvent) -> Unit): () -> Unit {
        listeners.update { it + listener }
        return { listeners.update { list -> list - listener } }
    }

    fun emit(event: AppEvent) = listeners.value.forEach { it(event) }
}
