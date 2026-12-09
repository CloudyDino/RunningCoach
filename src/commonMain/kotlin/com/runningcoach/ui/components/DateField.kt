package com.runningcoach.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.parseDisplayDate
import com.runningcoach.ui.theme.PickerSize
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.windowClass
import kotlinx.datetime.LocalDate
import kotlin.math.roundToInt

/** What an empty date field says; the picker or a typed date such as `Mon 14 Dec 2026` fills it. */
internal const val DATE_PLACEHOLDER = "Choose a date"
internal const val INVALID_DATE_MESSAGE = "Enter a date such as Mon 14 Dec 2026, or pick it from the calendar."
internal const val UNAVAILABLE_DATE_MESSAGE = "This date can't be chosen here; the calendar shows the dates that can."

/** What typed text does to a date field's state. */
internal sealed interface DateCommit {
    /** The state becomes [date]. */
    data class Change(
        val date: LocalDate,
    ) : DateCommit

    /** The state stays and the field shows [message]. */
    data class Error(
        val message: String,
    ) : DateCommit

    /** The state stays and the field shows no error. */
    data object Keep : DateCommit
}

/**
 * What typed [text] does to a field whose state is [value] (SPEC AC 94): a date [selectable] allows, other than [value],
 * is a [DateCommit.Change]; text that is no date, or a date [selectable] refuses, is a [DateCommit.Error], the latter
 * saying why as [refusal] does; blank text or [value] itself, in any form, is [DateCommit.Keep].
 */
internal fun commitDateInput(
    text: String,
    value: LocalDate?,
    selectable: (LocalDate) -> Boolean,
    refusal: (LocalDate) -> String = { UNAVAILABLE_DATE_MESSAGE },
): DateCommit {
    if (text.isBlank()) return DateCommit.Keep
    val date = parseDisplayDate(text) ?: return DateCommit.Error(INVALID_DATE_MESSAGE)
    return when {
        date == value -> DateCommit.Keep
        !selectable(date) -> DateCommit.Error(refusal(date))
        else -> DateCommit.Change(date)
    }
}

/** Runs [action] with the date held by [state] when the callback is invoked, not when it was composed. */
internal fun <T> withCurrentDate(
    state: State<LocalDate?>,
    action: (LocalDate) -> T,
): T? = state.value?.let(action)

/**
 * A [DateField]'s text and error over the state's date [value]. Every keystroke goes through [commitDateInput], so a
 * typed date reaches the state before any button can read it: clicking a button does not take focus from the field.
 */
internal class DateInputState(
    private var value: LocalDate?,
) {
    var text by mutableStateOf(shownText(value))
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Whether the user has left the field since typing in it: until then a typed error is not shown (DESIGN "Forms"). */
    var left by mutableStateOf(false)
        private set

    /** [error] once the user has left the field; none while they are still typing their first date. */
    val shownError: String? get() = error.takeIf { left }

    /** The user typed [typed]; returns the date the state should take, or null to leave it. */
    fun type(
        typed: String,
        selectable: (LocalDate) -> Boolean,
        refusal: (LocalDate) -> String = { UNAVAILABLE_DATE_MESSAGE },
    ): LocalDate? {
        text = typed
        val commit = commitDateInput(typed, value, selectable, refusal)
        error = (commit as? DateCommit.Error)?.message
        return (commit as? DateCommit.Change)?.date?.also { value = it }
    }

    /** The picker chose [date]; returns it when the state should take it. */
    fun pick(date: LocalDate): LocalDate? {
        val changed = date.takeIf { it != value }
        value = date
        text = shownText(date)
        error = null
        return changed
    }

    /** On blur or Enter, text with no error, blank text included, shows the state's date in the display form. */
    fun settle() {
        left = true
        if (error == null) text = shownText(value)
    }

    /** The state is now [current]; unless this field passed it on, the field shows it with no error. */
    fun sync(current: LocalDate?) {
        if (current == value) return
        value = current
        text = shownText(current)
        error = null
    }

    private fun shownText(date: LocalDate?) = date?.let(::formatDisplayDate).orEmpty()
}

/**
 * A labelled date input showing [value] as `Tue 1 Dec 2026` (SPEC AC 95). Each keystroke that makes an ISO date or the
 * shown form passes that date to [onChange] (AC 94); text that is no date, or a date [selectable] refuses, shows an
 * error ([refusal] says why a refused date is) and never reaches [onChange]; blank text changes nothing. The calendar icon opens a picker offering only the
 * dates [selectable] allows (AC 93, 96, 97). A typed error shows once the user leaves the field, and [onBlur] runs then.
 * With [openPicker] the picker opens as the field first shows, as a phone's "Move to…" does.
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
    onBlur: (() -> Unit)? = null,
    refusal: (LocalDate) -> String = { UNAVAILABLE_DATE_MESSAGE },
    openPicker: Boolean = false,
) {
    val input = remember { DateInputState(value) }
    LaunchedEffect(value) { input.sync(value) }
    var picking by remember { mutableStateOf(openPicker) }
    val shown = input.shownError ?: error
    Labelled(label, modifier, error = shown, help = help) {
        Input(
            input.text,
            { typed -> input.type(typed, selectable, refusal)?.let(onChange) },
            Modifier.fillMaxWidth(),
            placeholder = DATE_PLACEHOLDER,
            isError = shown != null,
            onSubmit = input::settle,
            onBlur = {
                input.settle()
                onBlur?.invoke()
            },
            trailing = {
                if (windowClass.compact) {
                    // In a phone frame the calendar icon takes a [TouchTarget.min] hit area at the field's end.
                    Box(
                        Modifier.size(TouchTarget.min).clip(CircleShape).clickable(role = Role.Button) { picking = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            AppIcons.Calendar,
                            PICK_A_DATE,
                            Modifier.size(TouchTarget.fieldIcon),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Icon(
                        AppIcons.Calendar,
                        PICK_A_DATE,
                        Modifier.size(18.dp).clip(CircleShape).clickable(role = Role.Button) { picking = true },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
    if (picking) {
        DatePickerPopup(
            value,
            selectable,
            onPick = { date ->
                picking = false
                input.pick(date)?.let(onChange)
            },
            onDismiss = { picking = false },
        )
    }
}

/** The date picker's name, as its button and its dialog. */
internal const val PICK_A_DATE = "Pick a date"

