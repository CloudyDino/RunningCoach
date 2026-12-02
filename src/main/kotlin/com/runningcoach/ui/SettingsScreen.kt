package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Input
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.ThemeMode

/** Account (log out), coached athletes (add, remove), display (units, theme), the AI placeholder and about. */
@Composable
fun SettingsScreen(
    connect: ConnectHolder,
    display: DisplayHolder,
) {
    val state by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    val session = state.session ?: return
    val ids by session.athletes.collectAsState()
    val writing by session.writes.inFlight.collectAsState()
    val stacked = LocalWindowWidth.current < Breakpoints.Rail
    Page("Settings") {
        Section("Account", "The intervals.icu account whose API key RunningCoach uses.", stacked) {
            AccountRow(state, session.ownerId, 0) {
                LogoutControl(connect, writing = writing.isNotEmpty(), loggingOut = state.loggingOut)
            }
            state.error?.let { ErrorText(it) }
        }
        Hairline()
        Section("Athletes", "Athletes you coach. Your key must be able to read each one; RunningCoach checks when you add them.", stacked) {
            ids.forEachIndexed { i, id ->
                AccountRow(state, id, i) {
                    if (id == session.ownerId) {
                        Tag("You")
                    } else {
                        AppButton(
                            "Remove",
                            { connect.removeCoached(id) },
                            kind = ButtonKind.GHOST,
                            enabled = !state.athleteBusy && !state.loggingOut && id !in writing,
                        )
                    }
                }
                Hairline()
            }
            AddAthlete(connect, state)
        }
        Hairline()
        Section("Display", null, stacked) {
            Labelled("Units") {
                Segmented(Units.entries, displayState.units, { if (it == Units.MILES) "Miles" else "Kilometres" }, display::setUnits)
            }
            Labelled("Theme") {
                Segmented(
                    ThemeMode.entries,
                    displayState.theme,
                    {
                        when (it) {
                            ThemeMode.SYSTEM -> "Match system"
                            ThemeMode.LIGHT -> "Light"
                            ThemeMode.DARK -> "Dark"
                        }
                    },
                    display::setTheme,
                )
            }
        }
        Hairline()
        Section("AI explanations", "Optional. Off until a provider can be connected.", stacked) {
            Segmented(listOf("Off", "Copy for AI only", "Ask AI in app"), "Off", { it }, {}, enabled = { it == "Off" })
            Muted("Provider and key settings arrive with the AI feature. AI never writes to intervals.icu.")
        }
        Hairline()
        Section("About", null, stacked) {
            Muted("RunningCoach · data from intervals.icu · preferences in ${defaultAppDataDir()}", small = false)
        }
    }
}

@Composable
private fun Section(
    title: String,
    description: String?,
    stacked: Boolean,
    content: @Composable () -> Unit,
) {
    val head: @Composable () -> Unit = {
        Column(
            Modifier.then(if (stacked) Modifier.fillMaxWidth() else Modifier.width(220.dp)),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize))
            description?.let { Muted(it) }
        }
    }
    val body: @Composable (Modifier) -> Unit = { m -> Column(m, verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            head()
            body(Modifier.fillMaxWidth())
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            head()
            body(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Labelled(
    label: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

@Composable
private fun AccountRow(
    state: ConnectState,
    id: String,
    index: Int,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(state.nameOf(id), athleteColor(index))
        Column(Modifier.weight(1f)) {
            Text(state.nameOf(id), style = MaterialTheme.typography.bodyMedium)
            Text(
                id,
                style = DataStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing()
    }
}

/**
 * Log out with an explicit choice: keep the athletes and settings on this computer, or remove them. Disabled while a
 * plan write is running, so a write is never cut off halfway.
 */
@Composable
private fun LogoutControl(
    connect: ConnectHolder,
    writing: Boolean,
    loggingOut: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    if (!open) {
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            AppButton("Log out", { open = true }, kind = ButtonKind.DANGER, enabled = !writing)
            if (writing) Muted(WRITE_RUNNING_TEXT)
        }
        return
    }
    Panel(Modifier.widthIn(max = 520.dp)) {
        Text("Log out of intervals.icu?", style = MaterialTheme.typography.titleSmall)
        Muted("The API key is removed from your OS keychain. Choose what happens to the athletes and settings stored on this computer.")
        OptionCard("Keep athletes, plans and settings", !clear, {
            clear = false
        }, detail = "Reconnect with a key later and pick up where you left off")
        OptionCard(
            "Remove all local data",
            clear,
            { clear = true },
            detail = "Athletes, injury reports, rejected suggestions and plan records; display settings stay",
        )
        if (writing) Muted(WRITE_RUNNING_TEXT)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppButton(
                "Log out",
                { connect.logout(clearLocalData = clear) },
                kind = ButtonKind.DANGER,
                enabled = !writing,
                busy = loggingOut,
            )
            AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST, enabled = !loggingOut)
        }
    }
}

private const val WRITE_RUNNING_TEXT = "A plan write is running. Log out once it finishes."

@Composable
private fun AddAthlete(
    connect: ConnectHolder,
    state: ConnectState,
) {
    val busy = state.athleteBusy || state.loggingOut
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Input(
                state.addAthleteInput,
                connect::onAddAthleteInput,
                Modifier.weight(1f),
                placeholder = "Athlete id, for example i123456",
                isError = state.athleteError != null,
            ) { connect.addCoached() }
            AppButton(
                "Add athlete",
                { connect.addCoached() },
                kind = ButtonKind.PRIMARY,
                busy = busy,
                enabled = state.addAthleteInput.isNotBlank(),
            )
        }
        state.athleteError?.let { ErrorText(it) }
    }
}
