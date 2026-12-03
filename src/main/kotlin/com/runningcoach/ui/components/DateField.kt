package com.runningcoach.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.formatDisplayDate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

/** The typed form an empty date field asks for. */
private const val DATE_PLACEHOLDER = "YYYY-MM-DD"
private const val INVALID_DATE_MESSAGE = "Enter the date as YYYY-MM-DD, or pick it from the calendar."
private const val UNAVAILABLE_DATE_MESSAGE = "This date can't be chosen here; the calendar shows the dates that can."

/** The shown form without its weekday, `1 Dec 2026`, read in any letter case. */
private val DAY_MONTH_YEAR: DateTimeFormatter =
    DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy").toFormatter(Locale.ENGLISH)

private val WHITESPACE = Regex("""\s+""")

/** Words in the shown form: weekday, day, month and year. */
private const val SHOWN_WORDS = 4

/**
 * A labelled date input showing [value] as `Tue 1 Dec 2026` (SPEC AC 95). Typed text is read when the field loses focus
 * or on Enter: an ISO date or the shown form sets the date (AC 94); text that is no date, or a date [selectable]
 * refuses, shows an error and never reaches [onChange]; blank text changes nothing. The calendar icon opens a picker
 * offering only the dates [selectable] allows (AC 93, 96, 97).
 */
@Composable
fun DateField(
    label: String,
    value: LocalDate?,
    onChange: (LocalDate) -> Unit,
    selectable: (LocalDate) -> Boolean,
    modifier: Modifier = Modifier,
    error: String? = null,
    help: String? = null,
) {
    val shown = value?.let(::formatDisplayDate).orEmpty()
    var text by remember(shown) { mutableStateOf(shown) }
    var typedError by remember(shown) { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }

    fun commit() {
        val date = parseDateInput(text)
        typedError =
            when {
                text.isBlank() || text == shown -> null
                date == null -> INVALID_DATE_MESSAGE
                !selectable(date) -> UNAVAILABLE_DATE_MESSAGE
                else -> null
            }
        if (typedError != null) return
        if (date != null && date != value) onChange(date) else text = shown
    }
    Labelled(label, modifier, error = typedError ?: error, help = help) {
        Input(
            text,
            { text = it },
            Modifier.fillMaxWidth(),
            placeholder = DATE_PLACEHOLDER,
            isError = typedError != null || error != null,
            onSubmit = ::commit,
            onBlur = ::commit,
            trailing = {
                Icon(
                    AppIcons.Calendar,
                    "Pick a date",
                    Modifier.size(18.dp).clip(CircleShape).clickable { picking = true },
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }
    if (picking) {
        DatePickerPopup(
            value,
            selectable,
            onPick = { date ->
                picking = false
                typedError = null
                if (date != value) onChange(date) else text = shown
            },
            onDismiss = { picking = false },
        )
    }
}

/** The Material date picker in a dialog on the surface colour, starting at [value] and offering only [selectable] dates. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatePickerPopup(
    value: LocalDate?,
    selectable: (LocalDate) -> Boolean,
    onPick: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    // Weeks start on Monday, as training weeks do, rather than on the system locale's first day.
    val state =
        remember {
            DatePickerState(
                Locale.UK,
                initialSelectedDateMillis = value?.let(::utcMillis),
                selectableDates =
                    object : SelectableDates {
                        override fun isSelectableDate(utcTimeMillis: Long): Boolean = selectable(utcDate(utcTimeMillis))
                    },
            )
        }
    val colors = DatePickerDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
    val picked = state.selectedDateMillis
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = { AppButton("OK", { picked?.let { onPick(utcDate(it)) } }, kind = ButtonKind.PRIMARY, enabled = picked != null) },
        dismissButton = { AppButton("Cancel", onDismiss, kind = ButtonKind.GHOST) },
        shape = MaterialTheme.shapes.large,
        colors = colors,
    ) {
        // The field itself takes typed dates, so the picker's own text-entry mode is left out.
        DatePicker(state, colors = colors, showModeToggle = false)
    }
}

/** The picker counts dates as UTC midnights; reading them in any other zone can land on the day before. */
private fun utcMillis(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

private fun utcDate(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

/** Typed [text] as a date: ISO `2026-12-01`, or the shown `Tue 1 Dec 2026` with any weekday, or null when it is neither. */
internal fun parseDateInput(text: String): LocalDate? {
    val trimmed = text.trim()
    return try {
        LocalDate.parse(trimmed)
    } catch (e: DateTimeParseException) {
        // The weekday is dropped, so editing the shown day never needs the weekday corrected as well.
        val words = trimmed.split(WHITESPACE)
        val dayMonthYear = if (words.size == SHOWN_WORDS) words.drop(1) else words
        try {
            LocalDate.parse(dayMonthYear.joinToString(" "), DAY_MONTH_YEAR)
        } catch (e: DateTimeParseException) {
            null
        }
    }
}
