package com.runningcoach.data

internal expect fun legacyAwayPeriodId(seed: String): String

internal expect fun newAwayPeriodId(): String

internal expect fun isValidStoredDate(date: String): Boolean
