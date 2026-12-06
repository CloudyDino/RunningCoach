package com.runningcoach.app

import kotlinx.datetime.IllegalTimeZoneException
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** An athlete's local day at [instant], or null if the athlete's time zone is missing or invalid. */
fun athleteDateAt(
    timezone: String?,
    instant: Instant,
): LocalDate? {
    val zone =
        try {
            timezone?.let(TimeZone::of)
        } catch (e: IllegalTimeZoneException) {
            null
        } ?: return null
    return instant.toLocalDateTime(zone).date
}

/** An athlete's local day, or the supplied fallback zone's day when the athlete's zone is missing or invalid. */
fun athleteDateAtOrFallback(
    timezone: String?,
    instant: Instant,
    fallback: TimeZone,
): LocalDate = athleteDateAt(timezone, instant) ?: instant.toLocalDateTime(fallback).date
