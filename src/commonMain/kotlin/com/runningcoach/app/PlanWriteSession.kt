package com.runningcoach.app

import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.LocalDate

/** Account reads and write guards required to create and apply a plan. */
interface PlanWriteSession :
    AnalysisSession,
    SelectedAthleteSession {
    val planOwnerFolderNames: Mutex

    suspend fun planFirstChangeableDay(
        today: LocalDate,
        athleteId: String,
    ): LocalDate
}

internal expect fun planWriteRecoveryAvailable(): Boolean

internal const val REVISION_NEW_DAY =
    "the day changed, or today's run was done, since the plan was proposed; it is proposed again"
