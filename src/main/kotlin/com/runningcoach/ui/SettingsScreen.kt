package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import com.runningcoach.data.AppInfo
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Input
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.sectionTitle
import java.nio.file.Path

/**
 * Account (replace key, log out), coached athletes (add, remove), the selected athlete's time off and injuries when
 * [timeOff] is given, display (units, theme), the AI placeholder and about.
 */
@Composable
fun SettingsScreen(
    connect: ConnectHolder,
    display: DisplayHolder,
    timeOff: TimeOffHolder? = null,
) {
    val state by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    val session = state.session ?: return
    val ids by session.athletes.collectAsState()
    val writing by session.writes.inFlight.collectAsState()
    // Below the Expanded width each section's title sits above its controls.
    val stacked = LocalWindowWidth.current < Breakpoints.Expanded
    Page("Settings") {
        Section("Account", "Your connected intervals.icu account.", stacked) {
            Account(connect, state, session.ownerId, writing = writing.isNotEmpty())
        }
        Hairline()
        Section(
            "Athletes",
            "Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.",
            stacked,
        ) {
            // Rows sit flush, divided by hairlines alone.
            Column {
                ids.forEachIndexed { i, id ->
                    AccountRow(state, id, i, id) {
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
            }
            AddAthlete(connect, state, ids)
        }
        Hairline()
        timeOff?.let { holder ->
            // One line (COR-8).
            Section("Time off and injuries", "Time off from intervals.icu and this app.", stacked) {
                TimeOffSection(holder)
            }
            Hairline()
        }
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
            Muted("Provider and key settings arrive with the AI feature. AI never writes to intervals.icu.")
        }
        Hairline()
        Section("About", null, stacked) {
            Muted(
                "${AppInfo.NAME} ${AppInfo.VERSION} · Data from intervals.icu · Preferences in ${homeRelative(defaultAppDataDir())}",
                small = false,
            )
        }
    }
}

/** A titled settings section: the title and description in a fixed column beside the controls, or above them when [stacked]. */
@Composable
private fun Section(
    title: String,
    description: String?,
    stacked: Boolean,
    content: @Composable () -> Unit,
) = Split(
    stacked,
    1f,
    1f,
    {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(title, style = MaterialTheme.typography.sectionTitle)
            description?.let { Muted(it) }
        }
    },
    { Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) { content() } },
    gap = Spacing.pane,
    stackedGap = Spacing.l,
    equalHeight = false,
    firstWidth = SectionTitleWidth,
)

private val SectionTitleWidth = 220.dp

/** [path] with the user's home directory shown as `~`, so the About line names no user. */
private fun homeRelative(path: Path): String {
    val home = Path.of(System.getProperty("user.home"))
    return if (path.startsWith(home)) Path.of("~").resolve(home.relativize(path)).toString() else path.toString()
}

/** An athlete's avatar and name over [subtitle], with [trailing] at the end. */
@Composable
private fun AccountRow(
    state: ConnectState,
    id: String,
    index: Int,
    subtitle: String,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        Avatar(state.nameOf(id), athleteColor(index))
        Column(Modifier.weight(1f)) {
            Text(state.nameOf(id), style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = DataStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing()
    }
}

/**
 * The owner's row identifies the stored API key or OAuth token. API-key sessions offer Replace key and Log out;
 * OAuth sessions offer Disconnect. Each opens below the row, never in it (SPEC AC 122). Log out asks whether to keep
 * the athletes and settings on this computer, and is disabled, with
 * the reason below the row, while a plan write runs, so a write is never cut off halfway, or while the key is replaced.
 * A key replace rebuilds the screens on the new session, so this row opens afresh with a "Key replaced" note.
 */
@Composable
private fun Account(
    connect: ConnectHolder,
    state: ConnectState,
    ownerId: String,
    writing: Boolean,
) {
    var open by remember { mutableStateOf(AccountPanel.NONE) }
    val logoutBlocked = state.logoutBlockedReason(writing)
    AccountRow(state, ownerId, 0, "$ownerId · ${if (state.oauth) "OAuth token" else "key"} in ${connect.keyLocation}") {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            if (!state.oauth) AppButton("Replace key", { open = AccountPanel.REPLACE_KEY }, enabled = !state.loggingOut)
            AppButton(
                if (state.oauth) "Disconnect" else "Log out",
                { open = AccountPanel.LOG_OUT },
                kind = ButtonKind.DANGER,
                enabled =
                    logoutBlocked == null,
            )
        }
    }
    when (open) {
        AccountPanel.NONE -> {
            if (state.keyReplaced) Muted("Key replaced. RunningCoach now uses the new key.", color = ext.successText)
            logoutBlocked?.let { Muted(it) }
        }
        AccountPanel.REPLACE_KEY -> {
            ReplaceKey(connect, state) { open = AccountPanel.NONE }
            logoutBlocked?.let { Muted(it) }
        }
        AccountPanel.LOG_OUT -> LogoutPanel(connect, logoutBlocked, state.loggingOut, state.oauth) { open = AccountPanel.NONE }
    }
    state.error?.let { ErrorText(it) }
}

