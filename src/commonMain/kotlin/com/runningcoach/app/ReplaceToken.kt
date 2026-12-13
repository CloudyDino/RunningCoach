package com.runningcoach.app

import kotlinx.datetime.LocalDate

/** Whether a new plan is only written to the owner's library or also applied to the selected athlete's calendar. */
enum class CreateMode { CREATE_ONLY, CREATE_AND_APPLY }

/**
 * One replace prompt as it was raised: the applied plan [planId] it named, the workout events [eventIds] it counted for
 * deleting, and the requested [replacementStartDate]. The private snapshot cannot be changed through either the input or
 * the returned set.
 */
class ReplaceToken internal constructor(
    val planId: Long,
    eventIds: Collection<Long>,
    eventDates: Map<Long, LocalDate> = emptyMap(),
    val replacementStartDate: LocalDate? = null,
) {
    private val confirmedEventIds = eventIds.toSet()
    private val confirmedEventDates = eventDates.toMap()

    init {
        require(confirmedEventDates.keys.all { it in confirmedEventIds })
    }

    val eventIds: Set<Long> get() = confirmedEventIds.toSet()
    val eventDates: Map<Long, LocalDate> get() = confirmedEventDates.toMap()
}
