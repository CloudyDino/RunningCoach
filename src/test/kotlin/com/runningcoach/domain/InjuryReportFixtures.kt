package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Temporary desktop fixtures while dependent tests migrate to kotlinx dates. */
fun InjuryReport(
    startDate: LocalDate,
    note: String,
    resolvedOn: LocalDate?,
    fromCalendar: Boolean = false,
): InjuryReport = InjuryReport(startDate.toKotlinLocalDate(), note, resolvedOn?.toKotlinLocalDate(), fromCalendar)

fun CompletedWorkout(
    workoutId: Long,
    date: LocalDate,
): CompletedWorkout = CompletedWorkout(workoutId, date.toKotlinLocalDate())
