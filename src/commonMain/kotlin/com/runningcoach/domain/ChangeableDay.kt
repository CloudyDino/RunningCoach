package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** A completed run today keeps today's planned workouts unchanged. */
internal fun firstChangeableDay(
    today: LocalDate,
    activities: List<RunActivity>,
): LocalDate =
    if (activities.any { it.type in RUN_TYPES && it.startDateLocal.date == today }) {
        today.plus(1, DateTimeUnit.DAY)
    } else {
        today
    }
