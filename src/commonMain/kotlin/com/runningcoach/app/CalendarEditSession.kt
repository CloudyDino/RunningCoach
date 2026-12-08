package com.runningcoach.app

/** Account reads, preferences and the write gate used to move or delete a plan workout from the calendar. */
interface CalendarEditSession :
    AnalysisSession,
    SelectedAthleteSession {
    /** The account whose library holds the plan folders. */
    val ownerId: String

    val looseCalendarWorkoutEdits: Boolean get() = false
    val looseCalendarWorkoutRecoveryRequired: Boolean get() = false

    fun calendarEditLog(message: String)
}
