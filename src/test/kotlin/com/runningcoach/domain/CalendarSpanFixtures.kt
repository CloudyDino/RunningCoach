package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

internal fun CalendarSpan(
    eventId: Long,
    kind: SpanKind,
    first: LocalDate,
    last: LocalDate,
    name: String,
    note: String?,
    availability: Availability = Availability.UNAVAILABLE,
    capSec: Int? = null,
    canTrainSports: List<String>? = null,
): CalendarSpan =
    CalendarSpan(eventId, kind, first.toKotlinLocalDate(), last.toKotlinLocalDate(), name, note, availability, capSec, canTrainSports)
