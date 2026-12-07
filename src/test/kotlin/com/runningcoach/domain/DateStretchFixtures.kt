package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

internal fun DateStretch(
    first: LocalDate,
    last: LocalDate,
): DateStretch = DateStretch(first.toKotlinLocalDate(), last.toKotlinLocalDate())

@JvmName("stretchesOfJavaDates")
internal fun stretchesOf(dates: Collection<LocalDate>): List<DateStretch> = stretchesOf(dates.map { it.toKotlinLocalDate() })
