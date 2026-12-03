package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.runningcoach.domain.Availability
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.DateRangeField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.theme.Spacing

/** The selected athlete's away periods, one row each, a row opening its form to edit or delete it, and Add. */
@Composable
fun AwayPeriodsSection(holder: AwayPeriodsHolder) {
    val state by holder.state.collectAsState()
    if (state.rows.isEmpty()) {
        Muted("No away periods.")
    } else {
        DataTable(
            listOf(
                TableColumn("Dates", weight = 2f),
                TableColumn("Availability", CellKind.LABEL, weight = 1f),
                TableColumn("Note", CellKind.CAPTION, weight = 1f),
            ),
            state.rows.map { listOf(it.dates, it.label, it.note.orEmpty()) },
            onRowClick = { holder.startEdit(state.rows[it]) },
        )
        Muted("Select a period to edit or delete it.")
    }
    val draft = state.draft
    if (draft == null) {
        AppButton("Add away period", holder::startAdd)
    } else {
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
                Dropdown(AVAILABILITY_CHOICES, draft.availability, AwayPeriodsHolder::availabilityName, holder::setAvailability)
            }
            if (draft.availability == Availability.LIMITED) {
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
                if (draft.index != null) AppButton("Delete", { holder.delete() }, kind = ButtonKind.DANGER)
                AppButton("Cancel", holder::cancel, kind = ButtonKind.GHOST)
            }
        }
    }
    state.error?.let { ErrorText(it) }
}

/** The availability menu, most restrictive first, as a new period starts at Unavailable. */
private val AVAILABILITY_CHOICES = Availability.entries.reversed()
