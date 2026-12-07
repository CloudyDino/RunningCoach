package com.runningcoach.app

/** A signed-in intervals.icu account as the connect flow manages it; the session owns its client and closes it. */
interface ConnectedSession :
    SelectedAthleteSession,
    AutoCloseable {
    /** The account the credential belongs to. */
    val ownerId: String

    /** The owner then the coached athletes. */
    val athleteIds: List<String>

    /** Replaces the coached athletes; selects the owner when the selected athlete is no longer listed. */
    fun setCoached(coachedIds: List<String>)

    /** Switches every athlete-scoped read to [athleteId], one of [athleteIds]. */
    fun select(athleteId: String)
}
