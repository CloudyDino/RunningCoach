package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.runningcoach.domain.Availability
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.theme.Spacing

/**
 * The away period form of [holder], open on the period a Settings row edits: dates, availability, a Limited period's
 * max minutes and a note, then Save and Cancel; nothing while no period is edited.
 */
@Composable
fun AwayPeriodForm(holder: AwayPeriodsHolder) {
    val state by holder.state.collectAsState()
    val draft = state.draft ?: return
    Panel {
        DateRangeField(
            "Dates",
            draft.first,
            draft.last,
            holder::setFirst,
            holder::setLast,
            state.fieldErrors[AwayPeriodsHolder.FIELD_DATES],
        )
        Labelled("Availability") {
            Dropdown(AVAILABILITY_CHOICES, draft.availability, Availability::displayName, holder::setAvailability)
        }
        if (draft.maxMinutesEnabled) {
            Field(
                "Max minutes per day",
                draft.maxMinutes,
                holder::setMaxMinutes,
                placeholder = "No cap",
                suffix = "min",
                error = state.fieldErrors[AwayPeriodsHolder.FIELD_MAX_MINUTES],
            )
        }
        Field("Note", draft.note, holder::setNote, placeholder = "Optional")
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton("Save", { holder.save() }, kind = ButtonKind.PRIMARY)
            AppButton("Cancel", holder::cancel, kind = ButtonKind.GHOST)
        }
    }
}

/** The availability menu, most restrictive first, as a new period starts at Unavailable. */
private val AVAILABILITY_CHOICES = Availability.entries.reversed()
