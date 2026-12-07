package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Java-date boundary for desktop callers until their migration to kotlinx-datetime. */
fun leadInWeeks(
    folderStart: LocalDate,
    requestedStart: LocalDate?,
): Int = leadInWeeks(folderStart.toKotlinLocalDate(), requestedStart?.toKotlinLocalDate())
