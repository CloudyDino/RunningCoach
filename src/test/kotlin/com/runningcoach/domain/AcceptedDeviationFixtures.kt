package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

internal fun AcceptedDeviation(
    workoutId: Long,
    date: LocalDate,
    label: String,
    weekMonday: LocalDate?,
    reason: String,
    targets: Map<Long, LocalDate> = emptyMap(),
): AcceptedDeviation =
    AcceptedDeviation(
        workoutId,
        date.toKotlinLocalDate(),
        label,
        weekMonday?.toKotlinLocalDate(),
        reason,
        targets.mapValues { it.value.toKotlinLocalDate() },
    )
