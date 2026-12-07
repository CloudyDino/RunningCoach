package com.runningcoach.app

/** Account reads and write guards required to accept a suggestion. */
interface AcceptSession :
    AnalysisSession,
    SelectedAthleteSession {
    fun acceptLog(message: String)
}

internal expect fun acceptRecoveryAvailable(): Boolean

/** Years of calendar events read from today for an applied plan's future workouts. */
const val FUTURE_EVENT_YEARS = 10L
