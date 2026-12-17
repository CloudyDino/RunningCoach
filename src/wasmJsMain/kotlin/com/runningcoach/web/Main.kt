package com.runningcoach.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.window.ComposeViewport
import com.runningcoach.ui.DESKTOP_DOWNLOAD
import com.runningcoach.ui.DESKTOP_RECOMMENDED
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.LockSource
import com.runningcoach.ui.LockState
import com.runningcoach.ui.PRIVACY_PAGE
import com.runningcoach.ui.PlatformChrome
import com.runningcoach.ui.RunningCoachApp
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.SuggestionsRecovery
import com.runningcoach.ui.WEB_REMOVE_DETAIL
import com.runningcoach.ui.suggestionsRecoveryLock
import com.runningcoach.ui.theme.preloadBundledFonts
import com.runningcoach.ui.theme.preloadSymbolFallbacks
import io.ktor.client.engine.js.Js
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

internal fun browserLockState(
    otherSources: List<LockSource<*>>,
    suggestionsRecovery: SuggestionsRecovery,
): LockState = LockState(otherSources + suggestionsRecoveryLock(suggestionsRecovery.busy))

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    startupRefusal()?.let {
        showRefusal(it)
        return
    }
    initializeTimeZones()
    val scope = MainScope()
    val signIn =
        startBrowserSignIn(
            engineFactory = { Js.create() },
            scope = scope,
            logger = {},
            openSession = { client, ownerId, athleteIds, _ ->
                requestPersistentStorage()
                openBrowserSession(client, ownerId, athleteIds)
            },
        )
    scope.launch {
        try {
            preloadBundledFonts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showStartupError()
            return@launch
        }
        ComposeViewport("app", configure = { fontFallbackUrl = null }) {
            val resolver = LocalFontFamilyResolver.current
            var fontsReady by remember { mutableStateOf(false) }
            LaunchedEffect(resolver) {
                try {
                    preloadSymbolFallbacks(resolver)
                    fontsReady = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showStartupError()
                }
            }
            if (fontsReady) {
                val insets by BrowserInsets.state
                CompositionLocalProvider(LocalUriHandler provides SafeBrowserUriHandler, LocalScreenInsets provides insets) {
                    BrowserApp(signIn)
                }
            }
        }
    }
}

@Composable
private fun BrowserApp(signIn: SignInHolder<BrowserSession>) {
    val platform = remember(signIn.deviceName) { browserPlatform(signIn) }
    RunningCoachApp(platform, signIn)
}

/** How the browser says itself in the shared app: credentials kept in [deviceName] unless remembered, data there too. */
internal fun webChrome(deviceName: String) =
    PlatformChrome(
        keyHelp = "Your key is kept in this tab unless you choose to remember it.",
        connectingHelp = "Complete sign-in on intervals.icu.",
        aboutLocation = deviceName,
        removeDetail = WEB_REMOVE_DETAIL,
        note = DESKTOP_RECOMMENDED,
        downloadUrl = DESKTOP_DOWNLOAD,
        privacyUrl = PRIVACY_PAGE,
        showUpdatedAt = true,
    )

private fun showStartupError(): Unit =
    js("document.getElementById('app').textContent = 'Could not load the app fonts. Check your connection and reload.'")

private fun requestPersistentStorage(): Unit =
    js(
        """
        {
            if (navigator.storage && navigator.storage.persist) {
                navigator.storage.persist().then(
                    granted => { if (!granted) console.info("Persistent browser storage was not granted."); },
                    () => console.info("Could not request persistent browser storage.")
                );
            } else {
                console.info("Persistent browser storage is unavailable.");
            }
        }
        """,
    )

private object SafeBrowserUriHandler : UriHandler {
    override fun openUri(uri: String) = openSafely(uri)
}

private fun openSafely(uri: String): Unit = js("{ window.open(uri, '_blank', 'noopener,noreferrer'); }")
