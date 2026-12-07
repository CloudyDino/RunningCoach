package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Temporary desktop fixture while dependent tests migrate to kotlinx dates. */
fun WeekVolume(
    weekStart: LocalDate,
    distanceM: Double,
    movingTimeSec: Long,
    runCount: Int,
): WeekVolume = WeekVolume(weekStart.toKotlinLocalDate(), distanceM, movingTimeSec, runCount)
