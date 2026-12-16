package com.runningcoach.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.runningcoach.ui.components.activates
import com.runningcoach.ui.components.releases
import com.runningcoach.ui.theme.Strokes
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/**
 * What a day's date control does for the keyboard and assistive technology: opens the time-off editor on that day, as a
 * click on the day's empty space does, in place of a range drag or a long press (availability SPEC AC 1–4).
 */
internal const val MARK_TIME_OFF = "Mark time off"

/** A day's date control as assistive technology reads it, as in "Mark time off, Tue 8 Dec, today, marked". */
internal fun dayActionLabel(
    date: LocalDate,
    today: Boolean,
    marked: Boolean,
): String =
    listOfNotNull(MARK_TIME_OFF, date.format(Dates.weekdayDayMonth), "today".takeIf { today }, "marked".takeIf { marked })
        .joinToString(", ")

/**
 * [day]'s date as a control for the keyboard and assistive technology: focusable, with Enter or Space it calls
 * [onMarkTimeOff] on its day, the same call a click on the day's empty space makes, and it reads as [dayActionLabel],
 * selected while a drag has [marked] its day. It takes no pointer input, so a press on it still goes to the day's own
 * gestures, and nothing about it shows until it has focus, when a ring of [shape] goes round it.
 */
@Composable
internal fun Modifier.markTimeOff(
    day: CalendarDay,
    marked: Boolean,
    onMarkTimeOff: (LocalDate) -> Unit,
    shape: Shape = CircleShape,
    enabled: Boolean = true,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val mark by rememberUpdatedState(onMarkTimeOff)
    val ring = MaterialTheme.colorScheme.onSurface
    // Not merged: the date's own text stays a node of its own, which the browser tests and touch exploration find.
    return semantics {
        role = Role.Button
        contentDescription = dayActionLabel(day.date, day.isToday, marked)
        selected = marked
        if (enabled) {
            onClick(MARK_TIME_OFF) {
                mark(day.date)
                true
            }
        } else {
            disabled()
        }
    }.onKeyEvent { event -> enabled && activates(event).also { if (it && enabled) mark(day.date) } }
        .focusable(enabled = enabled, interactionSource = interaction)
        .then(if (focused) Modifier.border(Strokes.focus, ring, shape) else Modifier)
}

/**
 * The calendar entry whose detail should take focus once it shows: set as a chip or card is chosen from the keyboard,
 * so the detail's actions, such as "Move to…", come next in the tab order rather than after the rest of the month. A
 * pointer's choice sets nothing. There is one calendar, so one request serves the app.
 */
internal class DetailFocusRequest {
    var entry by mutableStateOf<DayEntry?>(null)
}

internal val LocalDetailFocus = staticCompositionLocalOf { DetailFocusRequest() }

/**
 * On [entry]'s chip or card: asks for its detail to take focus once the keyboard has activated it. The ask waits for the
 * key to come up, after the chip's own click: asked on the way down, a detail already showing (the wide calendar's docked
 * default) would take focus at once, and the chip would never see the key come up, nor run its click.
 */
@Composable
internal fun Modifier.focusesDetailFromKeyboard(entry: DayEntry): Modifier {
    val request = LocalDetailFocus.current
    var pressed by remember { mutableStateOf(false) }
    return onPreviewKeyEvent { event ->
        when {
            activates(event) -> pressed = true
            pressed && releases(event) -> {
                pressed = false
                request.entry = entry
            }
        }
        false
    }
}

/**
 * On [entry]'s detail: once [LocalDetailFocus] asks for this entry, focus moves to the detail's first control, and the
 * request is done.
 */
@Composable
internal fun Modifier.takesFocusFromKeyboardChoice(entry: DayEntry): Modifier {
    val request = LocalDetailFocus.current
    val focus = remember { FocusRequester() }
    val asked = request.entry?.let { it == entry || it.sameAs(entry) } == true
    LaunchedEffect(entry, asked) {
        if (asked) {
            request.entry = null
            focus.requestFocus()
        }
    }
    return focusRequester(focus).focusGroup()
}
