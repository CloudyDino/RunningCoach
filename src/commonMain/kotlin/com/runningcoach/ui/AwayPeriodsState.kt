package com.runningcoach.ui

import androidx.compose.runtime.getValue
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/**
 * A stored away period as Settings lists it: its [span], as every consumer reads the period, with its [dates] and
 * availability [label]. [index] is its place in the stored list, which an edit touches; [id] is its stable id
 * ([AwayPeriodRecord.stableId]), by which a delete removes that period alone, even beside an identical one or after
 * another delete moved it in the list (SEC-4).
 */
data class AwayPeriodRow(
    val index: Int,
    val span: CalendarSpan,
    val dates: String,
    val label: String,
    val id: String,
)

/** The away period being added, or edited when [index] is set; [maxMinutes] and [note] are the typed text. */
data class AwayPeriodDraft(
    val index: Int? = null,
    val first: LocalDate? = null,
    val last: LocalDate? = null,
    val availability: Availability = Availability.UNAVAILABLE,
    val maxMinutes: String = "",
    val note: String = "",
) {
    /** Whether the max minutes field applies: only a Limited period has a cap (AC 5). */
    val maxMinutesEnabled: Boolean get() = availability == Availability.LIMITED
}

/** The selected athlete's away periods, sorted by first then last day, and the open form, if any. */
data class AwayPeriodsState(
    val rows: List<AwayPeriodRow> = emptyList(),
    val draft: AwayPeriodDraft? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val error: String? = null,
)

/** [span]'s covered days as Settings lists them: one day, or its first through its last, each with its year. */
internal fun awayPeriodDates(span: CalendarSpan): String =
    if (span.first == span.last) {
        span.first.format(Dates.weekdayDayMonthYear)
    } else {
        "${span.first.format(Dates.weekdayDayMonthYear)} – ${span.last.format(Dates.weekdayDayMonthYear)}"
    }

/** The availability menu, most restrictive first, as a new period starts at Unavailable. */
internal val AVAILABILITY_CHOICES = Availability.entries.reversed()
