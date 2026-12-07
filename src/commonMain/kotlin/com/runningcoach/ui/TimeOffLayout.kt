package com.runningcoach.ui

/** Whether [row]'s entry has the open span editor, its removal, the away or injury report form, or a delete confirmation. */
internal fun opensAt(
    row: TimeOffRow,
    state: TimeOffState,
    awayState: AwayPeriodsState,
    editing: SpanEditing,
): Boolean =
    state.removal == row ||
        when (val entry = row.entry) {
            is TimeOffEntry.Event ->
                editing.editor?.shown?.eventId == entry.span.eventId || editing.removal?.span?.eventId == entry.span.eventId
            is TimeOffEntry.Away -> awayState.draft?.index == entry.row.index
            is TimeOffEntry.Report -> state.report?.index == entry.index
        }
