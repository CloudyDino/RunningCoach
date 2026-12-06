package com.runningcoach.data

import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

internal actual fun legacyAwayPeriodId(seed: String): String = UUID.nameUUIDFromBytes(seed.toByteArray()).toString()

internal actual fun newAwayPeriodId(): String = UUID.randomUUID().toString()

internal actual fun isValidStoredDate(date: String): Boolean =
    try {
        LocalDate.parse(date)
        true
    } catch (e: DateTimeParseException) {
        false
    }
