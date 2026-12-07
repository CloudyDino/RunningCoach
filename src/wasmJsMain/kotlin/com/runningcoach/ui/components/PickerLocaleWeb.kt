package com.runningcoach.ui.components

import androidx.compose.material3.CalendarLocale
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerFormatter
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.text.intl.Locale

internal actual fun mondayFirstLocale(): CalendarLocale = Locale("en-GB")

private const val MILLIS_PER_MINUTE = 60_000L

/** Minutes the browser's zone is behind UTC at [millis], as `Date.getTimezoneOffset` gives them. */
private fun timezoneOffsetMinutes(millis: Double): Int = js("new Date(millis).getTimezoneOffset()")

/**
 * The browser's picker formats its UTC-midnight dates in the local zone, which names the day before west of UTC; each
 * date is shifted so its local wall time is its UTC one, and the labels read as the grid does.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal actual fun pickerFormatter(): DatePickerFormatter = UtcLabels(DatePickerDefaults.dateFormatter())

@OptIn(ExperimentalMaterial3Api::class)
private class UtcLabels(
    private val local: DatePickerFormatter,
) : DatePickerFormatter {
    override fun formatMonthYear(
        monthMillis: Long?,
        locale: CalendarLocale,
    ): String? = local.formatMonthYear(monthMillis?.let(::asLocal), locale)

    override fun formatDate(
        dateMillis: Long?,
        locale: CalendarLocale,
        forContentDescription: Boolean,
    ): String? = local.formatDate(dateMillis?.let(::asLocal), locale, forContentDescription)

    private fun asLocal(utcMillis: Long): Long = utcMillis + timezoneOffsetMinutes(utcMillis.toDouble()) * MILLIS_PER_MINUTE
}
