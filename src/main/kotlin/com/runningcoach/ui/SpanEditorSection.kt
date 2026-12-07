package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.runningcoach.domain.Availability
import com.runningcoach.domain.SpanKind
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.toJavaLocalDate

/** The types an entry may take, as the editor offers them (availability SPEC AC 11). */
private val SPAN_KINDS = listOf(SpanKind.SICK, SpanKind.INJURED, SpanKind.HOLIDAY)

/** The availabilities an entry may take, most restrictive first, as a new entry starts at Unavailable (AC 10, 11). */
private val AVAILABILITIES = listOf(Availability.UNAVAILABLE, Availability.LIMITED, Availability.NORMAL)

/**
 * The span editor (availability SPEC AC 10–18, 26–30, 33, 40): type, first and last day, availability, a Limited day's
 * max minutes, a note, the "Overlaps:" line, what the last save said, then Save and Cancel.
 */
@Composable
internal fun SpanEditorSection(
    editor: SpanEditor,
    holder: SpanEditorHolder,
) {
    Panel(Modifier.fillMaxWidth()) {
        Cap(if (editor.shown == null) "Add to calendar" else "Edit")
        Labelled("Type") { Segmented(SPAN_KINDS, editor.kind, SpanKind::displayName, holder::setKind) }
        Labelled("Dates", error = editor.fieldErrors[AwayPeriodsHolder.FIELD_DATES]) {
            DateField("First day", editor.first, holder::setFirst, { true })
            DateField("Last day", editor.last, holder::setLast, { true })
        }
        Labelled("Availability") { Segmented(AVAILABILITIES, editor.availability, Availability::displayName, holder::setAvailability) }
        if (editor.maxMinutesEnabled) {
            Field(
                "Max minutes per day",
                editor.minutes,
                holder::setMinutes,
                placeholder = "No cap",
                suffix = "min",
                error = editor.fieldErrors[AwayPeriodsHolder.FIELD_MAX_MINUTES],
            )
        }
        Field("Note", editor.note, holder::setNote, placeholder = "Optional")
        editor.overlaps?.let { Muted(it) }
        editor.notice?.let { Notice(it, tone = Tone.ATTENTION) }
        editor.error?.let { Notice(it, tone = Tone.DANGER) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            // A new entry saved but not confirmed, with no event known to edit, is read again before Save may resend it (SEC-1).
            if (editor.unconfirmed != null) {
                AppButton(CHECK_AGAIN, { holder.checkAgain() }, kind = ButtonKind.PRIMARY, enabled = !editor.saving, busy = editor.saving)
            } else {
                AppButton("Save", { holder.save() }, kind = ButtonKind.PRIMARY, enabled = !editor.saving, busy = editor.saving)
            }
            AppButton("Cancel", holder::cancel, kind = ButtonKind.GHOST, enabled = !editor.saving)
        }
    }
}

/** A span event's delete confirmation (AC 44–47): the question naming it, what the last try said, then Delete and Cancel. */
@Composable
internal fun SpanRemovalSection(
    removal: SpanRemoval,
    holder: SpanEditorHolder,
) {
    val span = removal.span
    Text(removalQuestion(SpanEntry(span, span.first.toJavaLocalDate()).label, spanDates(span)), style = MaterialTheme.typography.bodyMedium)
    removal.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    removal.error?.let { Notice(it, tone = Tone.DANGER) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        AppButton(
            "Delete",
            { holder.confirmRemoval() },
            kind = ButtonKind.DANGER_FILLED,
            enabled = !removal.removing,
            busy = removal.removing,
        )
        AppButton("Cancel", holder::cancel, kind = ButtonKind.GHOST, enabled = !removal.removing)
    }
}
