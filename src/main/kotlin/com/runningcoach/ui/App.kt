package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.VerificationRunner
import kotlinx.coroutines.Dispatchers

/** Top-level screens shown once connected, in tab order. */
enum class AppTab { DASHBOARD, CALENDAR, GENERATE, SUGGESTIONS }

/** The root composable: the connect form until a session exists, then the athlete switcher and the tabs. */
@Composable
fun App(services: AppServices) {
    val scope = rememberCoroutineScope()
    val connect = remember { ConnectHolder(services, scope).also { it.restore() } }
    val connectState by connect.state.collectAsState()
    MaterialTheme {
        Surface {
            val session = connectState.session
            if (session == null) {
                ConnectScreen(connect)
                return@Surface
            }
            // A new session gets fresh holders on a scope that is cancelled when the session is replaced.
            key(session) {
                val sessionScope = rememberCoroutineScope()
                val dashboard = remember { DashboardHolder(session, sessionScope) }
                val calendar = remember { CalendarHolder(session, sessionScope) }
                val generator =
                    remember {
                        val writer = PlanWriter(session, VerificationRunner(session))
                        GeneratorHolder(session, writer, sessionScope, Dispatchers.Default).also { it.load() }
                    }
                val suggestions =
                    remember {
                        val accept = AcceptService(session, VerificationRunner(session))
                        SuggestionsHolder(session, AnalysisService(session), accept, sessionScope).also { it.analyse() }
                    }
                val selected by session.selectedAthleteId.collectAsState()
                var tab by remember { mutableStateOf(AppTab.DASHBOARD) }
                Column {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Athlete:")
                        AthleteSwitcher(ids = session.athleteIds, selected = selected, onSelect = session::select)
                    }
                    TabRow(selectedTabIndex = tab.ordinal) {
                        AppTab.entries.forEach { entry ->
                            Tab(selected = tab == entry, onClick = { tab = entry }, text = { Text(entry.title) })
                        }
                    }
                    when (tab) {
                        AppTab.DASHBOARD -> DashboardScreen(dashboard)
                        AppTab.CALENDAR -> CalendarScreen(calendar)
                        AppTab.GENERATE -> GeneratorScreen(generator)
                        AppTab.SUGGESTIONS -> SuggestionsScreen(suggestions)
                    }
                }
            }
        }
    }
}

/** A drop-down of [ids], the owner first then the coached athletes (AC 76), showing [selected]. */
@Composable
fun AthleteSwitcher(
    ids: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = true }) { Text(selected) }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        ids.forEach { id ->
            DropdownMenuItem(text = { Text(id) }, onClick = {
                expanded = false
                onSelect(id)
            })
        }
    }
}

private val AppTab.title: String
    get() = name.lowercase().replaceFirstChar { it.uppercase() }
