package com.runningcoach.app

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinTimeZone
import java.time.Clock
import java.time.LocalDate
import kotlin.time.toKotlinInstant

/** Today in [timezone], or in [clock]'s zone when it is absent or invalid (AC 79): the desktop's reading, for tests. */
fun todayFor(
    timezone: String?,
    clock: Clock,
): LocalDate = athleteDateAtOrFallback(timezone, clock.instant().toKotlinInstant(), clock.zone.toKotlinTimeZone()).toJavaLocalDate()
