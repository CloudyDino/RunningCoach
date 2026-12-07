package com.runningcoach.app

import com.runningcoach.data.IntervalsClient
import kotlinx.coroutines.flow.StateFlow

/** The selected athlete and write gate used by an availability edit. */
interface SelectedAthleteSession {
    val client: IntervalsClient
    val selectedAthleteId: StateFlow<String>
    val selectionEpoch: Long
    val writes: WriteAccess
}

internal const val OTHER_SELECTED_ATHLETE = "This was opened for another athlete; open it again."
