package com.runningcoach.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.DpSize
import com.runningcoach.app.AppSession
import com.runningcoach.ui.components.watchPointerKind
import com.runningcoach.ui.theme.RunningCoachTheme
import kotlinx.coroutines.CancellationException

/**
 * The app on every platform: a neutral launch screen while the stored connection is checked, then the sign-in page or,
 * once [signIn] has a session, its platform services in the one shared connected shell, opened on [initialTab]. The
 * display choices, the window's size class and the "Access not revoked" warning are the same everywhere; [platform]
 * supplies only what differs.
 */
@Composable
internal fun <S : AppSession> RunningCoachApp(
    platform: AppPlatform,
    signIn: SignInHolder<S>,
    initialTab: AppTab = AppTab.DASHBOARD,
    shortcuts: ShortcutRouter? = null,
) {
    val scope = rememberCoroutineScope()
    val display = remember { DisplayHolder(platform.display, scope, platform.log, signIn.localDataCleared) }
    val state by signIn.state.collectAsState()
    val displayState by display.state.collectAsState()
    val chrome = platform.chrome
    RunningCoachTheme(displayState.theme) {
        CompositionLocalProvider(LocalUnits provides displayState.units, LocalFormAsPercent provides displayState.formAsPercent) {
            Surface(Modifier.fillMaxSize().watchPointerKind(), color = MaterialTheme.colorScheme.background) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalWindowWidth provides maxWidth, LocalWindowSize provides DpSize(maxWidth, maxHeight)) {
                        val session = state.session
                        when {
                            session != null -> {
                                LaunchedEffect(session) {
                                    // Each athlete's name is read again, so a record saved without one shows the name, not the id.
                                    signIn.refreshNames()
                                }
                                LaunchedEffect(session) { followDisplayUnits(session, display, platform.log) }
                                // Outside key(session), so a key replace keeps the page; a logout leaves this branch, so
                                // a reconnect opens on initialTab again.
                                var tab by remember { mutableStateOf(initialTab) }
                                key(session) {
                                    val sessionScope = remember(session) { signIn.sessionScope(session) }
                                    val services = remember(session) { platform.connected.create(session, sessionScope) }
                                    ConnectedShell(
                                        session,
                                        sessionScope,
                                        signIn,
                                        display,
                                        chrome,
                                        services,
                                        tab,
                                        { tab = it },
                                        shortcuts,
                                    )
                                }
                            }
                            state.starting -> LaunchScreen()
                            else -> SignInPage(signIn, chrome)
                        }
                        state.oauthRevokeWarning?.takeIf { !state.saving && !state.oauthConnecting }?.let { warning ->
                            AlertDialog(
                                onDismissRequest = signIn::dismissOAuthRevokeWarning,
                                title = { Text("Access not revoked") },
                                text = { Text(warning) },
                                confirmButton = {
                                    TextButton(onClick = signIn::dismissOAuthRevokeWarning) { Text("OK") }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The owner's intervals.icu units, which [display] follows until units are chosen on this device; then, for as long as
 * [session] lasts, the units [display] shows, which the session's analyses word and write distances in.
 */
internal suspend fun followDisplayUnits(
    session: AppSession,
    display: DisplayHolder,
    log: (String) -> Unit,
) {
    followOwnerUnits(session, display, log)
    display.state.collect { session.showDistancesIn(it.units.distanceUnit) }
}

/**
 * Reads both owner display preferences for [session]. Units follow the profile until chosen locally; the Form
 * preference is always refreshed so Follow can resume immediately after a local override.
 */
internal suspend fun followOwnerUnits(
    session: AppSession,
    display: DisplayHolder,
    log: (String) -> Unit,
) {
    display.sessionStarted()
    try {
        val owner = session.reads.athlete(session.ownerId)
        display.followOwnerUnits(owner.measurementPreference)
        display.followOwnerForm(owner.formAsPercent)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A read cut off by a log out or a key replace says nothing about the owner's display preferences.
        if (session.closed) return
        log("Could not read owner display preferences: ${e::class.simpleName}")
        display.ownerUnitsUnread()
        display.ownerFormUnread()
    }
}

/** The shared sign-in page with [chrome]'s note and links. */
@Composable
private fun SignInPage(
    signIn: SignInHolder<*>,
    chrome: PlatformChrome,
) {
    val uri = LocalUriHandler.current
    val links =
        listOfNotNull(
            chrome.downloadUrl?.let { url -> SignInLink(DOWNLOAD_LABEL) { uri.openUri(url) } },
            chrome.privacyUrl?.let { url -> SignInLink(PRIVACY_LABEL) { uri.openUri(url) } },
        )
    SignInFrame(chrome.note, links) { footer ->
        ConnectScreen(signIn, brand = { Brand() }, keyHelp = chrome.keyHelp, connectingHelp = chrome.connectingHelp, footer = footer)
    }
}
