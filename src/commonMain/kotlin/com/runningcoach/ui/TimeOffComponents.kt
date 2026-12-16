package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.flow.StateFlow

/**
 * A browser write whose outcome is not known yet, for [athleteId]: a sick, injured or holiday entry being added
 * ([create]), changed or deleted, or a threshold pace change. [label] names it; [paceSecPerMi] is a threshold change's
 * pace, which the list shows in the display unit.
 */
internal data class PendingWrite(
    val id: String,
    val athleteId: String,
    val label: String,
    val create: Boolean = false,
    val paceSecPerMi: Double? = null,
)

/** The pending writes listed, whether a check or release is running, and what the last one said. */
internal data class PendingWritesState(
    val pending: List<PendingWrite> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

/**
 * The browser writes of one kind left in doubt by a lost answer or a closed tab. [refresh] lists them again and
 * settles any a read can prove arrived; [check] reads one again; [release] is only for after the user checked
 * intervals.icu and accepts that the earlier request could still arrive. None of them sends a write.
 */
internal interface PendingWrites {
    val state: StateFlow<PendingWritesState>

    suspend fun refresh()

    suspend fun check(write: PendingWrite)

    suspend fun release(write: PendingWrite)
}

/**
 * The browser's threshold pace writes. [write] is the Suggestions threshold card's write, to call only after the user
 * confirmed it in [ThresholdConfirm]: it reserves the athlete's sport settings and safety history, records the change
 * before the PUT, and keeps it pending until the read-back matches or the user releases it here.
 */
internal interface ThresholdWriteRecovery : PendingWrites {
    suspend fun write(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ): AcceptResult
}

/** What the browser shows of Time off, the calendar's span editing and the threshold writes. */
internal class TimeOffComponents(
    val holder: TimeOffHolder,
    val spanRecovery: PendingWrites,
    val threshold: ThresholdWriteRecovery,
)

/** Shown with the browser's Time off list: what it can't know. */
internal const val DEVICE_TIME_OFF_NOTE =
    "Away periods and legacy injury reports are kept only in this browser. New injury and illness reports are shared through intervals.icu."

/** The pending list's explanation of what the earlier request can still do. */
internal const val COULD_STILL_ARRIVE = "Check intervals.icu first. The earlier request could still arrive after release."
