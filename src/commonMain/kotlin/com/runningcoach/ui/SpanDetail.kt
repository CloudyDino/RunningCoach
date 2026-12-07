package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.app.AvailabilityService
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.detailTitle
import com.runningcoach.ui.theme.ext

/**
 * A span's category, name, covered days, training availability with a Limited span's cap, and note (AC 22, 30), with
 * the [receipt] of its save; then, for a span event, Edit (not for one with sport limits, SPEC-3) and Delete, or its
 * delete confirmation, [removal], and for an away period "Manage in Settings", [onManageAway] (availability SPEC AC
 * 27, 31, 32, 44).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpanDetail(
    entry: SpanEntry,
    spans: SpanEditorHolder,
    removal: SpanRemoval?,
    receipt: String?,
    onClose: () -> Unit,
    onEdit: (CalendarSpan) -> Unit,
    onDelete: (CalendarSpan) -> Unit,
    onManageAway: () -> Unit,
) {
    val span = entry.span
    val kind = span.kind
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap(kind.displayName, color = ext.span(kind))
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Text(entry.dates, style = DataStyles.table)
        Text(entry.availability, style = DataStyles.table)
        entry.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        receipt?.let { Receipt(it, null) }
        Hairline()
        val sportLimits = !span.canTrainSports.isNullOrEmpty()
        when {
            kind == SpanKind.AWAY -> AppButton(MANAGE_IN_SETTINGS, onManageAway, kind = ButtonKind.GHOST)
            removal != null -> SpanRemovalSection(removal, spans)
            else -> {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton("Edit", { onEdit(span) }, enabled = !sportLimits)
                    AppButton("Delete", { onDelete(span) }, kind = ButtonKind.DANGER)
                }
                if (sportLimits) Muted(AvailabilityService.SPORT_LIMITS)
            }
        }
    }
}
