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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion

private val SUGGESTIONS_PADDING = 16.dp
private val SUGGESTIONS_SPACING = 8.dp
private val ADDED_COLOR = Color(0xFF2E7D32)
private val REMOVED_COLOR = Color(0xFFC62828)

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
            state.error?.let { SuggestionsError(it) }
        }
        if (context != null) {
            item { FolderPicker(context, state.selectedFolderId, holder::selectFolder) }
            if (context.folderId != null && !context.methodKnown) item { MethodChooser(holder) }
        }
        item { InjuryForm(state.activeInjury, holder) }
        state.result?.let { result -> item { AcceptResultView(result) } }
        if (context != null) {
            if (context.suggestions.isEmpty()) item { Text("No suggestions.") }
            items(context.suggestions) { suggestion ->
                SuggestionCard(suggestion, canAccept = suggestion.writable && !state.writing, holder)
            }
        }
    }
}

@Composable
private fun FolderPicker(
    context: AnalysisContext,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Plan folder:")
        val name = context.folders.firstOrNull { it.id == selectedId }?.name ?: "none selected"
        TextButton(onClick = { expanded = true }) { Text(name) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            context.folders.forEach { folder ->
                DropdownMenuItem(text = { Text(folder.name) }, onClick = {
                    expanded = false
                    onSelect(folder.id)
                })
            }
        }
    }
}

/** Shown while the folder's method is unknown: its suggestions cannot be accepted until one is chosen (AC 63). */
@Composable
private fun MethodChooser(holder: SuggestionsHolder) {
    Column {
        SuggestionsError("This plan's training method is unknown; choose it to enable Accept.")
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
        SuggestionsTitle("Injury or illness")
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
            SuggestionsTitle("${suggestion.ruleId}$target")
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
                SuggestionsTitle("Accepted. Written to intervals.icu:")
                result.written.forEach { Text("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        }
        is AcceptResult.VerificationFailed -> {
            Column {
                SuggestionsError("Written, but verification failed: ${result.failingChecks.joinToString(", ")}")
                result.written.forEach { Text("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        }
        is AcceptResult.Failure -> SuggestionsError("${result.failedCall} failed: ${result.message}")
        is AcceptResult.NotWritable -> SuggestionsError("Not written: ${result.reason}.")
        AcceptResult.Busy -> SuggestionsError("Another write for this athlete is still running.")
    }
}

@Composable
private fun SuggestionsTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun SuggestionsError(text: String) = Text(text, color = MaterialTheme.colorScheme.error)
