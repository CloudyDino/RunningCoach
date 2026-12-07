package com.runningcoach.web

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.preloadBundledFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    startupRefusal()?.let {
        showRefusal(it)
        return
    }
    initializeTimeZones()
    MainScope().launch {
        try {
            preloadBundledFonts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showStartupError()
            return@launch
        }
        ComposeViewport("app", configure = { fontFallbackUrl = null }) {
            RunningCoachTheme(ThemeMode.SYSTEM) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Text("Sign-in is being prepared.")
                }
            }
        }
    }
}

private fun showStartupError(): Unit =
    js("document.getElementById('app').textContent = 'Could not load the app fonts. Check your connection and reload.'")
