package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Java-date boundary for tests written in `java.time`. */
fun leadInWeeks(
    folderStart: LocalDate,
    requestedStart: LocalDate?,
): Int = leadInWeeks(folderStart.toKotlinLocalDate(), requestedStart?.toKotlinLocalDate())
