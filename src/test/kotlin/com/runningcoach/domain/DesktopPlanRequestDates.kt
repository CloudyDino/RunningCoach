package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

fun PlanRequestValidator.defaultStartDate(today: LocalDate): LocalDate = defaultStartDate(today.toKotlinLocalDate()).toJavaLocalDate()

fun PlanRequestValidator.planWeeks(
    start: LocalDate,
    raceDate: LocalDate,
): Int = planWeeks(start.toKotlinLocalDate(), raceDate.toKotlinLocalDate())

fun PlanRequestValidator.weeksBetween(
    start: LocalDate,
    raceDate: LocalDate,
): Long = weeksBetween(start.toKotlinLocalDate(), raceDate.toKotlinLocalDate())

fun PlanRequestValidator.planWeeksMessage(
    raceDate: LocalDate?,
    weeks: Long?,
): String = planWeeksMessage(raceDate?.toKotlinLocalDate(), weeks)

fun PlanRequestValidator.fullWeeks(
    start: LocalDate,
    raceDate: LocalDate,
): Int = fullWeeks(start.toKotlinLocalDate(), raceDate.toKotlinLocalDate())
