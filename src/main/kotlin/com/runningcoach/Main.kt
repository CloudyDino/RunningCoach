package com.runningcoach

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.runningcoach.app.AppServices
import com.runningcoach.data.AppInfo
import com.runningcoach.data.KeyringSecretStore
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.ui.App
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.delay
import java.awt.Dimension
import java.time.Clock

/** Smallest window the layout supports: half of a small laptop screen. */
private const val MIN_WIDTH = 640
private const val MIN_HEIGHT = 600

/** Launches the RunningCoach desktop window; the only place the production HTTP engine and services are built. */
fun main() {
    val services =
        AppServices(
            { CIO.create() },
            KeyringSecretStore(AppInfo.NAME),
            PreferencesStore(defaultAppDataDir().resolve("preferences.json")),
            Clock.systemDefaultZone(),
            { delay(it) },
            { System.err.println(it) },
        )
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = AppInfo.NAME,
            state = rememberWindowState(size = DpSize(1280.dp, 860.dp)),
        ) {
            LaunchedEffect(Unit) { window.minimumSize = Dimension(MIN_WIDTH, MIN_HEIGHT) }
            App(services)
        }
    }
}
