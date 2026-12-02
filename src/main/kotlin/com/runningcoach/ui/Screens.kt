package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.formatMinSec
import com.runningcoach.domain.formatOneDecimal

private val SCREEN_PADDING = 16.dp
private val ITEM_SPACING = 8.dp

/** The connect form; the API key field is masked. */
@Composable
fun ConnectScreen(holder: ConnectHolder) {
    val state by holder.state.collectAsState()
    Column(Modifier.padding(SCREEN_PADDING), verticalArrangement = Arrangement.spacedBy(ITEM_SPACING)) {
        Text("Connect to intervals.icu", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = state.apiKeyInput,
            onValueChange = holder::onApiKey,
            label = { Text("API key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
        )
        OutlinedTextField(state.ownIdInput, holder::onOwnId, label = { Text("Own athlete id") }, singleLine = true)
        OutlinedTextField(
            state.coachedIdsInput,
            holder::onCoachedIds,
            label = { Text("Coached athlete ids (comma or space separated)") },
            singleLine = true,
        )
        Button(onClick = { holder.save() }, enabled = !state.saving) { Text("Save and connect") }
        if (state.saving) CircularProgressIndicator()
        state.error?.let { ErrorText(it) }
    }
}

/** Recent activities, weekly volume and wellness series for the selected athlete. */
@Composable
fun DashboardScreen(holder: DashboardHolder) {
    val state by holder.state.collectAsState()
    LazyColumn(Modifier.fillMaxSize().padding(SCREEN_PADDING), verticalArrangement = Arrangement.spacedBy(ITEM_SPACING)) {
        item { RefreshRow(state.loading, state.error) { holder.refresh() } }
        item { SectionTitle("Weekly volume") }
        items(state.weeks) { week ->
            val time = formatMinSec(week.movingTimeSec)
            Text("Week of ${week.weekStart}: ${miles(week.distanceM)} mi, $time moving, ${week.runCount} runs")
        }
        item { SectionTitle("Wellness") }
        items(state.wellness) { series ->
            val latest = series.points.lastOrNull()?.let { (date, value) -> ", latest ${formatOneDecimal(value)} on $date" }
            Text("${series.field}: ${series.points.size} days${latest.orEmpty()}")
        }
        item { SectionTitle("Recent activities") }
        items(state.recent) { activity ->
            val distance = activity.distanceM?.let { "${miles(it)} mi" } ?: "no distance"
            val time = activity.movingTimeSec?.let { formatMinSec(it.toLong()) } ?: "no time"
            Text("${activity.startDateLocal.toLocalDate()}  ${activity.type ?: "Unknown"}  $distance  $time")
        }
    }
}

/** The owner's plan folders and the selected folder's dated workouts and event states. */
@Composable
fun CalendarScreen(holder: CalendarHolder) {
    val state by holder.state.collectAsState()
    LazyColumn(Modifier.fillMaxSize().padding(SCREEN_PADDING), verticalArrangement = Arrangement.spacedBy(ITEM_SPACING)) {
        item { RefreshRow(state.loading, state.error) { holder.refresh() } }
        item {
            Text("Applied plan: ${state.appliedPlanId ?: "none"}")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(ITEM_SPACING)) {
                state.folders.forEach { folder ->
                    val marker = if (folder.id == state.selectedFolderId) "▶ " else ""
                    TextButton(onClick = { holder.selectFolder(folder.id) }) { Text("$marker${folder.name}") }
                }
            }
        }
        when (val calendar = state.calendar) {
            null -> item { Text("No plan folder selected") }
            is FolderCalendar.Misaligned -> item { ErrorText(calendar.error) }
            is FolderCalendar.Aligned -> items(calendar.dated) { (workout, date) -> Text("$date  ${workout.name}") }
        }
        item { SectionTitle("Events") }
        items(state.events) { status ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                AssistChip(onClick = {}, label = { Text(status.state.name) })
                Text("  ${status.event.date}  ${status.event.name}")
            }
        }
    }
}

@Composable
private fun RefreshRow(
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onRefresh, enabled = !loading) { Text("Refresh") }
            if (loading) {
                Spacer(Modifier.width(ITEM_SPACING))
                CircularProgressIndicator()
            }
        }
        error?.let { ErrorText(it) }
    }
}

@Composable
internal fun SectionTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
internal fun ErrorText(text: String) = Text(text, color = MaterialTheme.colorScheme.error)

private fun miles(distanceM: Double): String = formatOneDecimal(distanceM / METERS_PER_MILE)
