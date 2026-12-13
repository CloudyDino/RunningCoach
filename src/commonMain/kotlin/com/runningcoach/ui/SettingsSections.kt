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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.data.AppInfo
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
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.ext

/** An athlete's avatar and [name] over [subtitle], with [trailing] at the end. */
@Composable
internal fun AccountRow(
    name: String,
    index: Int,
    subtitle: String,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        Avatar(name, athleteColor(index))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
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
 * the athletes and settings on [SignInHolder.deviceName], and is disabled, with the reason below the row, while a write
 * runs ([writing]), so a write is never cut off halfway, or while the key is replaced. A key replace rebuilds the
 * screens on the new session, so this row opens afresh with a "Key replaced" note.
 */
@Composable
internal fun AccountSection(
    signIn: SignInHolder<*>,
    state: SignInState<*>,
    ownerId: String,
    writing: Boolean,
    removeDetail: String = DESKTOP_REMOVE_DETAIL,
) {
    var open by remember { mutableStateOf(AccountPanel.NONE) }
    val logoutBlocked = state.logoutBlockedReason(writing)
    val buttons: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            if (!state.oauth) AppButton("Replace key", { open = AccountPanel.REPLACE_KEY }, enabled = !state.loggingOut && !writing)
            AppButton(
                if (state.oauth) "Disconnect" else "Log out",
                { open = AccountPanel.LOG_OUT },
                kind = ButtonKind.DANGER,
                enabled = logoutBlocked == null,
            )
        }
    }
    // Below the Compact width, as on a phone, the buttons go under the row rather than past the screen's edge.
    val narrow = LocalWindowWidth.current < Breakpoints.Compact
    val subtitle = "$ownerId · ${if (state.oauth) "OAuth token" else "key"} in ${signIn.keyLocation}"
    AccountRow(state.nameOf(ownerId), 0, subtitle) { if (!narrow) buttons() }
    if (narrow) buttons()
    when (open) {
        AccountPanel.NONE -> {
            if (state.keyReplaced) Muted("Key replaced. RunningCoach now uses the new key.", color = ext.successText)
            logoutBlocked?.let { Muted(it) }
        }
        AccountPanel.REPLACE_KEY -> {
            ReplaceKey(signIn, state) { open = AccountPanel.NONE }
            logoutBlocked?.let { Muted(it) }
        }
        AccountPanel.LOG_OUT ->
            LogoutPanel(signIn, logoutBlocked, state.loggingOut, state.oauth, removeDetail) { open = AccountPanel.NONE }
    }
    state.error?.let { ErrorText(it) }
}

/** [location] as a sentence names it: "the macOS Keychain", but "this tab's session storage" as it is. */
private fun theStore(location: String): String = if (location.startsWith("this ")) location else "the $location"

/** What removing all local data removes on the desktop: everything, so the app starts again from its defaults. */
internal const val DESKTOP_REMOVE_DETAIL =
    "Athletes, injury reports, rejected suggestions, plan records and display settings; everything returns to its defaults"

/** The same in a browser, which also names the unfinished-write recovery records it deletes. */
internal const val WEB_REMOVE_DETAIL =
    "Athletes, plan history, unfinished-write recovery records and display settings; everything returns to its defaults"

/** Which panel the account row has open below it. */
private enum class AccountPanel { NONE, REPLACE_KEY, LOG_OUT }

/** The widest an account panel grows. */
private val AccountPanelWidth = 520.dp

/**
 * A masked field for a new API key; Save checks it before storing it ([SignInHolder.replaceKey]). A key that checks out
 * reconnects: the app stays on Settings with the selected athlete, and every screen's holder starts afresh on the new
 * session, so an unsaved plan form is cleared.
 */
@Composable
private fun ReplaceKey(
    signIn: SignInHolder<*>,
    state: SignInState<*>,
    onClose: () -> Unit,
) {
    var key by remember { mutableStateOf("") }
    Panel(Modifier.widthIn(max = AccountPanelWidth)) {
        Field(
            "New API key",
            key,
            { key = it },
            secret = true,
            help = "Checked with intervals.icu before it replaces the key in ${theStore(signIn.keyLocation)}.",
            error = state.keyError,
            onSubmit = { signIn.replaceKey(key) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Save key",
                { signIn.replaceKey(key) },
                kind = ButtonKind.PRIMARY,
                enabled = key.isNotBlank(),
                busy = state.replacingKey,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !state.replacingKey)
        }
    }
}

