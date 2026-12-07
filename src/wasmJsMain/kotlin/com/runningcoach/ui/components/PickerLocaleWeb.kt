package com.runningcoach.ui.components

import androidx.compose.material3.CalendarLocale
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerFormatter
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.text.intl.Locale

internal actual fun mondayFirstLocale(): CalendarLocale = Locale("en-GB")

private const val MILLIS_PER_MINUTE = 60_000L
private const val MILLIS_PER_HALF_DAY = 43_200_000L

/** Minutes the browser's zone is behind UTC at [millis], as `Date.getTimezoneOffset` gives them. */
private fun browserOffsetMinutes(millis: Double): Int = js("new Date(millis).getTimezoneOffset()")

/**
 * The instant whose local date, in a zone [offsetMinutes] behind UTC at each instant (as `Date.getTimezoneOffset`),
 * is the date of the picker's UTC-midnight [utcMillis]. It is local noon, not midnight, so a daylight-saving change at
 * local midnight (Beirut, Cairo, Santiago) cannot move it into the day before.
 */
internal fun localNoonOf(
    utcMillis: Long,
    offsetMinutes: (Long) -> Int,
): Long {
    val noon = utcMillis + MILLIS_PER_HALF_DAY
    return noon + offsetMinutes(noon) * MILLIS_PER_MINUTE
}

/**
 * The browser's picker formats its UTC-midnight dates in the local zone, which names the day before west of UTC; each
 * date is formatted at its local noon instead, so the labels read as the grid does.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal actual fun pickerFormatter(): DatePickerFormatter =
    UtcLabels(DatePickerDefaults.dateFormatter()) {
        browserOffsetMinutes(it.toDouble())
    }

@OptIn(ExperimentalMaterial3Api::class)
private class UtcLabels(
    private val local: DatePickerFormatter,
    private val offsetMinutes: (Long) -> Int,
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

    private fun asLocal(utcMillis: Long): Long = localNoonOf(utcMillis, offsetMinutes)
}