/**
 * The Material date picker in a dialog on the surface colour, starting at [value] and offering only [selectable] dates;
 * the app's shortcuts are off while it shows.
 */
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
                mondayFirstLocale(),
                initialSelectedDateMillis = value?.let(::pickerMillis),
                selectableDates =
                    object : SelectableDates {
                        override fun isSelectableDate(utcTimeMillis: Long): Boolean = selectable(pickerDate(utcTimeMillis))
                    },
            )
        }
    val colors = DatePickerDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
    val picked = state.selectedDateMillis
    DialogShown()
    val confirm: @Composable () -> Unit = {
        AppButton(
            "OK",
            { picked?.let { onPick(pickerDate(it)) } },
            kind = ButtonKind.PRIMARY,
            enabled = picked != null,
        )
    }
    val dismiss: @Composable () -> Unit = { AppButton("Cancel", onDismiss, kind = ButtonKind.GHOST) }
    // The field itself takes typed dates, so the picker's own text-entry mode is left out.
    val picker: @Composable () -> Unit = {
        DatePicker(state, dateFormatter = remember { pickerFormatter() }, colors = colors, showModeToggle = false)
    }
    val window = LocalWindowInfo.current.containerSize
    val fits = with(LocalDensity.current) { window.width.toDp() >= PickerSize.fitWidth && window.height.toDp() >= PickerSize.fitHeight }
    if (fits) {
        DatePickerDialog(
            onDismissRequest = onDismiss,
            modifier = Modifier.modalContent(PICK_A_DATE, onDismiss),
            confirmButton = confirm,
            dismissButton = dismiss,
            shape = MaterialTheme.shapes.large,
            colors = colors,
        ) { picker() }
    } else {
        ConstrainedPickerDialog(onDismiss, colors.containerColor, picker, dismiss, confirm)
    }
}

/**
 * The picker where Material's fixed-size dialog would overflow the window (P3): no wider or taller than the window
 * leaves inside [PickerSize.margin], or than Material's own size: its [picker] scales down to the width and scrolls when
 * cut short, so every day column shows and the weekday row never overlaps the weeks, and [dismiss] and [confirm] stay in
 * view below it, wrapping when they cannot share a row. Any dismissal chooses nothing.
 */
@Composable
private fun ConstrainedPickerDialog(
    onDismiss: () -> Unit,
    color: Color,
    picker: @Composable () -> Unit,
    dismiss: @Composable () -> Unit,
    confirm: @Composable () -> Unit,
) {
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier
                .padding(PickerSize.margin)
                .widthIn(max = PickerSize.width)
                .heightIn(max = PickerSize.height)
                .modalContent(PICK_A_DATE, onDismiss),
            shape = MaterialTheme.shapes.large,
            color = color,
        ) {
            Column {
                Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Box(Modifier.shrinkToWidth(PickerSize.width)) { picker() }
                }
                FlowRow(
                    Modifier.align(Alignment.End).padding(end = PickerSize.buttonsEnd, bottom = PickerSize.buttonsBottom),
                    horizontalArrangement = Arrangement.spacedBy(PickerSize.buttonGap, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(PickerSize.buttonGap),
                ) {
                    dismiss()
                    confirm()
                }
            }
        }
    }
}

/**
 * Lays its content out at least [minWidth] wide, so none of it is cut, and scales it down to the width it is given when
 * that is narrower: Material's picker needs its full [PickerSize.width] for all seven day columns.
 */
private fun Modifier.shrinkToWidth(minWidth: Dp): Modifier =
    layout { measurable, constraints ->
        val min = minWidth.roundToPx()
        if (!constraints.hasBoundedWidth || constraints.maxWidth >= min) {
            val placeable = measurable.measure(constraints)
            return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
        val scale = constraints.maxWidth.toFloat() / min
        val placeable = measurable.measure(constraints.copy(minWidth = min, maxWidth = min, minHeight = 0))
        layout(constraints.maxWidth, (placeable.height * scale).roundToInt()) {
            placeable.placeWithLayer(0, 0) {
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 0f)
            }
        }
    }

private const val MILLIS_PER_DAY = 86_400_000L

/** [date] as the picker counts it: its UTC midnight, whatever the system zone (reading it in another can shift a day). */
internal fun pickerMillis(date: LocalDate): Long = date.toEpochDays() * MILLIS_PER_DAY

/** The date of the picker's [millis], read in UTC as [pickerMillis] writes it. */
internal fun pickerDate(millis: Long): LocalDate = LocalDate.fromEpochDays(millis.floorDiv(MILLIS_PER_DAY))