/** Log out with an explicit choice: keep the athletes and settings on this device, or remove them. */
@Composable
private fun LogoutPanel(
    signIn: SignInHolder<*>,
    blocked: String?,
    loggingOut: Boolean,
    oauth: Boolean,
    removeDetail: String,
    onClose: () -> Unit,
) {
    var clear by remember { mutableStateOf(false) }
    Panel(Modifier.widthIn(max = AccountPanelWidth)) {
        Text(
            if (oauth) "Disconnect intervals.icu?" else "Log out of intervals.icu?",
            Modifier.asHeading(),
            style = MaterialTheme.typography.titleSmall,
        )
        Muted(
            if (oauth) {
                "Access is revoked and the token removed from ${theStore(signIn.keyLocation)}. Choose what happens to the local data."
            } else {
                "The API key is removed from ${theStore(
                    signIn.keyLocation,
                )}. Choose what happens to the athletes and settings stored on ${signIn.deviceName}."
            },
        )
        OptionCard("Keep athletes, plans and settings", !clear, {
            clear = false
        }, detail = "Reconnect with a key later and pick up where you left off")
        OptionCard(
            "Remove all local data",
            clear,
            { clear = true },
            detail = removeDetail,
        )
        blocked?.let { Muted(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                if (oauth) "Disconnect" else "Log out",
                { signIn.logout(clearLocalData = clear) },
                kind = ButtonKind.DANGER_FILLED,
                enabled = blocked == null,
                busy = loggingOut,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !loggingOut)
        }
    }
}

/**
 * The coached athletes, each a row with its id ([AccountRow]) and Remove, the owner tagged You, then the add-athlete
 * field ([AddAthlete]). [removable] says whether an athlete may be removed now.
 */
@Composable
internal fun AthleteRows(
    signIn: SignInHolder<*>,
    state: SignInState<*>,
    ownerId: String,
    ids: List<String>,
    removable: (String) -> Boolean,
) {
    // Rows sit flush, divided by hairlines alone.
    Column {
        ids.forEachIndexed { i, id ->
            AccountRow(state.nameOf(id), i, id) {
                if (id == ownerId) {
                    com.runningcoach.ui.components
                        .Tag("You")
                } else {
                    AppButton(
                        "Remove",
                        { signIn.removeCoached(id) },
                        kind = ButtonKind.GHOST,
                        enabled = !state.athleteBusy && !state.loggingOut && removable(id),
                    )
                }
            }
            Hairline()
        }
    }
    AddAthlete(signIn, state, ids)
}

/** The add-athlete field's accessible name; its placeholder shows it with an example. */
internal const val ATHLETE_ID = "Athlete id"

/**
 * The add-athlete field: a typed id is looked up as it rests (SPEC AC 123), and "Add athlete" is enabled only once the
 * lookup found that athlete and they are not listed in [ids] already.
 */
@Composable
private fun AddAthlete(
    signIn: SignInHolder<*>,
    state: SignInState<*>,
    ids: List<String>,
) {
    val busy = state.athleteBusy || state.loggingOut
    val canAdd = state.canAddAthlete(ids)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalAlignment = Alignment.CenterVertically) {
            Input(
                state.addAthleteInput,
                signIn::onAddAthleteInput,
                Modifier.weight(1f),
                placeholder = "Athlete id, for example i123456",
                isError = state.athleteError != null || state.lookupError != null,
                onSubmit = { if (canAdd) signIn.addCoached() },
                label = ATHLETE_ID,
            )
            AppButton(
                "Add athlete",
                { signIn.addCoached() },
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

/** The distance units and theme choices. */
@Composable
internal fun DisplayChoices(
    units: Units,
    theme: ThemeMode,
    formDisplay: FormDisplay,
    onUnits: (Units) -> Unit,
    onTheme: (ThemeMode) -> Unit,
    onFormDisplay: (FormDisplay) -> Unit,
) {
    Labelled("Units") {
        Segmented(Units.entries, units, { if (it == Units.MILES) "Miles" else "Kilometres" }, onUnits)
    }
    Labelled("Theme") {
        Segmented(
            ThemeMode.entries,
            theme,
            {
                when (it) {
                    ThemeMode.SYSTEM -> "Match system"
                    ThemeMode.LIGHT -> "Light"
                    ThemeMode.DARK -> "Dark"
                }
            },
            onTheme,
        )
    }
    Labelled("Form shown as") {
        Segmented(
            FormDisplay.entries,
            formDisplay,
            {
                when (it) {
                    FormDisplay.FOLLOW_INTERVALS -> "Follow intervals.icu"
                    FormDisplay.PERCENT_OF_FITNESS -> "Percent of fitness"
                    FormDisplay.ABSOLUTE -> "Absolute"
                }
            },
            onFormDisplay,
        )
    }
}

/** The AI placeholder and the About line, which names where [preferences] are kept, each after a hairline. */
@Composable
internal fun AiAndAboutSections(
    stacked: Boolean,
    preferences: String,
) {
    Hairline()
    Section("AI explanations", "Optional. Off until a provider can be connected.", stacked) {
        Muted("Provider and key settings arrive with the AI feature. AI never writes to intervals.icu.")
    }
    Hairline()
    Section("About", null, stacked) {
        Muted("${AppInfo.NAME} ${AppInfo.VERSION} · Data from intervals.icu · Preferences in $preferences", small = false)
    }
}
