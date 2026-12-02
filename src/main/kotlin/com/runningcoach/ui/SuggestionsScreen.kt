package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.domain.Change
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.formatOneDecimal

private val SUGGESTIONS_PADDING = 16.dp
private val SUGGESTIONS_SPACING = 8.dp
private val ADDED_COLOR = Color(0xFF2E7D32)
private val REMOVED_COLOR = Color(0xFFC62828)
private const val NO_PACE_ZONES_TEXT =
    "Pace zones are unavailable or disagree with the plan's own paces; quality-session checks may be incomplete and " +
        "workout edits are advisory only until the plan's anchor is known."

/** The suggestions tab: folder and method choice, injury reports, suggestion cards with Accept/Reject, and the last result. */
@Composable
fun SuggestionsScreen(holder: SuggestionsHolder) {
    val state by holder.state.collectAsState()
    val context = state.context
    LazyColumn(Modifier.fillMaxSize().padding(SUGGESTIONS_PADDING), verticalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { holder.analyse() }, enabled = !state.loading) { Text("Analyse") }
                if (state.loading || state.writing) CircularProgressIndicator()
            }
            state.error?.let { ErrorText(it) }
        }
        if (context != null) {
            item {
                val selected = context.folders.firstOrNull { it.id == state.selectedFolderId }
                Picker<FolderSnapshot?>("Plan folder", context.folders, selected, { it?.name ?: "none selected" }) { folder ->
                    folder?.let { holder.selectFolder(it.id) }
                }
            }
            if (context.folderId != null && !context.methodKnown) item { MethodChooser(holder) }
            if (!context.paceZonesKnown) item { ErrorText(NO_PACE_ZONES_TEXT) }
            if (context.folderId != null && context.methodKnown) item { AnchorChooser(context, holder) }
        }
        item { InjuryForm(context?.activeInjury, holder) }
        state.result?.let { result -> item { AcceptResultView(result) } }
        if (context != null && !state.loading) {
            if (context.suggestions.isEmpty()) {
                item { Text(if (context.paceZonesKnown) "No suggestions." else "No suggestions from the checks that could run.") }
            }
            items(context.suggestions) { suggestion ->
                SuggestionCard(suggestion, canAccept = suggestion.writable && !state.writing, holder)
            }
        }
    }
}

/**
 * The anchor (VDOT) the folder's paces are judged against: shown when known, and chosen here, from the anchor
 * candidates or by hand, when the plan was created elsewhere or its race is no longer a candidate.
 */
@Composable
private fun AnchorChooser(
    context: AnalysisContext,
    holder: SuggestionsHolder,
) {
    var typed by remember { mutableStateOf("") }
    val vdot = typed.trim().toDoubleOrNull()?.takeIf { it > 0.0 }
    Column {
        val current = context.planAnchorVdot?.let { "VDOT ${formatOneDecimal(it)}" } ?: "unknown"
        Text("Plan paces judged against: $current. Choose the anchor this plan was paced from:")
        Row(horizontalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING), verticalAlignment = Alignment.CenterVertically) {
            context.anchorChoices.forEach { choice ->
                OutlinedButton(onClick = { holder.chooseAnchor(choice) }) { Text("VDOT ${formatOneDecimal(choice)}") }
            }
            OutlinedTextField(typed, { typed = it }, label = { Text("VDOT") }, singleLine = true)
            Button(
                onClick = {
                    if (vdot != null) holder.chooseAnchor(vdot)
                    typed = ""
                },
                enabled = vdot != null,
            ) { Text("Use") }
        }
    }
}

/** Shown while the folder's method is unknown: its suggestions cannot be accepted until one is chosen (AC 63). */
@Composable
private fun MethodChooser(holder: SuggestionsHolder) {
    Column {
        ErrorText("This plan's training method is unknown; choose it to enable Accept.")
        Row(horizontalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING)) {
            MethodId.entries.forEach { method ->
                OutlinedButton(onClick = { holder.chooseMethod(method) }) {
                    Text(method.name.lowercase().replaceFirstChar { it.uppercase() })
                }
            }
        }
    }
}

