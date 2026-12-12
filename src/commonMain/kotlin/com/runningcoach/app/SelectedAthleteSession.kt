package com.runningcoach.app

import com.runningcoach.data.IntervalsClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

/** One selected-athlete change, including the epoch that distinguishes A→B→A. */
data class AthleteSelectionChange(
    val athleteId: String,
    val epoch: Long,
)

/** The selected athlete and write gate used by an availability edit. */
interface SelectedAthleteSession {
    val client: IntervalsClient
    val selectedAthleteId: StateFlow<String>
    val selectionEpoch: Long

    /** Emits each selection transition without StateFlow conflation hiding a quick A→B→A. */
    val selectionChanges: Flow<AthleteSelectionChange>
        get() = selectedAthleteId.map { AthleteSelectionChange(it, selectionEpoch) }
    val writes: WriteAccess
}

internal const val OTHER_SELECTED_ATHLETE = "This was opened for another athlete; open it again."
