package com.runningcoach.app

import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.nameBasedUuid
import com.runningcoach.domain.AvailabilityRules
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.SpanKind
import kotlinx.datetime.LocalDate

/** Maps stored away periods to stable negative calendar-span IDs. */
internal object AwayPeriodMapping {
    fun awaySpans(periods: List<AwayPeriodRecord>): List<CalendarSpan> =
        periods.mapIndexed { i, period ->
            CalendarSpan(
                eventId = spanId(period.stableId(i)),
                kind = SpanKind.AWAY,
                first = LocalDate.parse(period.first),
                last = LocalDate.parse(period.last),
                name = "",
                note = period.note,
                availability = AvailabilityRules.parse(period.availability),
                capSec = period.maxMinutes?.let { it * SECONDS_PER_MINUTE },
            )
        }

    private fun spanId(id: String): Long {
        val uuid = nameBasedUuid(id).replace("-", "")
        val highBits = uuid.take(16).toULong(16).toLong()
        return -1 - (highBits and Long.MAX_VALUE)
    }
}