/** Reports an injury from a start date, or resolves the active one on a date; dates are `YYYY-MM-DD`. */
@Composable
private fun InjuryForm(
    active: InjuryReport?,
    holder: SuggestionsHolder,
) {
    var date by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val parsedDate = parseIsoDateOrNull(date)
    Column {
        SectionTitle("Injury or illness")
        if (active != null) Text("Active since ${active.startDate}: ${active.note}")
        Row(horizontalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING), verticalAlignment = Alignment.CenterVertically) {
            val label = if (active == null) "Start date (YYYY-MM-DD)" else "Resolved on (YYYY-MM-DD)"
            OutlinedTextField(date, { date = it }, label = { Text(label) }, singleLine = true)
            if (active == null) {
                OutlinedTextField(note, { note = it }, label = { Text("Note") }, singleLine = true)
                Button(
                    onClick = {
                        if (parsedDate != null) holder.reportInjury(parsedDate, note.trim())
                        date = ""
                        note = ""
                    },
                    enabled = parsedDate != null,
                ) { Text("Report") }
            } else {
                Button(
                    onClick = {
                        if (parsedDate != null) holder.resolveInjury(parsedDate)
                        date = ""
                    },
                    enabled = parsedDate != null,
                ) { Text("Resolve") }
            }
        }
    }
}

@Composable
private fun SuggestionCard(
    suggestion: Suggestion,
    canAccept: Boolean,
    holder: SuggestionsHolder,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(SUGGESTIONS_SPACING), verticalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING)) {
            val target = suggestion.targetDate?.let { "  ($it)" }.orEmpty()
            SectionTitle("${suggestion.ruleId}$target")
            Text(suggestion.reason)
            Text(suggestion.citation, style = MaterialTheme.typography.bodySmall)
            if (suggestion.currentValue != null || suggestion.proposedValue != null) {
                Text("${suggestion.currentValue ?: "—"} → ${suggestion.proposedValue ?: "—"}")
            }
            suggestion.diff().forEach { line ->
                val (prefix, color) =
                    when (line.change) {
                        Change.SAME -> "  " to Color.Unspecified
                        Change.ADDED -> "+ " to ADDED_COLOR
                        Change.REMOVED -> "- " to REMOVED_COLOR
                    }
                Text(prefix + line.text, color = color, fontFamily = FontFamily.Monospace)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(SUGGESTIONS_SPACING)) {
                Button(onClick = { holder.accept(suggestion) }, enabled = canAccept) { Text("Accept") }
                OutlinedButton(onClick = { holder.reject(suggestion) }) { Text("Reject") }
            }
        }
    }
}

@Composable
private fun AcceptResultView(result: AcceptResult) {
    when (result) {
        is AcceptResult.Success -> {
            Column {
                SectionTitle("Accepted. Written to intervals.icu:")
                result.written.forEach { Text("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        }
        is AcceptResult.VerificationFailed -> {
            Column {
                ErrorText("Written, but verification failed: ${result.failingChecks.joinToString(", ")}")
                result.written.forEach { Text("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        }
        is AcceptResult.Failure -> {
            Column {
                ErrorText(result.message)
                if (result.written.isNotEmpty()) {
                    Text("Already written to intervals.icu before it stopped:")
                    result.written.forEach { Text("${it.type} ${it.id}") }
                }
                if (result.uncertain.isNotEmpty()) {
                    Text("May have been changed in intervals.icu; check the workout and the applied plan:")
                    result.uncertain.forEach { Text("${it.type} ${it.id}") }
                }
            }
        }
        is AcceptResult.NotWritable -> ErrorText("Not written: ${result.reason}.")
        AcceptResult.Busy -> ErrorText("Another write for this athlete is still running.")
        AcceptResult.Stale -> ErrorText("Not written: the plan or its settings changed since the analysis; it is being analysed again.")
    }
}
