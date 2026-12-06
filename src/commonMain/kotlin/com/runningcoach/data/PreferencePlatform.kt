package com.runningcoach.data

import kotlinx.datetime.LocalDate

internal expect fun legacyAwayPeriodId(seed: String): String

internal expect fun newAwayPeriodId(): String

internal fun isValidStoredDate(date: String): Boolean =
    try {
        LocalDate.parse(date)
        true
    } catch (e: IllegalArgumentException) {
        false
    }