/** Which panel the account row has open below it. */
private enum class AccountPanel { NONE, REPLACE_KEY, LOG_OUT }

/** The widest an account panel grows. */
private val AccountPanelWidth = 520.dp

/**
 * A masked field for a new API key; Save checks it before storing it ([ConnectHolder.replaceKey]). A key that checks out
 * reconnects: the app stays on Settings with the selected athlete, and every screen's holder starts afresh on the new
 * session, so an unsaved plan form is cleared.
 */
@Composable
private fun ReplaceKey(
    connect: ConnectHolder,
    state: ConnectState,
    onClose: () -> Unit,
) {
    var key by remember { mutableStateOf("") }
    Panel(Modifier.widthIn(max = AccountPanelWidth)) {
        Field(
            "New API key",
            key,
            { key = it },
            secret = true,
            help = "Checked with intervals.icu before it replaces the key in the ${connect.keyLocation}.",
            error = state.keyError,
            onSubmit = { connect.replaceKey(key) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Save key",
                { connect.replaceKey(key) },
                kind = ButtonKind.PRIMARY,
                enabled = key.isNotBlank(),
                busy = state.replacingKey,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !state.replacingKey)
        }
    }
}

/** Log out with an explicit choice: keep the athletes and settings on this computer, or remove them. */
@Composable
private fun LogoutPanel(
    connect: ConnectHolder,
    blocked: String?,
    loggingOut: Boolean,
    oauth: Boolean,
    onClose: () -> Unit,
) {
    var clear by remember { mutableStateOf(false) }
    Panel(Modifier.widthIn(max = AccountPanelWidth)) {
        Text(if (oauth) "Disconnect intervals.icu?" else "Log out of intervals.icu?", style = MaterialTheme.typography.titleSmall)
        Muted(
            if (oauth) {
                "Access is revoked and the token removed from the ${connect.keyLocation}. Choose what happens to the local data."
            } else {
                "The API key is removed from the ${connect.keyLocation}. Choose what happens to the athletes and settings stored on this computer."
            },
        )
        OptionCard("Keep athletes, plans and settings", !clear, {
            clear = false
        }, detail = "Reconnect with a key later and pick up where you left off")
        OptionCard(
            "Remove all local data",
            clear,
            { clear = true },
            detail = "Athletes, injury reports, rejected suggestions and plan records; display settings stay",
        )
        blocked?.let { Muted(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                if (oauth) "Disconnect" else "Log out",
                { connect.logout(clearLocalData = clear) },
                kind = ButtonKind.DANGER_FILLED,
                enabled = blocked == null,
                busy = loggingOut,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !loggingOut)
        }
    }
}

/**
 * The add-athlete field: a typed id is looked up as it rests (SPEC AC 123), and "Add athlete" is enabled only once the
 * lookup found that athlete and they are not listed in [ids] already.
 */
@Composable
private fun AddAthlete(
    connect: ConnectHolder,
    state: ConnectState,
    ids: List<String>,
) {
    val busy = state.athleteBusy || state.loggingOut
    val canAdd = state.canAddAthlete(ids)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalAlignment = Alignment.CenterVertically) {
            Input(
                state.addAthleteInput,
                connect::onAddAthleteInput,
                Modifier.weight(1f),
                placeholder = "Athlete id, for example i123456",
                isError = state.athleteError != null || state.lookupError != null,
            ) { if (canAdd) connect.addCoached() }
            AppButton(
                "Add athlete",
                { connect.addCoached() },
                kind = ButtonKind.PRIMARY,
                busy = busy,
                enabled = canAdd,
            )
        }
        state.lookupLabel(ids)?.let { Muted(it, color = ext.successText) }
        state.lookupError?.let { ErrorText(it) }
        state.athleteError?.let { ErrorText(it) }
    }
}
