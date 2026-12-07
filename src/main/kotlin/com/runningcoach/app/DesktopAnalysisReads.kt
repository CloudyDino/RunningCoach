package com.runningcoach.app

import com.runningcoach.domain.RunActivity
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

internal class WindowActivities(
    val from: LocalDate,
    val listed: List<RunActivity>,
    val activities: List<RunActivity>,
) {
    val runs: List<RunActivity> get() = activities.filter { it.type in com.runningcoach.domain.RUN_TYPES }
}

internal suspend fun AthleteSession.windowActivities(
    athleteId: String,
    today: LocalDate,
    hardEffortIds: Set<String>,
): WindowActivities {
    val window = analysisWindowActivities(athleteId, today.toKotlinLocalDate(), hardEffortIds)
    return WindowActivities(window.from.toJavaLocalDate(), window.listed, window.activities)
}

internal suspend fun AthleteSession.basisActivities(
    athleteId: String,
    today: LocalDate,
): List<RunActivity> = analysisBasisActivities(athleteId, today.toKotlinLocalDate())
