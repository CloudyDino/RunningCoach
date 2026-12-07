package com.runningcoach.app

/** Whether a new plan is only written to the owner's library or also applied to the selected athlete's calendar. */
enum class CreateMode { CREATE_ONLY, CREATE_AND_APPLY }

/**
 * One replace prompt as it was raised: the applied plan [planId] it named and the workout events [eventIds] it counted
 * for deleting. The private snapshot cannot be changed through either the input or the returned set.
 */
class ReplaceToken internal constructor(
    val planId: Long,
    eventIds: Collection<Long>,
) {
    private val confirmedEventIds = eventIds.toSet()

    val eventIds: Set<Long> get() = confirmedEventIds.toSet()
}
